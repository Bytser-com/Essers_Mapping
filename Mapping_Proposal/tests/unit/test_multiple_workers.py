"""Several replicas handle uploads from the same shared folder (story IT2627T06-288).

User story: "Als beheerder wil ik dat uploads slechts door één actieve worker tegelijk verwerkt
worden, zodat meerdere Kubernetes-replicas geen dubbele AI-aanroepen of conflicterende
mappingvoorstellen veroorzaken."

Every IncomingWatcher below plays one replica. They share the incoming folder and the proposal
storage, like the pods share the staging volume and the SFTP server. Gemini is replaced by a fake
run that counts its calls per upload.
"""
from __future__ import annotations

import json
import threading
import time
from collections import Counter
from pathlib import Path

from scripts.errors import QuotaExceededError
from scripts.models import MappingResult
from scripts.pipeline import _fingerprint_name
from scripts.upload_names import upload_base_name
from services.incoming_watcher import HEARTBEAT_FILE, IncomingWatcher
from services.proposals import AiStatus, ProposalStatus, ProposalStore
from services.reuse_claims import claim_failed_version


def _upload(incoming: Path, upload_id: str, customer: str) -> None:
    folder = incoming / upload_id
    folder.mkdir(parents=True)
    (folder / 'order.xml').write_text(f'<Order><ID>{upload_id}</ID></Order>', encoding='utf-8')
    (folder / 'upload.json').write_text(json.dumps({'customer': customer}), encoding='utf-8')


class FakeAi:
    """Counts the AI runs per upload; optionally slow, failing or with a hook during the run."""

    def __init__(self, tmp_path: Path, delay: float = 0.0):
        self.tmp_path = tmp_path
        self.delay = delay
        self.calls: Counter[str] = Counter()
        self.errors: list[Exception] = []
        self.during_run = None
        self._lock = threading.Lock()

    def __call__(self, settings):
        upload_id = upload_base_name(settings.source_dir.name)
        with self._lock:
            self.calls[upload_id] += 1
            error = self.errors.pop(0) if self.errors else None
        if self.during_run:
            self.during_run(settings.source_dir)
        time.sleep(self.delay)
        if error:
            raise error
        workbook = self.tmp_path / f'{upload_id}.xlsx'
        workbook.write_bytes(b'generated-workbook-test')
        return MappingResult(run_id=upload_id, run_dir=self.tmp_path, workbook_path=workbook,
                             mapping_rows=1, placeholders=0, rejected_proposals=0, structural_issues=0)


class FakeClock:
    def __init__(self):
        self.now = 1000.0

    def __call__(self) -> float:
        return self.now


def _running(incoming: Path) -> list[Path]:
    return sorted(incoming.glob('*.processing'))


def test_tc_288_01_two_workers_handle_every_upload_exactly_once(tmp_path):
    incoming = tmp_path / 'incoming'
    store = ProposalStore(tmp_path / 'storage')
    for n in range(8):
        _upload(incoming, f'upload-{n}', f'Klant {n}')
    ai = FakeAi(tmp_path, delay=0.02)
    workers = [IncomingWatcher(incoming, store, run=ai) for _ in range(2)]
    start = threading.Barrier(len(workers))

    def replica(watcher: IncomingWatcher) -> None:
        start.wait()
        while watcher.run_once():
            pass

    threads = [threading.Thread(target=replica, args=(watcher,)) for watcher in workers]
    for thread in threads:
        thread.start()
    for thread in threads:
        thread.join(timeout=30)

    assert ai.calls == Counter({f'upload-{n}': 1 for n in range(8)})
    proposals = store.list_proposals()
    assert len(proposals) == 8
    assert {p.status for p in proposals} == {ProposalStatus.READY_FOR_REVIEW}
    assert list(incoming.iterdir()) == []


