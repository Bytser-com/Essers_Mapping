import io
import json
import logging

import openpyxl
import pytest
from fastapi.testclient import TestClient

from api import app
from routers import approve as approve_router
from scripts.errors import StorageError
from services.storage import LocalStorage

URL = '/approve?company=nouryon&version=v1&proposalType=inbound'


def make_proposal_workbook():
    wb = openpyxl.Workbook()
    ws = wb.active
    ws.title = 'Mapping Proposal'
    ws.append(['Category'])
    ws.append(['Target segment path', 'Target field name', 'Source full path'])
    ws.append(['/DEST/HEADER', 'DOC_NUM', '/SRC/HEADER/NUMBER'])
    buf = io.BytesIO()
    wb.save(buf)
    return buf.getvalue()


@pytest.fixture
def client(proposals_root, tmp_path, monkeypatch):
    packages_root = tmp_path / 'packages'
    monkeypatch.setattr(approve_router, 'get_packages_storage', lambda: LocalStorage(packages_root))
    app.dependency_overrides[approve_router.get_proposal_storage] = lambda: LocalStorage(proposals_root)
    yield TestClient(app)
    app.dependency_overrides.clear()


def write_metadata(root, status='In review', filename='proposal.xlsx'):
    folder = root / 'nouryon' / 'v1' / 'inbound'
    folder.mkdir(parents=True, exist_ok=True)
    if filename:
        (folder / filename).write_bytes(make_proposal_workbook())
    path = folder / 'metadata.json'
    path.write_text(json.dumps({'customer': 'Nouryon', 'status': status, 'filename': filename}), encoding='utf-8')
    return path


def test_approve_returns_200_and_updates_status(client, proposals_root, monkeypatch):
    monkeypatch.setattr('scripts.pipeline.run_review', lambda contents: {
        'decision': 'ACCEPTED',
        'summary': 'All mappings look consistent',
        'findings': [],
    })
    write_metadata(proposals_root)

    response = client.post(URL, json={'description': 'Eerste versie voor Nouryon'})

    assert response.status_code == 200
    body = response.json()
    assert body['status'] == 'ACCEPTED'
    assert body['decision'] == 'ACCEPTED'
    assert body['approval_description'] == 'Eerste versie voor Nouryon'


@pytest.mark.parametrize('description', ['', '   '])
def test_empty_description_is_optional_and_returns_200(client, proposals_root, description, monkeypatch):
    monkeypatch.setattr('scripts.pipeline.run_review', lambda contents: {
        'decision': 'ACCEPTED',
        'summary': 'All mappings look consistent',
        'findings': [],
    })
    write_metadata(proposals_root)
    response = client.post(URL, json={'description': description})
    assert response.status_code == 200
    assert response.json()['status'] == 'ACCEPTED'


def test_approval_description_ends_up_in_the_mapping_package(client, proposals_root, tmp_path, monkeypatch):
    """TC-187-01: after a passed AI review the package keeps the approval description."""
    monkeypatch.setattr('scripts.pipeline.run_review', lambda contents: {
        'decision': 'ACCEPTED',
        'summary': 'All mappings look consistent',
        'findings': [],
    })
    write_metadata(proposals_root)

    response = client.post(URL, json={'description': 'Eerste versie voor Nouryon'})

    assert response.status_code == 200
    package = json.loads((tmp_path / 'packages' / 'nouryon' / 'v1' / 'inbound' / 'MPackage.json').read_text(encoding='utf-8'))
    assert package['meta']['description'] == 'Eerste versie voor Nouryon'


def test_converted_version_is_not_auto_activated(client, proposals_root, tmp_path, monkeypatch):
    """Approving a proposal stores the package without auto-activating it in active.json."""
    monkeypatch.setattr('scripts.pipeline.run_review', lambda contents: {
        'decision': 'ACCEPTED',
        'summary': 'All mappings look consistent',
        'findings': [],
    })
    write_metadata(proposals_root)

    response = client.post(URL, json={'description': 'Eerste versie voor Nouryon'})

    assert response.status_code == 200
    assert (tmp_path / 'packages' / 'nouryon' / 'v1' / 'inbound' / 'MPackage.json').exists()
    assert not (tmp_path / 'packages' / 'nouryon' / 'active.json').exists()


def test_converted_version_preserves_existing_active_version(client, proposals_root, tmp_path, monkeypatch):
    """Approving a new version must not overwrite an already-active version in active.json."""
    monkeypatch.setattr('scripts.pipeline.run_review', lambda contents: {
        'decision': 'ACCEPTED',
        'summary': 'All mappings look consistent',
        'findings': [],
    })
    existing_active = tmp_path / 'packages' / 'nouryon' / 'active.json'
    existing_active.parent.mkdir(parents=True, exist_ok=True)
    existing_active.write_text(json.dumps({
        'inbound': {'version': 'v0', 'updated_at': '2026-01-01T00:00:00Z', 'updated_by': 'analist_a'},
    }), encoding='utf-8')
    write_metadata(proposals_root)

    response = client.post(URL, json={'description': 'Tweede versie voor Nouryon'})

    assert response.status_code == 200
    active = json.loads(existing_active.read_text(encoding='utf-8'))
    assert active['inbound']['version'] == 'v0'


def test_approve_rejected_returns_422(client, proposals_root, monkeypatch):
    monkeypatch.setattr('scripts.pipeline.run_review', lambda contents: {
        'decision': 'REJECTED',
        'summary': 'Tegenstrijdige mappings gevonden',
        'findings': ['Veld X conflicteert met veld Y'],
    })
    write_metadata(proposals_root)
    response = client.post(URL, json={'description': 'Test'})
    assert response.status_code == 422
    assert response.json()['detail'] == (
        'Het voorstel is afgekeurd door de AI-controle: 1 probleem gevonden. '
        'Open het voorstel om de problemen en de oplossingen te bekijken.'
    )


