"""POST /upload (routers/upload.py): the uploaded files end up in the source folder in the
layout the incoming watcher expects, so the AI starts automatically.

Before returning success, the metadata document is created on the SFTP storage.
Only the upload router is mounted, so the watcher thread of api.py does not start.
"""
from __future__ import annotations

import json
import logging
import types

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from routers import upload as upload_router
from scripts.errors import StorageError
from services.incoming_watcher import IncomingWatcher
from services.proposals import AiStatus, ProposalRef, ProposalStatus, ProposalStore


@pytest.fixture
def incoming(tmp_path, monkeypatch):
    folder = tmp_path / 'source'
    monkeypatch.setattr(upload_router, 'incoming_dir', lambda: folder)
    return folder


@pytest.fixture
def store(tmp_path):
    return ProposalStore(tmp_path / 'sftp-shared' / 'proposals')


@pytest.fixture
def client(incoming, store):
    app = FastAPI()
    app.include_router(upload_router.router)
    app.dependency_overrides[upload_router.get_proposal_store] = lambda: store
    return TestClient(app)


def xml(name: str, content: bytes = b'<root />'):
    return ('files', (name, content, 'text/xml'))


def test_upload_stores_all_files_of_one_customer_together_in_the_source_folder(client, incoming, store):
    response = client.post('/upload', data={'customer_name': ' Ostavel ', 'proposal_type': 'inbound'},
                           files=[xml('order_1.xml', b'<a />'), xml('order_2.xml', b'<b />')])

    assert response.status_code == 201
    body = response.json()
    assert body['customer'] == 'Ostavel'
    assert body['proposal_type'] == 'inbound'
    assert body['files'] == ['order_1.xml', 'order_2.xml']
    [folder] = list(incoming.iterdir())
    assert folder.name == body['upload_id']
    assert '_ostavel_' in folder.name
    assert sorted(p.name for p in folder.iterdir()) == ['order_1.xml', 'order_2.xml', 'proposal_ref.json', 'upload.json']
    assert (folder / 'order_2.xml').read_bytes() == b'<b />'
    assert json.loads((folder / 'upload.json').read_text(encoding='utf-8')) == {
        'customer': 'Ostavel',
        'proposal_type': 'inbound',
    }
    ref_data = json.loads((folder / 'proposal_ref.json').read_text(encoding='utf-8'))
    assert ref_data['customer'] == 'Ostavel'
    assert ref_data['proposal_type'] == 'inbound'
    assert ref_data['folder'] == 'ostavel/v1/inbound'

    # The metadata document is created on SFTP right away
    [prop] = store.list_proposals()
    assert prop.customer == 'Ostavel'
    assert prop.version == 1
    assert prop.proposal_type == 'inbound'
    assert prop.status is ProposalStatus.AI_GENERATING
    assert (store.root / 'ostavel' / 'v1' / 'inbound' / 'proposal.json').is_file()


def test_every_upload_gets_its_own_folder(client, incoming):
    resp1 = client.post('/upload', data={'customer_name': 'Ostavel', 'proposal_type': 'inbound'}, files=[xml('order.xml')])
    assert resp1.status_code == 201
    resp2 = client.post('/upload', data={'customer_name': 'Brunos', 'proposal_type': 'outbound'}, files=[xml('order.xml')])
    assert resp2.status_code == 201

    assert len(list(incoming.iterdir())) == 2


def test_upload_rejected_if_company_already_has_active_proposal(client, incoming):
    resp1 = client.post('/upload', data={'customer_name': 'Ostavel', 'proposal_type': 'inbound'}, files=[xml('order.xml')])
    assert resp1.status_code == 201

    # Different proposal type for the same customer is allowed (IT2627T06-188 / TC-188-01)
    resp2 = client.post('/upload', data={'customer_name': 'Ostavel', 'proposal_type': 'outbound'}, files=[xml('order.xml')])
    assert resp2.status_code == 201

    # Same customer + same proposal type (case-insensitive) is rejected while active
    resp3 = client.post('/upload', data={'customer_name': 'ostavel', 'proposal_type': 'INBOUND'}, files=[xml('order.xml')])
    assert resp3.status_code == 400
    assert 'al een voorstel actief' in resp3.json()['detail']