def test_tc_288_02_a_running_upload_is_not_started_by_another_worker(tmp_path):
    incoming = tmp_path / 'incoming'
    store = ProposalStore(tmp_path / 'storage')
    _upload(incoming, 'upload-1', 'Ostavel')
    ai = FakeAi(tmp_path)
    clock = FakeClock()
    first = IncomingWatcher(incoming, store, run=ai)
    second = IncomingWatcher(incoming, store, run=ai, clock=clock)

    [claimed] = first.register_new_uploads()  # the first worker owns it and is about to run the AI
    assert second.run_once() == 0
    for _ in range(10):  # the owner keeps beating, so the upload is never taken over
        clock.now += 60
        first.heartbeats._beat(claimed.folder)
        assert second.run_once() == 0

    assert ai.calls == Counter()
    assert first.process(claimed)
    assert ai.calls == Counter({'upload-1': 1})
    [proposal] = store.list_proposals()
    assert proposal.status is ProposalStatus.READY_FOR_REVIEW


def test_tc_288_03_upload_of_a_stopped_worker_is_taken_over_and_resumed(tmp_path, monkeypatch):
    monkeypatch.setenv('UPLOAD_STALE_SECONDS', '120')
    monkeypatch.setenv('AI_RETRY_MAX_ATTEMPTS', '3')
    incoming = tmp_path / 'incoming'
    store = ProposalStore(tmp_path / 'storage')
    _upload(incoming, 'upload-1', 'Ostavel')
    ai = FakeAi(tmp_path)
    clock = FakeClock()
    crashed = IncomingWatcher(incoming, store, run=ai)
    [claimed] = crashed.register_new_uploads()
    crashed.heartbeats.release(claimed.folder)  # the pod dies: no more heartbeats
    other = IncomingWatcher(incoming, store, run=ai, clock=clock)

    assert other.run_once() == 0  # first sight of the heartbeat
    clock.now += 119
    assert other.run_once() == 0  # not stale yet
    clock.now += 2
    assert other.run_once() == 1  # no heartbeat for 121 s: taken over and resumed

    assert ai.calls == Counter({'upload-1': 1})
    [proposal] = store.list_proposals()
    assert proposal.version == 1  # the same proposal, no second row
    assert proposal.status is ProposalStatus.READY_FOR_REVIEW
    assert list(incoming.iterdir()) == []


def test_tc_288_04_a_worker_that_keeps_stopping_ends_in_failed(tmp_path, monkeypatch):
    monkeypatch.setenv('AI_RETRY_MAX_ATTEMPTS', '1')
    incoming = tmp_path / 'incoming'
    store = ProposalStore(tmp_path / 'storage')
    _upload(incoming, 'upload-1', 'Ostavel')
    ai = FakeAi(tmp_path)
    clock = FakeClock()
    crashed = IncomingWatcher(incoming, store, run=ai)
    [claimed] = crashed.register_new_uploads()
    crashed.heartbeats.release(claimed.folder)
    other = IncomingWatcher(incoming, store, run=ai, clock=clock)

    other.run_once()
    clock.now += 1000
    other.run_once()

    assert ai.calls == Counter()
    [proposal] = store.list_proposals()
    assert proposal.ai_status is AiStatus.FAILED
    assert 'stopped' in (incoming / 'failed' / 'upload-1' / 'error.txt').read_text(encoding='utf-8')


def test_tc_288_05_a_due_retry_is_claimed_by_one_worker_only(tmp_path, monkeypatch):
    monkeypatch.setenv('AI_RETRY_MAX_ATTEMPTS', '3')
    monkeypatch.setenv('AI_RETRY_DELAY_SECONDS', '0')
    incoming = tmp_path / 'incoming'
    store = ProposalStore(tmp_path / 'storage')
    _upload(incoming, 'upload-1', 'Ostavel')
    ai = FakeAi(tmp_path)
    ai.errors.append(QuotaExceededError('Gemini is overloaded (503)', code=503))
    IncomingWatcher(incoming, store, run=ai).run_once()
    assert (incoming / 'upload-1.retry' / 'retry_state.json').is_file()

    workers = [IncomingWatcher(incoming, store, run=ai) for _ in range(4)]
    start = threading.Barrier(len(workers))
    claims: list[int] = []

    def replica(watcher: IncomingWatcher) -> None:
        start.wait()
        claims.append(len(watcher.ready_retries()))

    threads = [threading.Thread(target=replica, args=(watcher,)) for watcher in workers]
    for thread in threads:
        thread.start()
    for thread in threads:
        thread.join(timeout=30)

    assert sorted(claims) == [0, 0, 0, 1]
    assert len(_running(incoming)) == 1