def test_rejection_message_counts_all_problems():
    findings = ['/A: p. Oplossing: s'] * 10
    issues = [{'field': '/A', 'problem': 'p', 'solution': 's'}] * 10
    message = approve_router.rejection_message({
        'summary': 'X',
        'findings': findings,
        'issues': issues,
        'finding_count': 12,
    })
    assert message.startswith('Het voorstel is afgekeurd door de AI-controle: 12 problemen gevonden.')


def test_rejection_message_does_not_paste_the_findings():
    findings = ['/A: Rij 3: geen bronpad. Oplossing: Vul het bronpad in.']
    issues = [{'field': '/A', 'problem': 'Rij 3: geen bronpad.', 'solution': 'Vul het bronpad in.'}]
    message = approve_router.rejection_message({'summary': 'Samenvatting', 'findings': findings, 'issues': issues})
    assert 'Rij 3' not in message
    assert '1 probleem gevonden' in message


def test_rejection_message_ignores_boolean_count_and_falls_back_to_issues():
    issues = [
        {'field': '/A', 'problem': 'p1', 'solution': 's1'},
        {'field': '/B', 'problem': 'p2', 'solution': 's2'},
    ]
    message = approve_router.rejection_message({'summary': 'X', 'findings': [], 'issues': issues, 'finding_count': True})
    assert message.startswith('Het voorstel is afgekeurd door de AI-controle: 2 problemen gevonden.')


def test_rejection_message_without_findings_uses_the_summary():
    message = approve_router.rejection_message({'summary': 'Voldoet niet', 'findings': []})
    assert message == 'Het voorstel is afgekeurd door de AI-controle: Voldoet niet'


def test_approve_ai_failure_returns_502(client, proposals_root, monkeypatch):
    monkeypatch.setattr(approve_router, 'trigger_ai_review', lambda *args, **kwargs: None)
    write_metadata(proposals_root)
    response = client.post(URL, json={'description': 'Test'})
    assert response.status_code == 502
    assert 'AI-controle kon niet worden voltooid' in response.json()['detail']


def test_too_long_description_returns_400(client, proposals_root):
    write_metadata(proposals_root)
    response = client.post(URL, json={'description': 'a' * 201})
    assert response.status_code == 400
    assert response.json()['detail']


def test_missing_proposal_type_returns_400(client, proposals_root):
    write_metadata(proposals_root)
    response = client.post('/approve?company=nouryon&version=v1', json={'description': 'Ok'})
    assert response.status_code == 400
    assert 'Proposaltype' in response.json()['detail']


def test_unknown_proposal_returns_404(client):
    response = client.post(URL, json={'description': 'Ok'})
    assert response.status_code == 404


def test_approving_twice_returns_409(client, proposals_root):
    write_metadata(proposals_root, status='AI_CHECKING_REVIEW')
    response = client.post(URL, json={'description': 'Tweede'})
    assert response.status_code == 409
    assert 'AI-controle is al bezig' in response.json()['detail']


def test_storage_error_returns_502(client, monkeypatch):
    def broken(*args, **kwargs):
        raise StorageError('Cannot connect to SFTP')

    monkeypatch.setattr(approve_router, 'approve_proposal', broken)
    response = client.post(URL, json={'description': 'Ok'})

    assert response.status_code == 502
    assert response.json()['detail'] == 'De bestanden zijn tijdelijk niet bereikbaar'


def test_storage_dependency_uses_the_configured_storage(monkeypatch):
    monkeypatch.setenv('SFTP_SHARED_HOST', '')
    assert isinstance(approve_router.get_proposal_storage(), LocalStorage)


def test_ai_retry_restarts_stuck_proposals(client, proposals_root, monkeypatch):
    # Setup stuck proposal
    folder = proposals_root / 'nouryon' / 'v1' / 'inbound'
    folder.mkdir(parents=True, exist_ok=True)
    meta_path = folder / 'metadata.json'
    meta_path.write_text(json.dumps({
        'customer': 'Nouryon',
        'status': 'AI_CHECKING_REVIEW',
        'ai_status': 'FAILED',
        'ai_review_error': 'Gemini 503 error',
    }), encoding='utf-8')

    triggered = []
    monkeypatch.setattr(approve_router, 'trigger_ai_review', lambda storage, comp, ver, pt: triggered.append((comp, ver, pt)))

    response = client.post('/ai-retry')
    assert response.status_code == 200
    body = response.json()
    assert body['status'] == 'ok'
    assert body['retried_count'] == 1
    assert body['retried_proposals'] == [{
        'company': 'nouryon',
        'version': 'v1',
        'proposal_type': 'inbound',
    }]

    # Check metadata updated
    updated_meta = json.loads(meta_path.read_text(encoding='utf-8'))
    assert updated_meta['ai_status'] == 'RUNNING'
    assert 'ai_review_error' not in updated_meta
    assert len(triggered) == 1
    assert triggered[0] == ('nouryon', 'v1', 'inbound')


def test_ai_retry_no_stuck_proposals(client, proposals_root):
    # Setup proposal not in AI_CHECKING_REVIEW
    folder = proposals_root / 'nouryon' / 'v1' / 'inbound'
    folder.mkdir(parents=True, exist_ok=True)
    meta_path = folder / 'metadata.json'
    meta_path.write_text(json.dumps({
        'customer': 'Nouryon',
        'status': 'READY_FOR_REVIEW',
        'ai_status': None,
    }), encoding='utf-8')

    response = client.post('/ai-retry')
    assert response.status_code == 200
    body = response.json()
    assert body['retried_count'] == 0
    assert body['retried_proposals'] == []


