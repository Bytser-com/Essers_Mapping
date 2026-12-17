"""Retry of a failed AI run (services/retry.py), story IT2627T06-155:
"Als analist wil ik een mislukte AI-run opnieuw kunnen starten vanuit het proposal-overzicht".

No real Gemini or SFTP: the store is a temporary folder, the AI run is a fake runner.
"""
from __future__ import annotations

import json
import logging
from pathlib import Path

import pytest

from scripts.errors import QuotaExceededError
from scripts.models import MappingResult
from services.incoming_watcher import IncomingWatcher
from services.proposals import AiStatus, ProposalStatus, ProposalStore
from services.retry import retry_failed_proposals


@pytest.fixture
def store(tmp_path):
    return ProposalStore(tmp_path / 'storage')


@pytest.fixture
def incoming(tmp_path):
    return tmp_path / 'incoming'


def failed_proposal(store, customer='Ostavel', proposal_type='inbound'):
    ref = store.create_proposal(customer, proposal_type)
    store.set_status(ref, ProposalStatus.AI_GENERATING, AiStatus.FAILED, error='Gemini 503')
    return ref


def statuses(store):
    return {(p.customer, p.version, p.proposal_type): (p.status, p.ai_status)
            for p in store.list_proposals(all_versions=True)}


def failed_upload(incoming: Path, ref, name='20261120-120000_ostavel_abc123'):
    """An upload the watcher gave up on: moved to incoming/failed with error.txt."""
    folder = incoming / 'failed' / name
    folder.mkdir(parents=True)
    (folder / 'order.xml').write_text('<Order><ID>ABCD1234</ID></Order>', encoding='utf-8')
    (folder / 'upload.json').write_text(
        json.dumps({'customer': ref.customer, 'proposal_type': ref.proposal_type}), encoding='utf-8')
    (folder / 'proposal_ref.json').write_text(json.dumps({
        'customer': ref.customer, 'version': ref.version, 'folder': ref.folder, 'proposal_type': ref.proposal_type,
    }), encoding='utf-8')
    (folder / 'error.txt').write_text('Gemini 503', encoding='utf-8')
    return folder


def test_tc_155_failed_proposal_is_reset_to_ai_generating_and_running(store, incoming):
    ref = failed_proposal(store)

    retried = retry_failed_proposals(store, incoming)

    assert retried == [{'customer': 'Ostavel', 'version': 1, 'proposal_type': 'inbound',
                        'folder': ref.folder, 'status': 'reset-status'}]
    assert statuses(store) == {('Ostavel', 1, 'inbound'): (ProposalStatus.AI_GENERATING, AiStatus.RUNNING)}


def test_tc_155_retry_keeps_the_same_version_and_adds_no_row(store, incoming, tmp_path):
    ref = failed_proposal(store)

    retry_failed_proposals(store, incoming, customer='Ostavel', version=1, proposal_type='inbound')

    [proposal] = store.list_proposals(all_versions=True)
    assert (proposal.version, proposal.id) == (1, ref.folder)
    assert [p.parent.name for p in (tmp_path / 'storage').rglob('proposal.json')] == ['inbound']


def test_tc_155_retry_removes_the_old_error(store, incoming, tmp_path):
    ref = failed_proposal(store)

    retry_failed_proposals(store, incoming)

    meta = json.loads((tmp_path / 'storage' / ref.folder / 'proposal.json').read_text(encoding='utf-8'))
    assert 'error' not in meta


@pytest.mark.parametrize('customer', ['ostavel', 'OSTAVEL', ' Ostavel '])
def test_tc_155_customer_filter_is_case_insensitive(store, incoming, customer):
    failed_proposal(store, 'Ostavel')
    failed_proposal(store, 'Brunos')

    retried = retry_failed_proposals(store, incoming, customer=customer)

    assert [r['customer'] for r in retried] == ['Ostavel']
    assert statuses(store)[('Brunos', 1, 'inbound')] == (ProposalStatus.AI_GENERATING, AiStatus.FAILED)


@pytest.mark.parametrize(('customer', 'customer_filter'), [
    ('Klant B', 'klant-b'),
    ('Klant B', ' Klant B '),
    ('Voorbeeldbedrijf Ä & Co', 'voorbeeldbedrijf-a-co'),
])
@pytest.mark.parametrize('source', ['store', 'failed', 'processing'])
def test_tc_155_retry_accepts_customer_name_or_folder(store, incoming, customer, customer_filter, source):
    ref = failed_proposal(store, customer)
    failed_proposal(store, 'Andere klant')
    folder = None
    if source != 'store':
        folder = failed_upload(incoming, ref)
        if source == 'processing':
            folder = folder.rename(incoming / 'upload.processing')

    retried = retry_failed_proposals(store, incoming, customer=customer_filter, version=1, proposal_type='inbound')

    assert len(retried) == 1
    assert retried[0]['customer'] == customer
    assert retried[0]['version'] == 1
    rows = store.list_proposals(all_versions=True)
    assert len(rows) == 2
    [target] = [row for row in rows if row.customer == customer]
    assert (target.id, target.version, target.ai_status) == (ref.folder, 1, AiStatus.RUNNING)
    assert statuses(store)[('Andere klant', 1, 'inbound')] == (ProposalStatus.AI_GENERATING, AiStatus.FAILED)
    if source == 'failed':
        assert not folder.exists()
        assert (incoming / folder.name / 'order.xml').is_file()
    elif source == 'processing':
        assert (folder / 'order.xml').is_file()