def test_tc_288_06_retry_and_checkpoint_folder_survive_a_new_claim(tmp_path, monkeypatch):
    """The folder gets a new name per claim; the checkpoints of the pipeline must not depend on it."""
    first = tmp_path / 'incoming' / '20261211-101500_ostavel_a1b2c3.1a2b3c4d.processing'
    resumed = tmp_path / 'incoming' / '20261211-101500_ostavel_a1b2c3.9f8e7d6c.processing'
    other_upload = tmp_path / 'incoming' / '20261211-101600_ostavel_d4e5f6.1a2b3c4d.processing'

    name = _fingerprint_name(first / 'order.xml', first)
    assert name == '20261211-101500_ostavel_a1b2c3/order.xml'
    assert _fingerprint_name(resumed / 'order.xml', resumed) == name
    assert _fingerprint_name(other_upload / 'order.xml', other_upload) != name


def test_tc_288_07_a_worker_that_lost_its_upload_does_not_finish_it(tmp_path):
    incoming = tmp_path / 'incoming'
    store = ProposalStore(tmp_path / 'storage')
    _upload(incoming, 'upload-1', 'Ostavel')
    ai = FakeAi(tmp_path)
    slow = IncomingWatcher(incoming, store, run=ai)
    [claimed] = slow.register_new_uploads()
    taken_over = incoming / 'upload-1.0000aaaa.processing'

    def another_worker_takes_over(source_dir: Path) -> None:
        source_dir.rename(taken_over)
        slow.heartbeats._beat(source_dir)  # the next heartbeat notices the folder is gone

    ai.during_run = another_worker_takes_over
    ai.errors.append(QuotaExceededError('Gemini is overloaded (503)', code=503))
    slow.process(claimed)  # its AI run then fails: it must not reschedule or fail an upload it lost

    assert taken_over.is_dir() and (taken_over / 'order.xml').is_file()  # left for the new owner
    assert not (taken_over / 'retry_state.json').exists()
    assert not (incoming / 'upload-1.retry').exists()
    assert not (incoming / 'failed').exists()


def test_tc_288_08_heartbeat_marks_the_owner(tmp_path):
    incoming = tmp_path / 'incoming'
    store = ProposalStore(tmp_path / 'storage')
    _upload(incoming, 'upload-1', 'Ostavel')
    watcher = IncomingWatcher(incoming, store, run=FakeAi(tmp_path))

    [claimed] = watcher.register_new_uploads()

    beat = json.loads((claimed.folder / HEARTBEAT_FILE).read_text(encoding='utf-8'))
    assert beat['owner'] == watcher.heartbeats.owner
    assert upload_base_name(claimed.folder.name) == 'upload-1'


def test_tc_288_09_a_failed_version_is_reused_by_one_upload_only(tmp_path):
    store = ProposalStore(tmp_path / 'storage')
    incoming = tmp_path / 'incoming'
    failed = store.create_proposal('Klant A', 'inbound')
    store.set_status(failed, ProposalStatus.AI_GENERATING, AiStatus.FAILED, error='AI failed')
    [row] = store.list_proposals(all_versions=True)
    asked: list[str] = []

    def guard(key: str) -> bool:
        asked.append(key)
        return claim_failed_version(key, incoming)

    winner = store.create_proposal('Klant A', 'inbound', reuse_guard=guard)

    assert winner.version == 1  # the failed version is reused ...
    assert asked == [f'klant-a/v1/inbound@{row.uploaded_at.isoformat()}']
    assert not claim_failed_version(asked[0], incoming)  # ... by this upload only