def test_trigger_ai_review_accepted_converts_and_saves_package(proposals_root, tmp_path, monkeypatch):
    packages_root = tmp_path / 'packages'
    monkeypatch.setattr(approve_router, 'get_packages_storage', lambda: LocalStorage(packages_root))

    storage = LocalStorage(proposals_root)
    folder = proposals_root / 'nouryon' / 'v1' / 'inbound'
    folder.mkdir(parents=True, exist_ok=True)
    excel_file = folder / 'proposal.xlsx'
    excel_file.write_bytes(make_proposal_workbook())

    meta_file = folder / 'proposal.json'
    meta_file.write_text(json.dumps({
        'customer': 'nouryon',
        'version': 'v1',
        'proposal_type': 'inbound',
        'status': 'AI_CHECKING_REVIEW',
        'filename': 'proposal.xlsx',
        'uploadUser': 'test_analyst',
    }), encoding='utf-8')

    monkeypatch.setattr('scripts.pipeline.run_review', lambda contents: {
        'decision': 'ACCEPTED',
        'summary': 'All mappings look consistent',
        'findings': [],
    })

    result = approve_router.trigger_ai_review(storage, 'nouryon', 'v1', 'inbound')
    assert result['decision'] == 'ACCEPTED'

    # Verify package is saved on packages storage
    pkg_file = packages_root / 'nouryon' / 'v1' / 'inbound' / 'MPackage.json'
    assert pkg_file.exists()
    pkg_data = json.loads(pkg_file.read_text(encoding='utf-8'))
    assert pkg_data['schema_version'] == '3.0'
    assert len(pkg_data['mappings']) == 1
    assert pkg_data['mappings'][0]['target_path'] == '/DEST/HEADER/DOC_NUM'
    assert pkg_data['mappings'][0]['expression'] == {'type': 'field', 'path': '/SRC/HEADER/NUMBER'}

    # Verify proposal files are removed from proposals storage after conversion
    assert not excel_file.exists()
    assert not meta_file.exists()
    assert not (proposals_root / 'nouryon').exists()


def test_trigger_ai_review_accepted_preserves_other_proposal_types(proposals_root, tmp_path, monkeypatch):
    packages_root = tmp_path / 'packages'
    monkeypatch.setattr(approve_router, 'get_packages_storage', lambda: LocalStorage(packages_root))

    storage = LocalStorage(proposals_root)
    # Create inbound proposal
    inbound_folder = proposals_root / 'nouryon' / 'v1' / 'inbound'
    inbound_folder.mkdir(parents=True, exist_ok=True)
    (inbound_folder / 'proposal.xlsx').write_bytes(make_proposal_workbook())
    (inbound_folder / 'proposal.json').write_text(json.dumps({
        'customer': 'nouryon',
        'version': 'v1',
        'proposal_type': 'inbound',
        'status': 'AI_CHECKING_REVIEW',
        'filename': 'proposal.xlsx',
        'uploadUser': 'test_analyst',
    }), encoding='utf-8')

    # Create outbound proposal for same company
    outbound_folder = proposals_root / 'nouryon' / 'v1' / 'outbound'
    outbound_folder.mkdir(parents=True, exist_ok=True)
    outbound_excel = outbound_folder / 'proposal.xlsx'
    outbound_excel.write_bytes(make_proposal_workbook())
    outbound_meta = outbound_folder / 'proposal.json'
    outbound_meta.write_text(json.dumps({
        'customer': 'nouryon',
        'version': 'v1',
        'proposal_type': 'outbound',
        'status': 'READY_FOR_REVIEW',
        'filename': 'proposal.xlsx',
    }), encoding='utf-8')

    monkeypatch.setattr('scripts.pipeline.run_review', lambda contents: {
        'decision': 'ACCEPTED',
        'summary': 'All mappings look consistent',
        'findings': [],
    })

    result = approve_router.trigger_ai_review(storage, 'nouryon', 'v1', 'inbound')
    assert result['decision'] == 'ACCEPTED'

    # Package created for inbound
    pkg_file = packages_root / 'nouryon' / 'v1' / 'inbound' / 'MPackage.json'
    assert pkg_file.exists()

    # Inbound deleted
    assert not inbound_folder.exists()

    # Outbound preserved
    assert outbound_folder.exists()
    assert outbound_excel.exists()
    assert outbound_meta.exists()


def test_trigger_ai_review_rejected_does_not_convert_or_save_package(proposals_root, tmp_path, monkeypatch):
    packages_root = tmp_path / 'packages'
    monkeypatch.setattr(approve_router, 'get_packages_storage', lambda: LocalStorage(packages_root))

    storage = LocalStorage(proposals_root)
    folder = proposals_root / 'nouryon' / 'v1' / 'inbound'
    folder.mkdir(parents=True, exist_ok=True)
    excel_file = folder / 'proposal.xlsx'
    excel_file.write_bytes(make_proposal_workbook())

    meta_file = folder / 'proposal.json'
    meta_file.write_text(json.dumps({
        'customer': 'nouryon',
        'version': 'v1',
        'proposal_type': 'inbound',
        'status': 'AI_CHECKING_REVIEW',
        'filename': 'proposal.xlsx',
        'uploadUser': 'test_analyst',
    }), encoding='utf-8')

    monkeypatch.setattr('scripts.pipeline.run_review', lambda contents: {
        'decision': 'REJECTED',
        'summary': 'Inconsistent mappings found',
        'findings': ['Invalid source path mapping'],
    })

    result = approve_router.trigger_ai_review(storage, 'nouryon', 'v1', 'inbound')
    assert result['decision'] == 'REJECTED'

    # Verify package was NOT created
    pkg_file = packages_root / 'nouryon' / 'v1' / 'inbound' / 'MPackage.json'
    assert not pkg_file.exists()

    # Verify proposal files are NOT removed
    assert excel_file.exists()
    assert meta_file.exists()

    # Verify metadata marked RETURNED; AI review succeeded (found mistakes), so ai_status is None
    updated_meta = json.loads(meta_file.read_text(encoding='utf-8'))
    assert updated_meta['status'] == 'RETURNED'
    assert updated_meta['ai_status'] is None
    assert 'package_path' not in updated_meta