def test_tc_188_01_upload_different_type_creates_v1_and_keeps_existing_untouched(client, incoming, store):
    # Precondition: Kelmont already has outbound v2
    ref_v1 = store.create_proposal('Kelmont', 'outbound')
    store.set_status(ref_v1, ProposalStatus.READY_FOR_REVIEW, None)
    ref_v2 = store.create_proposal('Kelmont', 'outbound')
    store.set_status(ref_v2, ProposalStatus.READY_FOR_REVIEW, None)
    outbound_meta_path = store.root / 'kelmont' / 'v2' / 'outbound' / 'proposal.json'
    outbound_before = outbound_meta_path.read_bytes()

    resp = client.post('/upload', data={'customer_name': 'Kelmont', 'proposal_type': 'inbound'}, files=[xml('order.xml')])

    assert resp.status_code == 201
    assert (store.root / 'kelmont' / 'v1' / 'inbound' / 'proposal.json').is_file()
    assert outbound_meta_path.read_bytes() == outbound_before
    rows = {(p.customer, p.proposal_type, p.version) for p in store.list_proposals()}
    assert ('Kelmont', 'inbound', 1) in rows
    assert ('Kelmont', 'outbound', 2) in rows


def test_tc_157_01_upload_after_failed_proposal_reuses_same_version(client, incoming, store):
    ref = store.create_proposal('Klant A', 'inbound')
    assert ref.version == 1
    stale_xlsx = store.root / ref.folder / 'MProposal-KlantA_V1.xlsx'
    stale_xlsx.write_bytes(b'old-broken-file')
    store.set_status(ref, ProposalStatus.AI_GENERATING, AiStatus.FAILED, error='AI failed')

    resp = client.post('/upload', data={'customer_name': 'Klant A', 'proposal_type': 'inbound'}, files=[xml('order.xml')])

    assert resp.status_code == 201
    assert not stale_xlsx.exists()
    all_rows = store.list_proposals(all_versions=True)
    assert len(all_rows) == 1
    assert (all_rows[0].customer, all_rows[0].version, all_rows[0].proposal_type) == ('Klant A', 1, 'inbound')
    assert (all_rows[0].status, all_rows[0].ai_status) == (ProposalStatus.AI_GENERATING, AiStatus.RUNNING)
    data = json.loads((store.root / 'klant-a' / 'v1' / 'inbound' / 'proposal.json').read_text(encoding='utf-8'))
    assert 'error' not in data


def test_upload_without_customer_is_refused(client, incoming):
    response = client.post('/upload', data={'customer_name': '  ', 'proposal_type': 'inbound'}, files=[xml('order.xml')])

    assert response.status_code == 400
    assert response.json()['detail'] == 'Upload mislukt: Vul eerst een klant in.'
    assert not incoming.exists()


@pytest.mark.parametrize('bad_type', ['', '   ', None])
def test_upload_without_proposal_type_is_refused(client, incoming, bad_type):
    data = {'customer_name': 'Ostavel'}
    if bad_type is not None:
        data['proposal_type'] = bad_type
    response = client.post('/upload', data=data, files=[xml('order.xml')])

    assert response.status_code == 400
    detail = response.json()['detail']
    assert 'proposal_type' in detail
    assert 'verplicht' in detail or 'required' in detail
    assert not incoming.exists()


@pytest.mark.parametrize('prop_type', ['inbound', 'outbound', 'inboud-accept'])
def test_upload_with_different_proposal_types(client, incoming, prop_type):
    response = client.post('/upload', data={'customer_name': 'Ostavel', 'proposal_type': prop_type},
                           files=[xml('order.xml')])

    assert response.status_code == 201
    assert response.json()['proposal_type'] == prop_type
    [folder] = list(incoming.iterdir())
    data = json.loads((folder / 'upload.json').read_text(encoding='utf-8'))
    assert data['proposal_type'] == prop_type


def test_upload_converts_proposal_type_to_lowercase(client, incoming):
    response = client.post('/upload', data={'customer_name': 'Ostavel', 'proposal_type': 'INBOUND'},
                           files=[xml('order.xml')])

    assert response.status_code == 201
    assert response.json()['proposal_type'] == 'inbound'
    [folder] = list(incoming.iterdir())
    data = json.loads((folder / 'upload.json').read_text(encoding='utf-8'))
    assert data['proposal_type'] == 'inbound'


def test_upload_with_a_file_that_is_not_xml_stores_nothing(client, incoming):
    response = client.post('/upload', data={'customer_name': 'Ostavel', 'proposal_type': 'inbound'},
                           files=[xml('order.xml'), ('files', ('order.pdf', b'%PDF', 'application/pdf'))])

    assert response.status_code == 400
    assert response.json()['detail'] == 'Upload mislukt: dit is geen XML-, JSON- of EDI-bestand.'
    assert not incoming.exists() or list(incoming.iterdir()) == []