def test_tc_288_10_the_other_upload_gets_a_new_version(tmp_path):
    store = ProposalStore(tmp_path / 'storage')
    failed = store.create_proposal('Klant A', 'inbound')
    store.set_status(failed, ProposalStatus.AI_GENERATING, AiStatus.FAILED, error='AI failed')

    # A second replica read the same failed attempt, but another upload already reuses it
    other = store.create_proposal('Klant A', 'inbound', reuse_guard=lambda key: False)

    assert other.version == 2
    versions = sorted(p.version for p in store.list_proposals(all_versions=True))
    assert versions == [1, 2]


def test_tc_288_11_a_later_failure_of_the_same_version_can_be_reused_again(tmp_path):
    incoming = tmp_path / 'incoming'

    assert claim_failed_version('klant-a/v1/inbound@2026-12-11T10:00:00+00:00', incoming)
    assert not claim_failed_version('klant-a/v1/inbound@2026-12-11T10:00:00+00:00', incoming)
    assert claim_failed_version('klant-a/v1/inbound@2026-12-11T11:00:00+00:00', incoming)


def test_tc_288_12_uploads_left_after_an_unexpected_error_get_a_retry(tmp_path, monkeypatch):
    monkeypatch.setenv('AI_RETRY_MAX_ATTEMPTS', '3')
    incoming = tmp_path / 'incoming'
    store = ProposalStore(tmp_path / 'storage')
    _upload(incoming, 'upload-1', 'Klant 1')
    _upload(incoming, 'upload-2', 'Klant 2')
    ai = FakeAi(tmp_path)
    watcher = IncomingWatcher(incoming, store, run=ai)

    def broken_process(upload):
        raise RuntimeError('unexpected bug')

    monkeypatch.setattr(watcher, 'process', broken_process)
    try:
        watcher.run_once()
    except RuntimeError:
        pass

    # Nothing stays claimed by a worker that is not working on it: the upload it started gets a
    # retry, the other one was never claimed and is still free
    assert watcher.heartbeats.owned() == []
    assert _running(incoming) == []
    assert sorted(p.name for p in incoming.iterdir()) == ['upload-1.retry', 'upload-2']
    monkeypatch.undo()
    assert IncomingWatcher(incoming, store, run=ai).run_once() == 2
    assert ai.calls == Counter({'upload-1': 1, 'upload-2': 1})


def test_tc_288_13_a_waiting_upload_of_the_previous_version_keeps_its_retry_schedule(tmp_path, monkeypatch):
    incoming = tmp_path / 'incoming'
    store = ProposalStore(tmp_path / 'storage')
    ref = store.create_proposal('Ostavel', 'inbound')
    legacy = incoming / 'upload-1.processing'  # how the previous version kept a waiting retry
    legacy.mkdir(parents=True)
    (legacy / 'order.xml').write_text('<Order/>', encoding='utf-8')
    (legacy / 'upload.json').write_text(json.dumps({'customer': 'Ostavel'}), encoding='utf-8')
    (legacy / 'proposal_ref.json').write_text(json.dumps(
        {'customer': ref.customer, 'version': ref.version, 'folder': ref.folder, 'proposal_type': 'inbound'}))
    due_later = time.time() + 3600
    (legacy / 'retry_state.json').write_text(json.dumps({'attempts': 1, 'next_retry_at': due_later}))
    ai = FakeAi(tmp_path)
    clock = FakeClock()
    watcher = IncomingWatcher(incoming, store, run=ai, clock=clock)

    watcher.run_once()
    clock.now += 1000
    assert watcher.run_once() == 0

    state = json.loads((incoming / 'upload-1.retry' / 'retry_state.json').read_text())
    assert state == {'attempts': 1, 'next_retry_at': due_later}  # not counted, not started early
    assert ai.calls == Counter()