# --- Story IT2627T06-63: status of the AI review and of the conversion -------

def make_reviewing_proposal(root):
    """A proposal that was just approved: AI review running, conversion not run."""
    folder = root / 'nouryon' / 'v1' / 'inbound'
    folder.mkdir(parents=True, exist_ok=True)
    (folder / 'proposal.xlsx').write_bytes(make_proposal_workbook())
    meta_file = folder / 'proposal.json'
    meta_file.write_text(json.dumps({
        'customer': 'nouryon', 'version': 'v1', 'proposal_type': 'inbound',
        'status': 'AI_CHECKING_REVIEW', 'filename': 'proposal.xlsx',
        'review_status': 'RUNNING', 'conversion_status': 'NOT_RUN',
    }), encoding='utf-8')
    return meta_file


def accepted_review(contents):
    return {'decision': 'ACCEPTED', 'summary': 'All mappings look consistent', 'findings': []}


def test_tc_63_02_conversion_runs_after_a_successful_review(proposals_root, tmp_path, monkeypatch):
    """TC-63-02: review 'Geslaagd' and conversion 'Bezig' while converting, then both 'Geslaagd'."""
    meta_file = make_reviewing_proposal(proposals_root)
    monkeypatch.setattr('scripts.pipeline.run_review', accepted_review)
    seen_during_conversion = {}

    def convert(pkg_storage, contents, company, version, proposal_type, **kwargs):
        seen_during_conversion.update(json.loads(meta_file.read_text(encoding='utf-8')))
        return None, 'nouryon/v1/inbound/MPackage.json'

    monkeypatch.setattr('services.packages.convert_excel_to_package', convert)

    result = approve_router.trigger_ai_review(
        LocalStorage(proposals_root), 'nouryon', 'v1', 'inbound', pkg_storage=LocalStorage(tmp_path / 'packages'))

    assert seen_during_conversion['review_status'] == 'SUCCEEDED'
    assert seen_during_conversion['conversion_status'] == 'RUNNING'
    assert result['conversion_status'] == 'SUCCEEDED'
    assert not meta_file.exists()  # converted proposals are removed, as before


def test_tc_63_02_approve_response_contains_both_statuses(client, proposals_root, monkeypatch):
    """TC-63-02: the approve response reports both steps as 'Geslaagd'."""
    monkeypatch.setattr('scripts.pipeline.run_review', accepted_review)
    write_metadata(proposals_root)

    body = client.post(URL, json={'description': 'Ok'}).json()

    assert body['review_status'] == 'SUCCEEDED'
    assert body['conversion_status'] == 'SUCCEEDED'


def test_tc_63_03_rejected_review_does_not_start_the_conversion(proposals_root, tmp_path, monkeypatch):
    """TC-63-03: review 'Mislukt', conversion stays 'Niet uitgevoerd'."""
    meta_file = make_reviewing_proposal(proposals_root)
    monkeypatch.setattr('scripts.pipeline.run_review', lambda contents: {
        'decision': 'REJECTED', 'summary': 'Tegenstrijdige mappings', 'findings': ['INCOTERMS1 twee keer gemapt'],
    })
    converted = []
    monkeypatch.setattr('services.packages.convert_excel_to_package', lambda *a, **k: converted.append(a))

    approve_router.trigger_ai_review(LocalStorage(proposals_root), 'nouryon', 'v1', 'inbound')

    meta = json.loads(meta_file.read_text(encoding='utf-8'))
    assert meta['review_status'] == 'FAILED'
    assert meta['conversion_status'] == 'NOT_RUN'
    assert converted == []


def test_tc_63_04_failed_conversion_keeps_the_proposal(proposals_root, tmp_path, monkeypatch):
    """TC-63-04: review 'Geslaagd', conversion 'Mislukt', and the proposal stays."""
    meta_file = make_reviewing_proposal(proposals_root)
    monkeypatch.setattr('scripts.pipeline.run_review', accepted_review)

    def broken(*args, **kwargs):
        raise OSError('Packages storage not reachable')

    monkeypatch.setattr('services.packages.convert_excel_to_package', broken)

    result = approve_router.trigger_ai_review(
        LocalStorage(proposals_root), 'nouryon', 'v1', 'inbound', pkg_storage=LocalStorage(tmp_path / 'packages'))

    meta = json.loads(meta_file.read_text(encoding='utf-8'))
    assert meta['review_status'] == 'SUCCEEDED'
    assert meta['conversion_status'] == 'FAILED'
    assert 'Packages storage not reachable' in meta['conversion_error']
    assert result['conversion_status'] == 'FAILED'


def test_tc_63_04_approve_returns_502_when_the_conversion_fails(client, proposals_root, monkeypatch):
    """TC-63-04: the analyst gets a clear message that the conversion failed."""
    monkeypatch.setattr('scripts.pipeline.run_review', accepted_review)

    def broken(*args, **kwargs):
        raise OSError('Packages storage not reachable')

    monkeypatch.setattr('services.packages.convert_excel_to_package', broken)
    write_metadata(proposals_root)

    response = client.post(URL, json={'description': 'Ok'})

    assert response.status_code == 502
    assert 'omzetting naar een mapping package is mislukt' in response.json()['detail']