def test_file_name_cannot_leave_the_upload_folder(client, incoming):
    response = client.post('/upload', data={'customer_name': 'Ostavel', 'proposal_type': 'inbound'},
                           files=[xml('../../evil.xml')])

    assert response.status_code == 201
    [folder] = list(incoming.iterdir())
    assert (folder / 'evil.xml').is_file()


def test_uploaded_files_are_picked_up_by_the_watcher(client, incoming, store):
    client.post('/upload', data={'customer_name': 'Ostavel', 'proposal_type': 'inbound'}, files=[xml('order.xml')])
    received = []

    def fake_ai(settings):  # stands in for the AI run: remembers which files it got
        received.append(sorted(p.name for p in settings.source_dir.glob('*.xml')))
        raise RuntimeError('stop after the hand-over')

    IncomingWatcher(incoming, store, run=fake_ai).run_once()

    assert received == [['order.xml']]
    [row] = store.list_proposals()
    assert row.customer == 'Ostavel'
    assert row.proposal_type == 'inbound'
    assert row.version == 1  # reused version 1; did not create version 2
    assert row.status is ProposalStatus.AI_GENERATING  # the AI run (fake) failed: "Mislukt"
    assert (store.root / 'ostavel' / 'v1' / 'inbound' / 'proposal.json').is_file()


def test_upload_fails_when_sftp_storage_fails(client, incoming, store, monkeypatch):
    def failing_create(customer, proposal_type='inbound', created_by='Analist A'):
        raise StorageError('Cannot connect to SFTP sftp-shared:22')

    monkeypatch.setattr(store, 'create_proposal', failing_create)
    response = client.post('/upload', data={'customer_name': 'Ostavel', 'proposal_type': 'inbound'}, files=[xml('order.xml')])

    assert response.status_code == 500
    assert 'Upload mislukt: kan metadata niet opslaan op SFTP server' in response.json()['detail']
    assert not incoming.exists() or list(incoming.iterdir()) == []


def test_watcher_reuses_existing_proposal_from_api_upload(client, incoming, store):
    response = client.post('/upload', data={'customer_name': 'Ostavel', 'proposal_type': 'inbound'}, files=[xml('order.xml')])
    assert response.status_code == 201

    # Initially on SFTP: version 1 created
    proposals = store.list_proposals()
    assert len(proposals) == 1
    assert proposals[0].version == 1
    assert proposals[0].proposal_type == 'inbound'

    # Watcher processes the upload
    watcher = IncomingWatcher(incoming, store, run=lambda s: None)
    watcher.run_once()

    # Still only 1 version exists on SFTP; watcher reused version 1
    proposals_after = store.list_proposals()
    assert len(proposals_after) == 1
    assert proposals_after[0].version == 1
    assert proposals_after[0].proposal_type == 'inbound'


def test_upload_creates_version_based_on_existing_packages(client, tmp_path, store):
    # Setup /Packages/Nouryon/v3
    pkg_v3 = tmp_path / 'sftp-shared' / 'packages' / 'Nouryon' / 'v3'
    pkg_v3.mkdir(parents=True)

    response = client.post('/upload', data={'customer_name': 'Nouryon', 'proposal_type': 'inbound'}, files=[xml('order.xml')])
    assert response.status_code == 201

    proposals = store.list_proposals()
    assert len(proposals) == 1
    assert proposals[0].customer == 'Nouryon'
    assert proposals[0].version == 4
    assert proposals[0].proposal_type == 'inbound'
    assert proposals[0].id == 'nouryon/v4/inbound'