def test_tc_288_14_leftovers_of_a_finished_upload_are_cleaned_up(tmp_path):
    incoming = tmp_path / 'incoming'
    store = ProposalStore(tmp_path / 'storage')
    leftover = incoming / 'upload-1.1a2b3c4d.processing'  # files that could not be deleted after success
    leftover.mkdir(parents=True)
    (leftover / 'worker_heartbeat.json').write_text('{"owner": "gone", "beat": 9}')
    clock = FakeClock()
    watcher = IncomingWatcher(incoming, store, run=FakeAi(tmp_path), clock=clock)

    watcher.run_once()
    clock.now += 1000
    watcher.run_once()

    assert list(incoming.iterdir()) == []


def test_tc_288_15_no_heartbeat_is_written_after_release(tmp_path):
    incoming = tmp_path / 'incoming'
    store = ProposalStore(tmp_path / 'storage')
    _upload(incoming, 'upload-1', 'Ostavel')
    watcher = IncomingWatcher(incoming, store, run=FakeAi(tmp_path))
    [claimed] = watcher.register_new_uploads()
    (claimed.folder / HEARTBEAT_FILE).unlink()

    watcher.heartbeats.release(claimed.folder)
    watcher.heartbeats._beat(claimed.folder)

    assert not (claimed.folder / HEARTBEAT_FILE).exists()


def test_tc_288_16_a_worker_that_lost_its_upload_stops_before_the_next_ai_batch(tmp_path, monkeypatch):
    """Only Gemini is faked: the real pipeline asks before every batch whether the upload is still ours."""
    from types import SimpleNamespace

    from scripts import pipeline
    from scripts.models import MappingSettings

    fixtures = Path(__file__).resolve().parents[1] / 'fixtures'
    incoming = tmp_path / 'incoming'
    store = ProposalStore(tmp_path / 'storage')
    folder = incoming / 'upload-1'
    folder.mkdir(parents=True)
    (folder / 'order.xml').write_bytes((fixtures / 'source' / 'order_ostavel.xml').read_bytes())
    (folder / 'upload.json').write_text('{"customer":"Ostavel"}', encoding='utf-8')
    monkeypatch.setattr(pipeline, 'HISTORICAL_DIR', fixtures / 'historical')
    monkeypatch.setattr(pipeline, 'ROOT', tmp_path)
    monkeypatch.setattr(pipeline, 'RUNS_DIR', tmp_path / 'output' / 'runs')
    monkeypatch.setattr(pipeline, 'create_provider', lambda name, config: SimpleNamespace(close=lambda: None))
    monkeypatch.setenv('GEMINI_API_KEY', 'test-key')
    sent: list[str] = []
    taken_over = incoming / 'upload-1.0000aaaa.processing'

    def fake_gemini(source_fields, target_fields, **kwargs):
        target = target_fields[0]['path']
        sent.append(target)
        callback = kwargs['on_event']
        callback({'type': 'attempt'})
        callback({'type': 'usage', 'input_tokens': 100, 'output_tokens': 10, 'total_tokens': 110})
        if len(sent) == 1:
            # While batch 1 runs, the worker hangs and another worker takes the upload over
            [own] = list(incoming.glob('upload-1.*.processing'))
            own.rename(taken_over)
        source = next(field['path'] for field in source_fields if field['path'].endswith('/OrderNumber'))
        return [{
            'source_path': source, 'target_path': target, 'rule_type': 'DIRECT',
            'confidence': 80, 'requires_review': True, 'review_priority': 'MEDIUM',
            'reason': 'Fixture-based test proposal', 'evidence': '', 'fixed_value': '',
            'transformation': '', 'condition': '', 'lookup': '', 'loop': '',
            'review_question': 'Verify.', 'risk_category': 'MEDIUM',
        }]

    monkeypatch.setattr(pipeline, 'run_ai', fake_gemini)
    settings = MappingSettings(history_pairs=1, source_samples=1, limit_targets=3, batch_size=1)
    hanging = IncomingWatcher(incoming, store, settings=settings, run=pipeline.run_mapping)

    hanging.run_once()

    assert len(sent) == 1  # batch 2 and 3 are not sent by the worker that lost the upload
    [proposal] = store.list_proposals()
    assert proposal.ai_status is AiStatus.RUNNING  # not marked as failed: it belongs to the new owner
    assert not list((tmp_path / 'storage').rglob('*.xlsx'))
    assert taken_over.is_dir() and not (incoming / 'failed').exists()

    # The new owner continues from the checkpoint of batch 1: every batch goes to the AI exactly once
    new_owner = IncomingWatcher(incoming, store, settings=settings, run=pipeline.run_mapping)
    taken_over.rename(incoming / 'upload-1.retry')
    assert new_owner.run_once() == 1
    assert len(sent) == 3 and len(set(sent)) == 3
    [proposal] = store.list_proposals()
    assert proposal.status is ProposalStatus.READY_FOR_REVIEW