def test_review_error_marks_the_review_as_failed(proposals_root, monkeypatch):
    """An error during the AI review: review 'Mislukt', conversion 'Niet uitgevoerd'."""
    meta_file = make_reviewing_proposal(proposals_root)

    def broken(contents):
        raise RuntimeError('Gemini not reachable')

    monkeypatch.setattr('scripts.pipeline.run_review', broken)

    assert approve_router.trigger_ai_review(LocalStorage(proposals_root), 'nouryon', 'v1', 'inbound') is None

    meta = json.loads(meta_file.read_text(encoding='utf-8'))
    assert meta['review_status'] == 'FAILED'
    assert meta['conversion_status'] == 'NOT_RUN'


def test_ai_retry_restarts_both_statuses(client, proposals_root, monkeypatch):
    """A restarted review starts again: review 'Bezig', conversion 'Niet uitgevoerd'."""
    meta_file = make_reviewing_proposal(proposals_root)
    meta = json.loads(meta_file.read_text(encoding='utf-8'))
    meta.update({'review_status': 'SUCCEEDED', 'conversion_status': 'FAILED', 'conversion_error': 'boom'})
    meta_file.write_text(json.dumps(meta), encoding='utf-8')
    monkeypatch.setattr(approve_router, 'trigger_ai_review', lambda *args, **kwargs: None)

    client.post('/ai-retry')

    updated = json.loads(meta_file.read_text(encoding='utf-8'))
    assert updated['review_status'] == 'RUNNING'
    assert updated['conversion_status'] == 'NOT_RUN'
    assert 'conversion_error' not in updated


# --- PR review story 63: failed steps and approving again ---------------------

def test_cleanup_error_after_conversion_keeps_both_steps_succeeded(proposals_root, tmp_path, monkeypatch):
    """The package is saved but removing the proposal fails: nothing is marked as failed."""
    meta_file = make_reviewing_proposal(proposals_root)
    monkeypatch.setattr('scripts.pipeline.run_review', accepted_review)
    monkeypatch.setattr('services.packages.convert_excel_to_package',
                        lambda *args, **kwargs: (None, 'nouryon/v1/inbound/MPackage.json'))

    def broken_delete(*args, **kwargs):
        raise StorageError('Proposals storage not reachable')

    monkeypatch.setattr('services.proposal_files.delete_proposal_after_conversion', broken_delete)

    result = approve_router.trigger_ai_review(
        LocalStorage(proposals_root), 'nouryon', 'v1', 'inbound', pkg_storage=LocalStorage(tmp_path / 'packages'))

    meta = json.loads(meta_file.read_text(encoding='utf-8'))
    assert result['conversion_status'] == 'SUCCEEDED'
    assert meta['review_status'] == 'SUCCEEDED'
    assert meta['conversion_status'] == 'SUCCEEDED'
    assert 'ai_review_error' not in meta
    assert 'Proposals storage not reachable' in meta['cleanup_error']


def test_failed_conversion_puts_the_proposal_back_in_review(proposals_root, tmp_path, monkeypatch):
    """After a failed conversion the analyst can approve the proposal again."""
    meta_file = make_reviewing_proposal(proposals_root)
    monkeypatch.setattr('scripts.pipeline.run_review', accepted_review)

    def broken(*args, **kwargs):
        raise OSError('Packages storage not reachable')

    monkeypatch.setattr('services.packages.convert_excel_to_package', broken)

    approve_router.trigger_ai_review(
        LocalStorage(proposals_root), 'nouryon', 'v1', 'inbound', pkg_storage=LocalStorage(tmp_path / 'packages'))

    assert json.loads(meta_file.read_text(encoding='utf-8'))['status'] == 'IN_REVIEW'


def test_review_error_puts_the_proposal_back_in_review(proposals_root, monkeypatch):
    meta_file = make_reviewing_proposal(proposals_root)

    def broken(contents):
        raise RuntimeError('Gemini not reachable')

    monkeypatch.setattr('scripts.pipeline.run_review', broken)

    approve_router.trigger_ai_review(LocalStorage(proposals_root), 'nouryon', 'v1', 'inbound')

    assert json.loads(meta_file.read_text(encoding='utf-8'))['status'] == 'IN_REVIEW'


def test_approving_again_after_a_failed_conversion_skips_the_ai_review(client, proposals_root, monkeypatch):
    """The AI already accepted this Excel, so only the conversion runs again."""
    meta_file = make_reviewing_proposal(proposals_root)
    meta = json.loads(meta_file.read_text(encoding='utf-8'))
    meta.update({'status': 'IN_REVIEW', 'review_status': 'SUCCEEDED', 'conversion_status': 'FAILED'})
    meta_file.write_text(json.dumps(meta), encoding='utf-8')

    def no_review(contents):
        raise AssertionError('the AI review must not run again')

    monkeypatch.setattr('scripts.pipeline.run_review', no_review)

    response = client.post(URL, json={'description': 'Opnieuw omzetten'})

    assert response.status_code == 200
    assert response.json()['conversion_status'] == 'SUCCEEDED'
    assert not meta_file.exists()


# --- Story IT2627T06-318: override an AI rejection ---------------------------

AI_FINDINGS = {'decision': 'REJECTED', 'summary': 'Tegenstrijdige mappings gevonden',
               'findings': ['INCOTERMS1 twee keer gemapt']}
SECRET_DESCRIPTION = 'Klant bevestigde dubbele INCOTERMS per mail'


def make_returned_proposal(root):
    """A proposal the AI rejected on content: status RETURNED with the AI findings."""
    folder = root / 'nouryon' / 'v1' / 'inbound'
    folder.mkdir(parents=True, exist_ok=True)
    (folder / 'proposal.xlsx').write_bytes(make_proposal_workbook())
    meta_file = folder / 'proposal.json'
    meta_file.write_text(json.dumps({
        'customer': 'nouryon', 'version': 'v1', 'proposal_type': 'inbound',
        'status': 'RETURNED', 'filename': 'proposal.xlsx', 'ai_status': None,
        'ai_review': AI_FINDINGS, 'review_status': 'FAILED', 'conversion_status': 'NOT_RUN',
    }), encoding='utf-8')
    return meta_file