def test_ai_retry_recovers_failed_uploads(client, incoming, store, monkeypatch):
    from services.proposals import AiStatus

    triggered = []
    monkeypatch.setattr(upload_router, 'trigger_watcher_retry', lambda s: triggered.append(s))

    # Create a proposal in store that failed
    ref = store.create_proposal('Ostavel', 'inbound')
    store.set_status(ref, ProposalStatus.AI_GENERATING, AiStatus.FAILED, error='Gemini failed')

    # Create a failed upload directory in incoming/failed
    failed_dir = incoming / 'failed' / '20261120-120000_ostavel_abc123'
    failed_dir.mkdir(parents=True)
    (failed_dir / 'order.xml').write_text('<root/>', encoding='utf-8')
    (failed_dir / 'upload.json').write_text(json.dumps({'customer': 'Ostavel', 'proposal_type': 'inbound'}), encoding='utf-8')
    (failed_dir / 'proposal_ref.json').write_text(
        json.dumps({'customer': 'Ostavel', 'version': ref.version, 'folder': ref.folder, 'proposal_type': 'inbound'}),
        encoding='utf-8',
    )
    (failed_dir / 'error.txt').write_text('Some error', encoding='utf-8')

    response = client.post('/ai-retry')
    assert response.status_code == 200
    data = response.json()
    assert data['status'] == 'ok'
    assert data['retried_count'] >= 1

    # Verify failed folder was moved back to incoming
    assert not failed_dir.exists()
    restored = list(incoming.glob('*ostavel*'))
    assert len(restored) == 1
    assert (restored[0] / 'order.xml').is_file()
    assert not (restored[0] / 'error.txt').exists()

    # Verify proposal status reset to RUNNING
    [p] = store.list_proposals()
    assert p.ai_status is AiStatus.RUNNING
    assert len(triggered) == 1


def test_ai_retry_resets_stuck_proposal_in_store_without_failed_dir(client, store):
    from services.proposals import AiStatus

    ref = store.create_proposal('Brunos', 'outbound')
    store.set_status(ref, ProposalStatus.AI_GENERATING, AiStatus.FAILED, error='Gemini 503')

    response = client.post('/ai-retry')
    assert response.status_code == 200
    data = response.json()
    assert data['status'] == 'ok'
    assert data['retried_count'] == 1

    [p] = store.list_proposals()
    assert p.ai_status is AiStatus.RUNNING



# --- Story IT2627T06-155: retry a failed AI run from the proposal overview -----

@pytest.fixture
def no_watcher(monkeypatch):
    calls = []
    monkeypatch.setattr(upload_router, 'trigger_watcher_retry', lambda s: calls.append(s))
    return calls


def failed(store, customer, proposal_type='inbound'):
    ref = store.create_proposal(customer, proposal_type)
    store.set_status(ref, ProposalStatus.AI_GENERATING, AiStatus.FAILED, error='Gemini 503')
    return ref


def test_tc_155_ai_retry_with_filters_resets_only_that_proposal(client, store, no_watcher):
    ref = failed(store, 'Ostavel', 'inbound')
    failed(store, 'Ostavel', 'outbound')
    failed(store, 'Brunos', 'inbound')

    response = client.post('/ai-retry', params={'customer': 'ostavel', 'version': 1, 'proposalType': 'INBOUND'})

    assert response.status_code == 200
    assert response.json() == {
        'status': 'ok',
        'retried_count': 1,
        'retried_proposals': [{'customer': 'Ostavel', 'version': 1, 'proposal_type': 'inbound',
                               'folder': ref.folder, 'status': 'reset-status'}],
    }
    rows = {(p.customer, p.proposal_type): p.ai_status for p in store.list_proposals(all_versions=True)}
    assert rows == {('Ostavel', 'inbound'): AiStatus.RUNNING, ('Ostavel', 'outbound'): AiStatus.FAILED,
                    ('Brunos', 'inbound'): AiStatus.FAILED}
    assert len(no_watcher) == 1


def test_tc_155_ai_retry_keeps_the_same_version(client, store, no_watcher):
    ref = failed(store, 'Ostavel')

    client.post('/ai-retry', params={'customer': 'Ostavel', 'version': 1, 'proposalType': 'inbound'})

    [proposal] = store.list_proposals(all_versions=True)
    assert (proposal.id, proposal.version) == (ref.folder, 1)
    assert proposal.status is ProposalStatus.AI_GENERATING
    assert proposal.ai_status is AiStatus.RUNNING