def test_tc_288_17_a_claim_that_another_worker_renamed_at_the_same_moment_is_given_up(tmp_path, monkeypatch, caplog):
    """Windows: two renames of the same folder can both succeed, the second one moves the folder again."""
    import os

    from services import incoming_watcher

    incoming = tmp_path / 'incoming'
    store = ProposalStore(tmp_path / 'storage')
    _upload(incoming, 'upload-1', 'Ostavel')
    other_worker_has_it = incoming / 'upload-1.0000bbbb.processing'
    real_rename = os.rename

    def rename_like_windows(source, target):
        real_rename(source, target)
        if Path(target).name.startswith('upload-1.') and not other_worker_has_it.exists():
            real_rename(target, other_worker_has_it)  # the other worker's rename by handle lands after ours

    monkeypatch.setattr(incoming_watcher.os, 'rename', rename_like_windows)
    watcher = IncomingWatcher(incoming, store, run=FakeAi(tmp_path))

    assert watcher.register_new_uploads() == []

    assert watcher.heartbeats.owned() == []
    assert other_worker_has_it.is_dir() and (other_worker_has_it / 'upload.json').is_file()
    assert not (incoming / 'failed').exists()
    assert store.list_proposals() == []
    assert 'rejected' not in caplog.text  # given up as "claimed by another worker", not as a broken upload


def test_tc_288_18_a_handled_upload_is_removed_also_when_windows_holds_a_file_for_a_moment(tmp_path, monkeypatch):
    from services import incoming_watcher

    incoming = tmp_path / 'incoming'
    store = ProposalStore(tmp_path / 'storage')
    _upload(incoming, 'upload-1', 'Ostavel')
    real_rmtree = incoming_watcher.shutil.rmtree
    attempts = []

    def rmtree_while_another_worker_reads(path, ignore_errors=False):
        attempts.append(path)
        if len(attempts) <= 2:
            return  # Windows: a file is still open in another worker, nothing is deleted yet
        real_rmtree(path, ignore_errors=ignore_errors)

    monkeypatch.setattr(incoming_watcher.shutil, 'rmtree', rmtree_while_another_worker_reads)
    monkeypatch.setattr(incoming_watcher, '_LOCK_WAIT_SECONDS', 0)
    ai = FakeAi(tmp_path)

    assert IncomingWatcher(incoming, store, run=ai).run_once() == 1

    assert ai.calls == Counter({'upload-1': 1})
    assert list(incoming.iterdir()) == []
    # Even while the files could not be deleted yet, they never looked like an upload to handle
    assert all(Path(path).name.startswith('.done-') for path in attempts)