@pytest.fixture
def no_review(monkeypatch):
    calls = []

    def review(contents):
        calls.append(contents)
        raise AssertionError('the AI review must not run on an override')

    monkeypatch.setattr('scripts.pipeline.run_review', review)
    return calls


@pytest.fixture
def conversions(monkeypatch):
    calls = []

    def convert(pkg_storage, contents, company, version, proposal_type, **kwargs):
        calls.append((company, version, proposal_type))
        return None, 'nouryon/v1/inbound/MPackage.json'

    monkeypatch.setattr('services.packages.convert_excel_to_package', convert)
    return calls


def test_override_returns_200_and_converts_once(client, proposals_root, no_review, conversions):
    meta_file = make_returned_proposal(proposals_root)

    response = client.post(URL, json={'description': 'Bewust afgeweken', 'override': True})

    assert response.status_code == 200
    body = response.json()
    assert body['overridden'] is True
    assert body['status'] == 'ACCEPTED'
    assert body['conversion_status'] == 'SUCCEEDED'
    assert body['approval_description'] == 'Bewust afgeweken'
    assert no_review == []  # run_review not called
    assert conversions == [('nouryon', 'v1', 'inbound')]  # converted exactly once
    assert not meta_file.exists()  # stored as a package, proposal removed


def test_normal_approval_is_not_overridden(client, proposals_root, monkeypatch):
    monkeypatch.setattr('scripts.pipeline.run_review', accepted_review)
    write_metadata(proposals_root)

    body = client.post(URL, json={'description': 'Ok'}).json()

    assert body['overridden'] is False


@pytest.mark.parametrize('status', ['IN_REVIEW', 'READY_FOR_REVIEW'])
def test_override_on_a_proposal_that_is_not_returned_returns_409(client, proposals_root, no_review,
                                                                conversions, status):
    write_metadata(proposals_root, status=status)

    response = client.post(URL, json={'description': 'Ok', 'override': True})

    assert response.status_code == 409
    assert 'afgekeurd' in response.json()['detail']
    assert conversions == []


def test_returned_proposal_without_override_returns_409(client, proposals_root, no_review, conversions):
    make_returned_proposal(proposals_root)

    response = client.post(URL, json={'description': 'Ok'})

    assert response.status_code == 409
    assert conversions == []


def test_override_twice_returns_409(client, proposals_root, no_review, monkeypatch):
    meta_file = make_returned_proposal(proposals_root)
    meta = json.loads(meta_file.read_text(encoding='utf-8'))
    meta['status'] = 'AI_CHECKING_REVIEW'
    meta_file.write_text(json.dumps(meta), encoding='utf-8')

    response = client.post(URL, json={'description': 'Ok', 'override': True})

    assert response.status_code == 409
    assert 'AI-controle is al bezig' in response.json()['detail']


def test_failed_conversion_on_override_returns_502(client, proposals_root, no_review, monkeypatch):
    """A technical error is never skipped by an override; status stays RETURNED so retry still requires override."""
    meta_file = make_returned_proposal(proposals_root)

    def broken(*args, **kwargs):
        raise OSError('Packages storage not reachable')

    monkeypatch.setattr('services.packages.convert_excel_to_package', broken)

    response = client.post(URL, json={'description': 'Ok', 'override': True})

    assert response.status_code == 502
    detail = response.json()['detail']
    assert 'AI-controle is overschreven' in detail
    assert 'omzetting naar een mapping package is mislukt' in detail
    assert 'geslaagd' not in detail
    meta = json.loads(meta_file.read_text(encoding='utf-8'))
    assert meta['status'] == 'RETURNED'
    assert meta['review_status'] == 'FAILED'
    assert meta['conversion_status'] == 'FAILED'
    assert meta['ai_review'] == AI_FINDINGS  # original findings stay recognisable
    assert meta['ai_review_overridden'] is True  # and so does the manual override


def test_retry_after_failed_override_conversion_requires_override_and_logs_warning(
    client, proposals_root, no_review, monkeypatch, caplog
):
    meta_file = make_returned_proposal(proposals_root)

    def broken(*args, **kwargs):
        raise OSError('Packages storage not reachable')

    monkeypatch.setattr('services.packages.convert_excel_to_package', broken)
    assert client.post(URL, json={'description': 'Ok', 'override': True}).status_code == 502

    # Normal approval is still rejected because the proposal stayed RETURNED
    assert client.post(URL, json={'description': 'Ok'}).status_code == 409

    # Retrying with override succeeds, skips AI review, and logs WARNING
    monkeypatch.setattr(
        'services.packages.convert_excel_to_package',
        lambda *args, **kwargs: (None, 'nouryon/v1/inbound/MPackage.json'),
    )
    caplog.clear()
    caplog.set_level(logging.INFO, logger='routers.approve')
    retry = client.post(URL, json={'description': 'Tweede poging', 'override': True})

    assert retry.status_code == 200
    assert retry.json()['overridden'] is True
    assert not meta_file.exists()
    assert no_review == []
    assert any(
        r.name == 'routers.approve' and r.levelno == logging.WARNING and 'override' in r.getMessage()
        for r in caplog.records
    )


def test_unexpected_error_on_override_returns_502_and_keeps_returned(client, proposals_root, no_review, monkeypatch):
    meta_file = make_returned_proposal(proposals_root)
    monkeypatch.setattr(approve_router, 'trigger_ai_review', lambda *args, **kwargs: None)

    response = client.post(URL, json={'description': 'Ok', 'override': True})

    assert response.status_code == 502
    assert 'omzetting na overschrijving kon niet worden voltooid' in response.json()['detail']
    assert meta_file.exists()