def test_tc_155_ai_retry_accepts_the_customer_folder_from_the_overview(client, incoming, store, no_watcher):
    uploaded = client.post('/upload', data={'customer_name': 'Klant B', 'proposal_type': 'inbound'},
                           files=[xml('order.xml')])
    assert uploaded.status_code == 201
    [row] = store.list_proposals()
    ref = ProposalRef(customer=row.customer, version=row.version, folder=row.id, proposal_type=row.proposal_type)
    store.set_status(ref, ProposalStatus.AI_GENERATING, AiStatus.FAILED, error='Gemini 503')
    upload_folder = incoming / uploaded.json()['upload_id']
    (incoming / 'failed').mkdir()
    failed_folder = upload_folder.rename(incoming / 'failed' / upload_folder.name)

    response = client.post('/ai-retry', params={
        'customer': row.id.split('/')[0], 'version': row.version, 'proposalType': row.proposal_type,
    })

    assert response.status_code == 200
    assert response.json()['retried_count'] == 1
    [proposal] = store.list_proposals(all_versions=True)
    assert (proposal.id, proposal.version, proposal.customer) == (ref.folder, 1, 'Klant B')
    assert proposal.ai_status is AiStatus.RUNNING
    assert not failed_folder.exists()
    assert (incoming / upload_folder.name / 'order.xml').is_file()
    assert len(no_watcher) == 1


def test_tc_155_ai_retry_with_other_version_finds_nothing(client, store, no_watcher):
    failed(store, 'Ostavel')

    response = client.post('/ai-retry', params={'customer': 'Ostavel', 'version': 2, 'proposalType': 'inbound'})

    assert response.json()['retried_count'] == 0
    [proposal] = store.list_proposals()
    assert proposal.ai_status is AiStatus.FAILED


def test_tc_155_ai_retry_with_invalid_version_returns_422(client, store, no_watcher):
    response = client.post('/ai-retry', params={'customer': 'Ostavel', 'version': 'v1'})

    assert response.status_code == 422
    assert no_watcher == []


def test_upload_accepts_xml_without_xml_extension_based_on_header(client, incoming, store):
    response = client.post(
        '/upload',
        data={'customer_name': 'Ostavel', 'proposal_type': 'inbound'},
        files=[('files', ('order_payload.dat', b'<?xml version="1.0"?><Order><Id>1</Id></Order>', 'application/octet-stream'))],
    )

    assert response.status_code == 201
    assert response.json()['files'] == ['order_payload.dat']
    received = []

    def fake_ai(settings):
        from scripts.file_type import find_xml_files
        received.append([p.name for p in find_xml_files(settings.source_dir)])
        raise RuntimeError('stop after hand-over')

    IncomingWatcher(incoming, store, run=fake_ai).run_once()
    assert received == [['order_payload.dat']]


@pytest.mark.parametrize('content', [
    b'%PDF-1.4 fake pdf',
    b'\x50\x4b\x03\x04fake zip',
    b'plain text disguised as xml',
    b'<!DOCTYPE html><html></html>',
    b'',
])
def test_upload_rejects_spoofed_xml_extension_with_non_xml_bytes(client, incoming, content):
    response = client.post(
        '/upload',
        data={'customer_name': 'Ostavel', 'proposal_type': 'inbound'},
        files=[('files', ('spoofed.xml', content, 'text/xml'))],
    )

    assert response.status_code == 400
    assert response.json()['detail'].startswith('Upload mislukt:')
    assert not incoming.exists() or list(incoming.iterdir()) == []


# --- Story IT2627T06-294: SFTP errors after a failed upload are logged ------
@pytest.mark.parametrize('status_update_fails', [False, True])
def test_failed_status_update_after_a_failed_upload_is_logged(client, incoming, store, monkeypatch, caplog,
                                                              status_update_fails):
    def failing_replace(source, target):
        raise OSError('disk full')

    # Only the router's os.replace fails: the files cannot be handed to the watcher
    monkeypatch.setattr(upload_router, 'os', types.SimpleNamespace(replace=failing_replace))
    if status_update_fails:
        def failing_set_status(*args, **kwargs):
            raise StorageError('SFTP connection lost')

        monkeypatch.setattr(store, 'set_status', failing_set_status)

    response = client.post('/upload', data={'customer_name': 'Ostavel', 'proposal_type': 'inbound'},
                           files=[xml('order.xml')])

    # The response is the same whether or not the status update worked
    assert response.status_code == 500
    assert response.json()['detail'] == 'Upload mislukt: disk full'
    errors = [r.getMessage() for r in caplog.records if r.name == 'routers.upload' and r.levelno == logging.ERROR]
    status_logged = [m for m in errors if 'as failed on SFTP' in m]
    if status_update_fails:
        assert len(status_logged) == 1
        assert status_logged[0].endswith(': SFTP connection lost')
    else:
        assert status_logged == []
        [proposal] = store.list_proposals()
        assert proposal.ai_status is AiStatus.FAILED
    assert any('Failed to save uploaded files' in m for m in errors)