def test_tc_288_19_a_worker_whose_ai_hangs_keeps_no_other_upload_waiting(tmp_path):
    incoming = tmp_path / 'incoming'
    store = ProposalStore(tmp_path / 'storage')
    for n in range(1, 4):
        _upload(incoming, f'upload-{n}', f'Klant {n}')
    hanging_ai = FakeAi(tmp_path)
    release = threading.Event()
    hanging_ai.during_run = lambda source_dir: release.wait(10)  # e.g. a Gemini call that does not return
    hanging = IncomingWatcher(incoming, store, run=hanging_ai)
    thread = threading.Thread(target=hanging.run_once)
    thread.start()
    while not hanging_ai.calls:
        time.sleep(0.01)

    # The hanging worker holds only the upload it is working on, so another replica takes the rest
    assert len(hanging.heartbeats.owned()) == 1
    other_ai = FakeAi(tmp_path)
    assert IncomingWatcher(incoming, store, run=other_ai).run_once() == 2

    release.set()
    thread.join(timeout=10)
    assert hanging_ai.calls + other_ai.calls == Counter({'upload-1': 1, 'upload-2': 1, 'upload-3': 1})
    assert {p.status for p in store.list_proposals()} == {ProposalStatus.READY_FOR_REVIEW}
    assert list(incoming.iterdir()) == []


def test_tc_288_20_renames_are_tried_again_while_windows_holds_a_file(tmp_path, monkeypatch):
    """Windows refuses a rename for a moment while another worker reads a file in the folder."""
    import os

    from services import incoming_watcher

    incoming = tmp_path / 'incoming'
    store = ProposalStore(tmp_path / 'storage')
    for n in range(1, 3):
        _upload(incoming, f'upload-{n}', f'Klant {n}')
    real_rename = os.rename
    refusals = Counter()

    def rename_while_a_file_is_open(source, target):
        key = Path(source).name
        if refusals[key] < 2:  # every rename is refused twice first
            refusals[key] += 1
            raise PermissionError(13, 'The process cannot access the file', str(source))
        real_rename(source, target)

    monkeypatch.setattr(incoming_watcher.os, 'rename', rename_while_a_file_is_open)
    monkeypatch.setattr(incoming_watcher, '_LOCK_WAIT_SECONDS', 0)
    ai = FakeAi(tmp_path)

    assert IncomingWatcher(incoming, store, run=ai).run_once() == 2

    assert ai.calls == Counter({'upload-1': 1, 'upload-2': 1})
    assert {p.status for p in store.list_proposals()} == {ProposalStatus.READY_FOR_REVIEW}
    assert list(incoming.iterdir()) == []


def test_upload_base_name_keeps_hex_suffix_on_retry_folders():
    assert upload_base_name('order.a1b2c3d4.retry') == 'order.a1b2c3d4'
    assert upload_base_name('order.a1b2c3d4.deadbeef.processing') == 'order.a1b2c3d4'
    assert upload_base_name('upload-1.retry') == 'upload-1'


def test_sftp_failure_during_announce_is_not_retried_immediately_in_same_pass(tmp_path):
    incoming = tmp_path / 'incoming'
    store = ProposalStore(tmp_path / 'storage')
    _upload(incoming, 'upload-1', 'Ostavel')
    attempts = 0

    def failing_create(*args, **kwargs):
        nonlocal attempts
        attempts += 1
        raise OSError('SFTP unreachable')

    store.create_proposal = failing_create
    watcher = IncomingWatcher(incoming, store, run=FakeAi(tmp_path))

    assert watcher.run_once() == 0
    assert attempts == 1
    assert (incoming / 'upload-1').is_dir()


def test_heartbeat_thread_stops_promptly_after_last_release(tmp_path):
    incoming = tmp_path / 'incoming'
    store = ProposalStore(tmp_path / 'storage')
    _upload(incoming, 'upload-1', 'Ostavel')
    watcher = IncomingWatcher(incoming, store, run=FakeAi(tmp_path))
    watcher.heartbeats.interval = 60.0

    [claimed] = watcher.register_new_uploads()
    thread = watcher.heartbeats._thread
    assert thread is not None and thread.is_alive()

    watcher.heartbeats.release(claimed.folder)
    thread.join(timeout=2.0)
    assert not thread.is_alive()
    assert watcher.heartbeats._thread is None