def test_override_is_logged_as_warning_without_sensitive_content(client, proposals_root, no_review,
                                                                 conversions, caplog):
    make_returned_proposal(proposals_root)
    caplog.set_level(logging.INFO, logger='routers.approve')

    client.post(URL, json={'description': SECRET_DESCRIPTION, 'override': True})

    overrides = [r for r in caplog.records
                 if r.name == 'routers.approve' and r.levelno == logging.WARNING and 'override' in r.getMessage()]
    assert len(overrides) == 1
    message = overrides[0].getMessage()
    for part in ('nouryon', 'v1', 'inbound'):
        assert part in message
    for record in caplog.records:
        text = record.getMessage()
        assert SECRET_DESCRIPTION not in text
        assert AI_FINDINGS['summary'] not in text
        assert AI_FINDINGS['findings'][0] not in text


def test_normal_approval_is_logged_as_info_without_warning(client, proposals_root, monkeypatch, caplog):
    monkeypatch.setattr('scripts.pipeline.run_review', accepted_review)
    write_metadata(proposals_root)
    caplog.set_level(logging.INFO, logger='routers.approve')

    client.post(URL, json={'description': SECRET_DESCRIPTION})

    approved = [r for r in caplog.records if r.name == 'routers.approve' and 'approved' in r.getMessage()]
    assert len(approved) == 1
    assert approved[0].levelno == logging.INFO
    for part in ('nouryon', 'v1', 'inbound'):
        assert part in approved[0].getMessage()
    assert not [r for r in caplog.records if r.levelno >= logging.WARNING]
    assert all(SECRET_DESCRIPTION not in r.getMessage() for r in caplog.records)


def test_invalid_mapping_rule_during_approve_returns_422_with_details(client, proposals_root, monkeypatch):
    """Story IT2627T06-287: invalid rules in v7 Excel fail with clear 422 message."""
    from tests.conftest import make_v7_workbook

    content = make_v7_workbook([[
        'MP-001', None, None, None,
        '/SHP_OBDLV_SAVE_REPLICA05/IDOC', 'E1BPOBDLVHDR', 'TEMPERATURE',
        'FIXED', '15.5',  # missing ', F' type code
    ]])

    folder = proposals_root / 'nouryon' / 'v1' / 'inbound'
    folder.mkdir(parents=True, exist_ok=True)
    (folder / 'proposal.xlsx').write_bytes(content)
    meta_file = folder / 'metadata.json'
    meta_file.write_text(json.dumps({'customer': 'Nouryon', 'status': 'In review', 'filename': 'proposal.xlsx'}),
                         encoding='utf-8')

    monkeypatch.setattr('scripts.pipeline.run_review', accepted_review)

    response = client.post(URL, json={'description': 'Test v7 validation'})

    assert response.status_code == 422
    detail = response.json()['detail']
    assert 'Row 3 (MP-001)' in detail
    assert 'FIXED' in detail
    meta = json.loads(meta_file.read_text(encoding='utf-8'))
    assert meta['status'] == 'IN_REVIEW'
    assert meta['ai_status'] is None
    assert meta['conversion_status'] == 'FAILED'
    assert 'Row 3 (MP-001)' in meta['conversion_error']

    # Validation errors must not be treated as stuck technical AI failures by /ai-retry
    retry_response = client.post('/ai-retry')
    assert retry_response.status_code == 200
    assert retry_response.json()['retried_count'] == 0


# --- Story IT2627T06-155: retry a failed AI run from the proposal overview -----

def make_proposal(root, company='nouryon', version='v1', proposal_type='inbound', **meta):
    """One proposal folder with proposal.json holding the given status fields."""
    folder = root / company / version / proposal_type
    folder.mkdir(parents=True, exist_ok=True)
    (folder / 'proposal.xlsx').write_bytes(make_proposal_workbook())
    meta_file = folder / 'proposal.json'
    meta_file.write_text(json.dumps({
        'customer': company, 'version': version, 'proposal_type': proposal_type,
        'filename': 'proposal.xlsx', **meta,
    }), encoding='utf-8')
    return meta_file


def stuck_keys(root, **filters):
    found = approve_router.find_stuck_proposals(LocalStorage(root), **filters)
    return [(loc.customer, loc.version, loc.proposal_type) for loc in found]


@pytest.fixture
def no_trigger(monkeypatch):
    calls = []
    monkeypatch.setattr(approve_router, 'trigger_ai_review', lambda storage, comp, ver, pt: calls.append((comp, ver, pt)))
    return calls


@pytest.mark.parametrize(('status', 'ai_status'), [
    ('AI_CHECKING_REVIEW', 'RUNNING'),
    ('AI_CHECKING_REVIEW', 'FAILED'),
    ('AI_CHECKING_REVIEW', None),
    ('RETURNED', 'FAILED'),
    ('IN_REVIEW', 'FAILED'),
])
def test_tc_155_find_stuck_proposals_finds_failed_ai_runs(proposals_root, status, ai_status):
    make_proposal(proposals_root, status=status, ai_status=ai_status)

    assert stuck_keys(proposals_root) == [('nouryon', 'v1', 'inbound')]


@pytest.mark.parametrize(('status', 'ai_status'), [
    ('RETURNED', None),
    ('RETURNED', 'RUNNING'),
    ('IN_REVIEW', None),
    ('IN_REVIEW', 'RUNNING'),
    ('READY_FOR_REVIEW', None),
    ('READY_FOR_REVIEW', 'FAILED'),
    ('AI_GENERATING', 'FAILED'),
    ('AI_GENERATING', 'RUNNING'),
])
def test_tc_155_find_stuck_proposals_ignores_other_statuses(proposals_root, status, ai_status):
    make_proposal(proposals_root, status=status, ai_status=ai_status)

    assert stuck_keys(proposals_root) == []