@pytest.mark.parametrize('proposal_type', ['outbound', 'OUTBOUND', 'Outbound'])
def test_tc_155_type_filter_is_case_insensitive(store, incoming, proposal_type):
    failed_proposal(store, 'Ostavel', 'inbound')
    failed_proposal(store, 'Ostavel', 'outbound')

    retried = retry_failed_proposals(store, incoming, customer='Ostavel', proposal_type=proposal_type)

    assert [(r['customer'], r['proposal_type']) for r in retried] == [('Ostavel', 'outbound')]
    assert statuses(store)[('Ostavel', 1, 'inbound')] == (ProposalStatus.AI_GENERATING, AiStatus.FAILED)


def test_tc_155_version_filter_only_retries_that_version(store, incoming):
    ref = failed_proposal(store)

    assert retry_failed_proposals(store, incoming, customer='Ostavel', version=2) == []
    assert statuses(store)[('Ostavel', 1, 'inbound')] == (ProposalStatus.AI_GENERATING, AiStatus.FAILED)

    retried = retry_failed_proposals(store, incoming, customer='Ostavel', version=ref.version)
    assert [r['version'] for r in retried] == [1]


@pytest.mark.parametrize(('status', 'ai_status'), [
    (ProposalStatus.AI_GENERATING, AiStatus.RUNNING),
    (ProposalStatus.READY_FOR_REVIEW, None),
    (ProposalStatus.IN_REVIEW, None),
])
def test_tc_155_proposals_that_did_not_fail_are_not_retried(store, incoming, status, ai_status):
    ref = store.create_proposal('Ostavel', 'inbound')
    store.set_status(ref, status, ai_status)

    assert retry_failed_proposals(store, incoming) == []
    assert statuses(store)[('Ostavel', 1, 'inbound')] == (status, ai_status)


def test_tc_155_failed_upload_folder_is_moved_back_to_incoming(store, incoming):
    ref = failed_proposal(store)
    folder = failed_upload(incoming, ref)

    retried = retry_failed_proposals(store, incoming, customer='OSTAVEL', version=1, proposal_type='INBOUND')

    assert [r['status'] for r in retried] == ['re-queued']
    assert not folder.exists()
    restored = incoming / folder.name
    assert (restored / 'order.xml').is_file()
    assert not (restored / 'error.txt').exists()
    assert statuses(store) == {('Ostavel', 1, 'inbound'): (ProposalStatus.AI_GENERATING, AiStatus.RUNNING)}


def test_tc_155_failed_upload_of_another_customer_stays_in_failed(store, incoming):
    ref = failed_proposal(store, 'Brunos')
    folder = failed_upload(incoming, ref, name='20261120-120000_brunos_abc123')

    assert retry_failed_proposals(store, incoming, customer='Ostavel') == []
    assert folder.is_dir()


def test_tc_155_retried_upload_is_generated_again_with_the_same_version(store, incoming, tmp_path):
    # Integration with the watcher: first run fails for good, retry, second run succeeds
    upload = incoming / 'upload-1'
    upload.mkdir(parents=True)
    (upload / 'order.xml').write_text('<Order><ID>ABCD1234</ID></Order>', encoding='utf-8')
    (upload / 'upload.json').write_text(json.dumps({'customer': 'Ostavel', 'proposal_type': 'inbound'}),
                                        encoding='utf-8')
    errors = [QuotaExceededError('daily quota exceeded', code=429)]

    def run(settings):
        if errors:
            raise errors.pop(0)
        workbook = tmp_path / 'finished.xlsx'
        workbook.write_bytes(b'generated-workbook-test')
        return MappingResult(run_id='test', run_dir=tmp_path, workbook_path=workbook,
                             mapping_rows=1, placeholders=0, rejected_proposals=0, structural_issues=0)

    watcher = IncomingWatcher(incoming, store, run=run)
    assert watcher.run_once() == 1
    [failed] = store.list_proposals(all_versions=True)
    assert failed.ai_status is AiStatus.FAILED

    retried = retry_failed_proposals(store, incoming, customer='ostavel', version=1, proposal_type='inbound')
    assert [r['status'] for r in retried] == ['re-queued']
    assert watcher.run_once() == 1

    [done] = store.list_proposals(all_versions=True)
    assert (done.id, done.version) == (failed.id, 1)
    assert done.status is ProposalStatus.READY_FOR_REVIEW
    assert done.ai_status is None


# --- Story IT2627T06-294: errors during a retry are logged ------------------
def test_unreadable_proposal_ref_of_a_waiting_upload_is_logged(store, incoming, caplog):
    folder = incoming / 'upload-1.retry'
    folder.mkdir(parents=True)
    (folder / 'proposal_ref.json').write_text('{not json', encoding='utf-8')

    retried = retry_failed_proposals(store, incoming)

    # The upload is still made due now, without a proposal
    assert retried == [{'customer': 'upload-1.retry', 'version': None, 'proposal_type': None,
                        'folder': 'upload-1.retry', 'status': 'reset-processing'}]
    [record] = [r for r in caplog.records if r.name == 'services.retry']
    assert record.levelno == logging.WARNING
    assert 'Failed to parse proposal_ref in upload-1.retry' in record.getMessage()


def test_failed_status_update_does_not_count_as_retried(store, incoming, monkeypatch, caplog):
    ref = failed_proposal(store)

    def failing_set_status(*args, **kwargs):
        raise OSError('SFTP connection lost')

    monkeypatch.setattr(store, 'set_status', failing_set_status)

    assert retry_failed_proposals(store, incoming) == []
    assert statuses(store) == {('Ostavel', 1, 'inbound'): (ProposalStatus.AI_GENERATING, AiStatus.FAILED)}
    [record] = [r for r in caplog.records if r.name == 'services.retry']
    assert record.levelno == logging.WARNING
    assert record.getMessage() == f'Failed to set status for {ref.id}: SFTP connection lost'