def test_tc_155_returned_without_ai_status_is_not_found_next_to_a_failed_one(proposals_root):
    # Content rejection without ai_status FAILED stays out; the technical failure is found
    make_proposal(proposals_root, version='v1', status='RETURNED')
    make_proposal(proposals_root, version='v2', status='RETURNED', ai_status='FAILED')

    assert stuck_keys(proposals_root) == [('nouryon', 'v2', 'inbound')]


def test_tc_155_find_stuck_proposals_filters_case_insensitively(proposals_root):
    for company, version, proposal_type in [
        ('nouryon', 'v1', 'inbound'), ('nouryon', 'v2', 'inbound'),
        ('nouryon', 'v1', 'outbound'), ('brunos', 'v1', 'inbound'),
    ]:
        make_proposal(proposals_root, company, version, proposal_type, status='IN_REVIEW', ai_status='FAILED')

    assert stuck_keys(proposals_root, company=' Nouryon ', version='V1', proposal_type='INBOUND') == [
        ('nouryon', 'v1', 'inbound')]
    assert sorted(stuck_keys(proposals_root, company='NOURYON')) == [
        ('nouryon', 'v1', 'inbound'), ('nouryon', 'v1', 'outbound'), ('nouryon', 'v2', 'inbound')]
    assert sorted(stuck_keys(proposals_root, proposal_type='Inbound')) == [
        ('brunos', 'v1', 'inbound'), ('nouryon', 'v1', 'inbound'), ('nouryon', 'v2', 'inbound')]


@pytest.mark.parametrize('status', ['RETURNED', 'IN_REVIEW'])
def test_tc_155_ai_retry_writes_ai_checking_review_and_running(client, proposals_root, no_trigger, status):
    meta_file = make_proposal(proposals_root, status=status, ai_status='FAILED',
                              ai_review_error='Gemini 503', review_status='FAILED', conversion_status='NOT_RUN')

    response = client.post('/ai-retry?company=nouryon&version=v1&proposalType=inbound')

    assert response.status_code == 200
    assert response.json() == {
        'status': 'ok',
        'retried_count': 1,
        'retried_proposals': [{'company': 'nouryon', 'version': 'v1', 'proposal_type': 'inbound'}],
    }
    meta = json.loads(meta_file.read_text(encoding='utf-8'))
    assert meta['status'] == 'AI_CHECKING_REVIEW'
    assert meta['ai_status'] == 'RUNNING'
    assert meta['review_status'] == 'RUNNING'
    assert meta['conversion_status'] == 'NOT_RUN'
    assert 'ai_review_error' not in meta
    assert no_trigger == [('nouryon', 'v1', 'inbound')]


def test_tc_155_ai_retry_only_retries_the_requested_proposal(client, proposals_root, no_trigger):
    target = make_proposal(proposals_root, 'nouryon', 'v1', 'inbound', status='IN_REVIEW', ai_status='FAILED')
    others = [
        make_proposal(proposals_root, 'nouryon', 'v2', 'inbound', status='IN_REVIEW', ai_status='FAILED'),
        make_proposal(proposals_root, 'nouryon', 'v1', 'outbound', status='RETURNED', ai_status='FAILED'),
        make_proposal(proposals_root, 'brunos', 'v1', 'inbound', status='IN_REVIEW', ai_status='FAILED'),
    ]

    response = client.post('/ai-retry?company=Nouryon&version=V1&proposalType=Inbound')

    assert response.json()['retried_count'] == 1
    assert json.loads(target.read_text(encoding='utf-8'))['status'] == 'AI_CHECKING_REVIEW'
    for meta_file in others:
        assert json.loads(meta_file.read_text(encoding='utf-8'))['ai_status'] == 'FAILED'
    assert no_trigger == [('nouryon', 'v1', 'inbound')]


def test_tc_155_ai_retry_with_unknown_filter_retries_nothing(client, proposals_root, no_trigger):
    meta_file = make_proposal(proposals_root, status='IN_REVIEW', ai_status='FAILED')

    response = client.post('/ai-retry?company=brunos&version=v1&proposalType=inbound')

    assert response.status_code == 200
    assert response.json()['retried_count'] == 0
    assert json.loads(meta_file.read_text(encoding='utf-8'))['status'] == 'IN_REVIEW'
    assert no_trigger == []


def test_tc_155_ai_retry_does_not_touch_a_content_rejection_without_ai_status(client, proposals_root, no_trigger):
    meta_file = make_proposal(proposals_root, status='RETURNED', ai_review=AI_FINDINGS)

    response = client.post('/ai-retry?company=nouryon&version=v1&proposalType=inbound')

    assert response.json()['retried_count'] == 0
    meta = json.loads(meta_file.read_text(encoding='utf-8'))
    assert meta['status'] == 'RETURNED'
    assert 'ai_status' not in meta
    assert no_trigger == []


def test_tc_155_ai_retry_skips_a_review_that_is_already_running(client, proposals_root, no_trigger, monkeypatch):
    meta_file = make_proposal(proposals_root, status='IN_REVIEW', ai_status='FAILED')
    monkeypatch.setattr(approve_router, '_active_reviews', {('nouryon', 'v1', 'inbound')})

    response = client.post('/ai-retry?company=nouryon&version=v1&proposalType=inbound')

    assert response.json()['retried_count'] == 0
    assert json.loads(meta_file.read_text(encoding='utf-8'))['ai_status'] == 'FAILED'
    assert no_trigger == []
