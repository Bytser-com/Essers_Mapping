"""Start the AI automatically for every upload that arrives in the source folder.

Agreement with the upload story (whoever stores the uploaded files):

    data/source/<upload-id>/            one new folder per upload (any unique name);
                                        INCOMING_DIR overrides data/source/
        order_1.xml, order_2.xml, ...   one or more XML files of that upload
        upload.json                     written LAST: {"customer": "Ostavel"}

``upload.json`` marks the upload as complete, so an upload of several files is never
started halfway. All XML files of one upload together give one proposal for that customer.

What the watcher does with a complete upload:
    1. claims it (renames <upload-id> to <upload-id>.<token>.processing, atomic, so it is
       picked up only once),
    2. creates the proposal on SFTP straight away: a new row "AI maakt voorstel",
    3. runs the AI; the Excel goes to SFTP and the row becomes "Klaar om na te kijken",
    4. deletes the uploaded files when the proposal is ready (the Excel is on SFTP);
       a failed upload is moved to failed/ with an error.txt, so it can be checked.
Uploads are registered all at once but handled by the AI one after another (a queue,
oldest first); uploads that arrive while the AI is busy join the end of the queue.

Several replicas (story IT2627T06-288): every replica runs a watcher on the same shared folder.
The name of an upload folder says who may touch it, and every change of owner is one atomic
rename, so exactly one worker wins:
    <upload-id>                        complete upload, free to claim
    <upload-id>.<token>.processing     owned by the worker that claimed it (a new token per claim)
    <upload-id>.retry                  waiting for a retry, free to claim when it is due
The owner writes a heartbeat (worker_heartbeat.json) into its folders every
UPLOAD_HEARTBEAT_SECONDS. A worker that sees the heartbeat of a .processing folder unchanged for
UPLOAD_STALE_SECONDS (measured with its own clock, so the clocks of the pods do not matter)
assumes the owner crashed, takes the folder over and resumes it from its checkpoints. That
counts as an attempt, so an upload that keeps crashing a worker ends in failed/.

Runs inside the API (started in api.py), or separately:
    python -m services.incoming_watcher          keep watching
    python -m services.incoming_watcher --once   handle what is there now, then stop
"""
from __future__ import annotations

import argparse
import json
import logging
import math
import os
import secrets
import shutil
import sys
import threading
import time
from collections.abc import Callable
from dataclasses import dataclass, replace
from pathlib import Path

from scripts.file_type import find_xml_files
from scripts.config import (
    ai_batch_size,
    ai_history_pairs,
    ai_limit_targets,
    ai_retry_delay_seconds,
    ai_retry_max_attempts,
    ai_retry_max_delay_seconds,
    ai_source_samples,
    incoming_dir,
    incoming_poll_seconds,
    upload_heartbeat_seconds,
    upload_stale_seconds,
)
from scripts.errors import UploadTakenOver
from scripts.models import MappingSettings
from scripts.upload_names import PROCESSING_SUFFIX, RETRY_SUFFIX, upload_base_name

from .proposal_runner import RunMapping, generate_proposal, is_retryable_ai_error, start_proposal
from .proposals import AiStatus, ProposalRef, ProposalStatus, ProposalStore
from .reuse_claims import claim_failed_version
from .storage import proposal_storage

logger = logging.getLogger(__name__)

UPLOAD_MARKER = 'upload.json'
PROPOSAL_REF = 'proposal_ref.json'
HEARTBEAT_FILE = 'worker_heartbeat.json'
PROCESSED_DIR = 'processed'
FAILED_DIR = 'failed'
RETRY_STATE = 'retry_state.json'


def configure_ai_logging() -> None:
    """Enable AI batch INFO messages in Uvicorn without noisy dependency logs."""
    for name in ('scripts', 'services'):
        component = logging.getLogger(name)
        component.setLevel(logging.INFO)
        if not component.hasHandlers():
            handler = logging.StreamHandler(sys.stdout)
            handler.setFormatter(logging.Formatter('%(levelname)s: %(message)s'))
            component.addHandler(handler)


@dataclass
class ClaimedUpload:
    folder: Path        # <INCOMING_DIR>/<upload-id>.<token>.processing
    ref: ProposalRef    # the proposal (row) created for it


def _claimed_name(base: str) -> str:
    # A new token per claim: a worker that decided to take over an old claim can never hit a newer one
    return f'{base}.{secrets.token_hex(4)}{PROCESSING_SUFFIX}'


class _Heartbeats:
    """Keeps the uploads this worker owns marked as alive, from one background thread."""

    def __init__(self, owner: str, interval: float):
        self.owner = owner
        self.interval = interval
        self._folders: dict[Path, int] = {}
        self._lost: set[Path] = set()
        self._lock = threading.Lock()
        self._wakeup = threading.Event()
        self._thread: threading.Thread | None = None

    def own(self, folder: Path) -> None:
        with self._lock:
            self._folders[folder] = 0
            self._lost.discard(folder)
            self._wakeup.clear()
        self._beat(folder)
        self._ensure_thread()

    def release(self, folder: Path) -> None:
        with self._lock:
            self._folders.pop(folder, None)
            self._lost.discard(folder)
            if not self._folders:
                self._wakeup.set()

    def owns(self, folder: Path) -> bool:
        with self._lock:
            return folder in self._folders

    def lost(self, folder: Path) -> bool:
        """True when another worker took the folder over (it disappeared while we owned it)."""
        with self._lock:
            return folder in self._lost

    def _ensure_thread(self) -> None:
        with self._lock:
            if self._thread is None and self._folders:
                self._wakeup.clear()
                self._thread = threading.Thread(target=self._run, name='upload-heartbeat', daemon=True)
                self._thread.start()

    def _run(self) -> None:
        while True:
            self._wakeup.wait(self.interval)
            with self._lock:
                folders = list(self._folders)
                if not folders:
                    self._thread = None  # under the lock: the next own() starts a new thread
                    return
                self._wakeup.clear()
            for folder in folders:
                try:
                    self._beat(folder)
                except Exception:  # a stopped heartbeat would let another worker take the upload
                    logger.exception('Heartbeat for upload %s failed; trying again.', folder.name)

    def _beat(self, folder: Path) -> None:
        # Under the lock: after release() no heartbeat is written any more, so a folder that is
        # being renamed or deleted never gets a heartbeat file again
        with self._lock:
            if folder not in self._folders:
                return
            self._folders[folder] += 1
            try:
                temp = folder / f'.{HEARTBEAT_FILE}.tmp'
                temp.write_text(json.dumps({'owner': self.owner, 'beat': self._folders[folder]}),
                                encoding='utf-8')
                os.replace(temp, folder / HEARTBEAT_FILE)
            except FileNotFoundError:
                logger.warning('Upload %s was taken over by another worker.', folder.name)
                self._folders.pop(folder, None)
                self._lost.add(folder)
                if not self._folders:
                    self._wakeup.set()
            except OSError as error:
                logger.warning('Cannot write heartbeat for upload %s: %s', folder.name, error)

    def owned(self) -> list[Path]:
        with self._lock:
            return list(self._folders)


class IncomingWatcher:
    def __init__(self, incoming: Path, store: ProposalStore,
                 settings: MappingSettings | None = None, run: RunMapping | None = None,
                 clock: Callable[[], float] = time.monotonic):
        self.incoming = Path(incoming)
        self.store = store
        self.settings = settings or MappingSettings()
        self.run = run
        self.clock = clock
        owner = f'{os.getenv("HOSTNAME") or os.getpid()}-{secrets.token_hex(3)}'
        self.heartbeats = _Heartbeats(owner, upload_heartbeat_seconds())
        # Heartbeat of every .processing folder of another worker, and since when it has not changed
        self._observed: dict[str, tuple[str, float]] = {}

    # -- One pass ------------------------------------------------------------------

    def run_once(self) -> int:
        """Handle uploads one by one until none is left: first uploads of a stopped worker, then
        retries that are due, then new uploads (oldest first). Returns the number handled.

        A worker claims only the upload it starts right now, not the whole queue: with several
        replicas they share a burst of uploads, and a worker whose AI call hangs keeps no other
        upload waiting (story IT2627T06-288). The row on Home already exists: POST /upload
        creates the proposal before the files are stored."""
        started = time.time()
        try:
            handled = 0
            while True:
                upload = self._next_upload(started)
                if upload is None:
                    return handled
                self.process(upload)
                handled += 1
        finally:
            # After an unexpected error, uploads that were claimed but not handled would stay ours
            # (with a heartbeat) without anyone working on them: give them back for a retry
            self._release_unhandled()

    def _next_upload(self, started: float) -> ClaimedUpload | None:
        # New uploads get their row on Home right away, also while this worker is busy
        skipped = self.announce_new_uploads()
        claimed = (self.take_over_stale(limit=1)
                   # a retry planned during this pass waits for the next pass, as before
                   or self.ready_retries(limit=1, due_before=started)
                   or self.register_new_uploads(limit=1, skip=skipped))
        return claimed[0] if claimed else None

    def announce_new_uploads(self) -> set[Path]:
        """Register a proposal for every complete upload that has none yet, without keeping it.

        Uploads through POST /upload already have their proposal. Uploads that were put in the
        folder directly are claimed for a moment, registered and released again, so their row
        appears at once while only the upload that is started now stays claimed.

        Returns folders that failed registration (e.g. SFTP unavailable) so this pass does not
        retry them immediately.
        """
        failed: set[Path] = set()
        for folder in self._ready_upload_folders():
            if (folder / PROPOSAL_REF).is_file():
                continue
            item = self._claim_upload(folder)
            if item is not None:
                self._release_to(item.folder, upload_base_name(item.folder.name))
            elif folder.is_dir():
                failed.add(folder)
        return failed

    def _release_unhandled(self) -> None:
        for folder in self.heartbeats.owned():
            logger.warning('Upload %s was not handled; it gets a retry.', folder.name)
            self._release_to(folder, upload_base_name(folder.name) + RETRY_SUFFIX)

    def register_new_uploads(self, limit: int | None = None, skip: set[Path] | None = None) -> list[ClaimedUpload]:
        """Claim complete uploads, oldest first (at most ``limit``), and register proposals."""
        claimed = []
        for folder in self._ready_upload_folders():
            if skip and folder in skip:
                continue
            if limit is not None and len(claimed) >= limit:
                break
            item = self._claim_upload(folder)
            if item is not None:
                claimed.append(item)
        return claimed

    def _ready_upload_folders(self) -> list[Path]:
        """Find complete uploads while ignoring inaccessible and internal folders."""
        if not self.incoming.is_dir():
            return []
        ready: list[tuple[float, Path]] = []
        for folder in self.incoming.iterdir():
            if _is_internal(folder.name):
                continue
            try:
                marker = folder / UPLOAD_MARKER
                if folder.is_dir() and marker.is_file():
                    ready.append((marker.stat().st_mtime, folder))
            except OSError:
                continue
        ready.sort(key=lambda item: item[0])
        return [folder for _, folder in ready]

    def _load_existing_ref(self, folder: Path) -> ProposalRef | None:
        """Check whether an upload already has valid proposal metadata."""
        ref_file = folder / PROPOSAL_REF
        if not ref_file.is_file():
            return None
        try:
            data = json.loads(ref_file.read_text(encoding='utf-8'))
            candidate = ProposalRef(
                customer=data['customer'], version=int(data['version']),
                folder=str(data['folder']),
                proposal_type=str(data.get('proposal_type') or ''),
            )
        except (ValueError, KeyError, TypeError, OSError) as error:
            logger.warning('Upload %s has invalid proposal_ref: %s', folder.name, error)
            return None
        # A storage connection error propagates to _claim_upload for rescheduling.
        return candidate if self.store.exists(candidate) else None

    def _claim(self, folder: Path) -> Path | None:
        """Atomically take ``folder`` (free upload, or retry that is due); None when another worker was faster."""
        claimed_folder = folder.with_name(_claimed_name(upload_base_name(folder.name)))
        try:
            _rename(folder, claimed_folder)
        except OSError:
            return None
        self.heartbeats.own(claimed_folder)
        if not self.heartbeats.owns(claimed_folder):
            # On Windows two renames of the same folder can both succeed (rename by handle): the
            # first heartbeat then finds our folder gone, so the other worker has it
            logger.info('Upload %s was claimed by another worker at the same moment.', folder.name)
            return None
        return claimed_folder

    def _release_to(self, folder: Path, name: str) -> Path | None:
        """Stop owning ``folder`` and rename it, so any worker can claim it again."""
        self.heartbeats.release(folder)
        target = folder.with_name(name)
        try:
            _rename(folder, target)
        except OSError as error:
            # Left as .processing without heartbeat: another worker takes it over later
            logger.warning('Cannot release upload %s: %s', folder.name, error)
            return None
        return target

    def _claim_upload(self, folder: Path) -> ClaimedUpload | None:
        claimed_folder = self._claim(folder)
        if claimed_folder is None:
            return None

        try:
            customer = _read_customer(claimed_folder)
            prop_type = _read_proposal_type(claimed_folder)
            if not find_xml_files(claimed_folder):
                # JSON and EDI are accepted by the upload but only read once user story 278 is done
                raise ValueError('the upload contains no XML files (JSON and EDI are not processed yet)')
        except (OSError, ValueError) as error:
            logger.warning('Upload %s rejected: %s', folder.name, error)
            self._mark_rejected(claimed_folder, error)
            self._finish(claimed_folder, FAILED_DIR, error=str(error))
            return None

        try:
            ref = self._load_existing_ref(claimed_folder)
            if ref is None:
                ref = start_proposal(customer, self.store, proposal_type=prop_type,
                                     reuse_guard=lambda key: claim_failed_version(key, self.incoming))
                (claimed_folder / PROPOSAL_REF).write_text(json.dumps({
                    'customer': ref.customer, 'version': ref.version,
                    'folder': ref.folder, 'proposal_type': ref.proposal_type,
                }), encoding='utf-8')
        except Exception as error:
            logger.warning('Upload %s waits: SFTP registration failed: %s', folder.name, error)
            self._release_to(claimed_folder, folder.name)
            return None
        return ClaimedUpload(claimed_folder, ref)

    def _mark_rejected(self, folder: Path, error: Exception) -> None:
        """Show the proposal of a rejected upload as failed, so its customer and type are not blocked."""
        try:
            ref = self._load_existing_ref(folder)
            if ref is not None:
                self.store.set_status(ref, ProposalStatus.AI_GENERATING, AiStatus.FAILED,
                                      error=f'Upload rejected: {error}'[:300])
        except Exception as status_error:
            logger.warning('Cannot mark the proposal of upload %s as failed: %s', folder.name, status_error)

    def process(self, upload: ClaimedUpload) -> bool:
        """Run an upload, rescheduling transient errors without blocking the worker."""
        if not self.heartbeats.owns(upload.folder):
            logger.warning('Upload %s is no longer ours; skipped.', upload.folder.name)
            return False
        folder = upload.folder
        # Asked before every AI batch and before saving: stop as soon as another worker took over
        settings = replace(self.settings, still_owner=lambda: self.heartbeats.owns(folder) and folder.is_dir())
        try:
            generate_proposal(upload.ref, settings, upload.folder, self.store,
                              self.run, retry_temporary=True)
        except Exception as error:
            self._handle_upload_error(upload, error)
            return False
        if self.heartbeats.lost(upload.folder):
            # Only when this worker stood still longer than UPLOAD_STALE_SECONDS: the new owner finishes it
            logger.warning('Upload %s was taken over while the AI ran; the new owner finishes it.',
                           upload.folder.name)
            self.heartbeats.release(upload.folder)
            return False
        self.heartbeats.release(upload.folder)
        _remove_folder(upload.folder)
        return True

    def _handle_upload_error(self, upload: ClaimedUpload, error: Exception) -> None:
        if isinstance(error, UploadTakenOver) or self.heartbeats.lost(upload.folder):
            # Not ours any more: the new owner retries or fails it, this worker changes nothing
            self.heartbeats.release(upload.folder)
            logger.warning('Upload %s stopped: another worker took it over (%s).', upload.folder.name, error)
            return
        if is_retryable_ai_error(error) and self._schedule_retry(upload, error):
            return

        logger.warning(
            'Upload %s: %s: %s',
            upload.folder.name,
            type(error).__name__,
            error,
        )
        self._finish(
            upload.folder,
            FAILED_DIR,
            error=f'{type(error).__name__}: {error}',
        )

    def _schedule_retry(self, upload: ClaimedUpload, error: Exception) -> bool:
        state = self._read_retry_state(upload.folder)
        attempts = int(state.get('attempts', 0)) + 1
        maximum = ai_retry_max_attempts()
        if attempts >= maximum:
            self.store.set_status(
                upload.ref, ProposalStatus.AI_GENERATING, AiStatus.FAILED,
                error=f'AI provider failed after {maximum} job attempts: {error}'[:300],
            )
            logger.warning('Proposal %s: maximum %d upload attempts exhausted.',
                           upload.ref.id, maximum)
            return False

        delay = min(ai_retry_delay_seconds() * (2 ** (attempts - 1)),
                    ai_retry_max_delay_seconds())
        retry_after = getattr(error, 'retry_after', None)
        if retry_after is not None and math.isfinite(retry_after):
            delay = max(delay, retry_after)
        state = {'attempts': attempts, 'next_retry_at': time.time() + delay,
                 'last_error': f'{type(error).__name__}: {error}'[:300]}
        self._write_retry_state(upload.folder, state)
        # Free the upload: when the retry is due, any worker may claim it
        self._release_to(upload.folder, upload_base_name(upload.folder.name) + RETRY_SUFFIX)
        logger.warning('Proposal %s: temporary AI provider failure (%s); '
                       'scheduled attempt %d/%d in %.0f seconds. '
                       'Same proposal and checkpoints retained.',
                       upload.ref.id, error, attempts + 1, maximum, delay)
        return True

    @staticmethod
    def _read_retry_state(folder: Path) -> dict:
        file = folder / RETRY_STATE
        if not file.is_file():
            return {}
        return json.loads(file.read_text(encoding='utf-8'))

    @staticmethod
    def _write_retry_state(folder: Path, data: dict) -> None:
        file = folder / RETRY_STATE
        temp = file.with_suffix('.json.tmp')
        temp.write_text(json.dumps(data, indent=2), encoding='utf-8')
        os.replace(temp, file)

    def ready_retries(self, limit: int | None = None, due_before: float | None = None) -> list[ClaimedUpload]:
        """Claim the uploads whose retry is due (at most ``limit``); another worker may claim them first.
        With ``due_before`` only retries that were due at that time."""
        if not self.incoming.is_dir():
            return []
        ready = []
        for folder in sorted(self.incoming.glob('*' + RETRY_SUFFIX)):
            if limit is not None and len(ready) >= limit:
                break
            try:
                state = self._read_retry_state(folder)
                due_at = float(state.get('next_retry_at', 0))
                if due_at > time.time() or (due_before is not None and due_at >= due_before):
                    continue
            except FileNotFoundError:
                continue  # another worker claimed it just now
            except (ValueError, TypeError, OSError) as error:
                logger.warning('Cannot read retry state of upload %s: %s', folder.name, error)
                continue
            claimed = self._claim(folder)
            if claimed is not None:
                upload = self._resume(claimed)
                if upload is not None:
                    ready.append(upload)
        return ready

    def _resume(self, folder: Path) -> ClaimedUpload | None:
        """An owned folder that was handled before: continue with its proposal and checkpoints."""
        try:
            data = json.loads((folder / PROPOSAL_REF).read_text(encoding='utf-8'))
            ref = ProposalRef(customer=data['customer'], version=data['version'],
                              folder=str(data['folder']),
                              proposal_type=str(data.get('proposal_type') or ''))
        except FileNotFoundError:
            if not (folder / UPLOAD_MARKER).is_file():
                # Only leftovers of an upload that was already finished (e.g. files that could not be deleted)
                logger.warning('Upload folder %s has no upload any more; removed.', folder.name)
                self.heartbeats.release(folder)
                _remove_folder(folder)
                return None
            # Stopped before its proposal was registered: start again as a new upload
            self._release_to(folder, upload_base_name(folder.name))
            return None
        except (ValueError, TypeError, KeyError, OSError) as error:
            logger.warning('Cannot resume upload %s: %s', folder.name, error)
            self._release_to(folder, upload_base_name(folder.name) + RETRY_SUFFIX)
            return None
        return ClaimedUpload(folder, ref)

    def take_over_stale(self, limit: int | None = None) -> list[ClaimedUpload]:
        """Take over the uploads of a worker that stopped (crash, restart), at most ``limit``, and count
        it as an attempt. Every .processing folder is still observed, also when the limit is reached."""
        if not self.incoming.is_dir():
            return []
        now = self.clock()
        stale_after = upload_stale_seconds()
        present: set[str] = set()
        taken: list[ClaimedUpload] = []
        for folder in sorted(self.incoming.glob('*' + PROCESSING_SUFFIX)):
            if self.heartbeats.owns(folder):
                continue
            present.add(folder.name)
            beat = _read_heartbeat(folder)
            seen = self._observed.get(folder.name)
            if seen is None or seen[0] != beat:
                self._observed[folder.name] = (beat, now)
                continue
            if now - seen[1] < stale_after or _read_heartbeat(folder) != beat:
                continue
            if limit is not None and len(taken) >= limit:
                continue
            legacy = not beat and folder.name == upload_base_name(folder.name) + PROCESSING_SUFFIX
            claimed = self._claim(folder)
            if claimed is None:
                continue
            if legacy:
                # Left by a version without heartbeats (usually waiting for a retry): keep its schedule
                logger.info('Upload %s from before several workers were supported: waits as a retry.',
                            folder.name)
                self._release_to(claimed, upload_base_name(folder.name) + RETRY_SUFFIX)
                continue
            logger.warning('Upload %s: no heartbeat for %.0f s; the worker stopped. Taking it over.',
                           folder.name, now - seen[1])
            upload = self._resume(claimed)
            if upload is not None and self._count_takeover(upload):
                taken.append(upload)
        self._observed = {name: value for name, value in self._observed.items() if name in present}
        return taken

    def _count_takeover(self, upload: ClaimedUpload) -> bool:
        """A worker that stopped counts as an attempt; False when no attempts are left (upload failed)."""
        stopped = RuntimeError('the worker handling this upload stopped (crash or restart)')
        state = self._read_retry_state(upload.folder)
        attempts = int(state.get('attempts', 0)) + 1
        maximum = ai_retry_max_attempts()
        if attempts >= maximum:
            self.store.set_status(
                upload.ref, ProposalStatus.AI_GENERATING, AiStatus.FAILED,
                error=f'AI failed after {maximum} job attempts: {stopped}'[:300],
            )
            self._finish(upload.folder, FAILED_DIR, error=f'{type(stopped).__name__}: {stopped}')
            return False
        state.update({'attempts': attempts, 'next_retry_at': 0,
                      'last_error': f'{type(stopped).__name__}: {stopped}'})
        self._write_retry_state(upload.folder, state)
        return True

    def recover_interrupted(self) -> int:
        """Keep interrupted uploads and their checkpoints available after restart."""
        if not self.incoming.is_dir():
            return 0
        for done in self.incoming.glob(DONE_PREFIX + '*'):
            shutil.rmtree(done, ignore_errors=True)  # handled uploads that could not be deleted before
        waiting = [folder for folder in self.incoming.glob('*' + RETRY_SUFFIX) if (folder / PROPOSAL_REF).is_file()]
        running = list(self.incoming.glob('*' + PROCESSING_SUFFIX))
        pending = len(waiting) + len(running)
        if pending:
            logger.info('Found %d interrupted/in-progress upload(s); resuming when due or when their '
                        'worker stopped.', pending)
        return pending

    # -- Keep watching -------------------------------------------------------------

    def watch(self, stop: threading.Event, interval: float) -> None:
        """Check the folder every ``interval`` seconds until ``stop`` is set."""
        configure_ai_logging()
        self.recover_interrupted()
        logger.info(f'Watching {self.incoming} for uploads (every {interval:g} s).')
        while not stop.is_set():
            try:
                self.run_once()
            except Exception:  # never let one bad upload stop the watcher
                logger.exception('Incoming watcher: unexpected error; continuing.')
            stop.wait(interval)

    # -- Helpers -------------------------------------------------------------------

    def _finish(self, folder: Path, target: str, error: str = '') -> None:
        """Move a handled upload out of the way, so it is never picked up again."""
        self.heartbeats.release(folder)
        if not folder.is_dir():
            logger.warning('Upload %s is gone (another worker has it); nothing to move.', folder.name)
            return
        destination_root = self.incoming / target
        destination_root.mkdir(parents=True, exist_ok=True)
        name = upload_base_name(folder.name)
        destination, counter = destination_root / name, 1
        while destination.exists():
            counter += 1
            destination = destination_root / f'{name}-{counter}'
        if error:
            (folder / 'error.txt').write_text(error + '\n', encoding='utf-8')
        _move_folder(folder, destination)


def _is_internal(name: str) -> bool:
    return (
        name in {PROCESSED_DIR, FAILED_DIR, 'lost+found'}
        or name.startswith('.')
        or name.endswith(PROCESSING_SUFFIX)
        or name.endswith(RETRY_SUFFIX)
    )


# On Windows a file that another worker has open (e.g. while it reads a heartbeat) cannot be
# deleted or moved for a moment; on Linux this never happens. Try a few times before giving up.
_LOCK_RETRIES = 20
_LOCK_WAIT_SECONDS = 0.05


DONE_PREFIX = '.done-'


def _remove_folder(folder: Path) -> None:
    """Delete a handled upload. It is first renamed to .done-<name>.removed, which no worker looks at, so
    files that cannot be deleted right away never look like an upload that still has to be handled."""
    target = folder
    trash = folder.with_name(f'{DONE_PREFIX}{folder.name}.removed')  # no .processing/.retry at the end
    for _ in range(_LOCK_RETRIES):
        try:
            os.rename(folder, trash)
            target = trash
            break
        except FileNotFoundError:
            return
        except OSError:
            time.sleep(_LOCK_WAIT_SECONDS)
    for _ in range(_LOCK_RETRIES):
        shutil.rmtree(target, ignore_errors=True)
        if not target.exists():
            return
        time.sleep(_LOCK_WAIT_SECONDS)
    logger.warning('Could not delete upload folder %s yet; it is removed at the next start.', target.name)


def _rename(source: Path, target: Path) -> None:
    """os.rename, tried again while Windows reports a file in the folder as in use."""
    for _ in range(_LOCK_RETRIES - 1):
        try:
            os.rename(source, target)
            return
        except PermissionError:
            time.sleep(_LOCK_WAIT_SECONDS)
    os.rename(source, target)


def _move_folder(folder: Path, destination: Path) -> None:
    try:
        _rename(folder, destination)
    except PermissionError:
        shutil.move(str(folder), str(destination))


def _read_heartbeat(folder: Path) -> str:
    """The heartbeat as text ('' without one); only compared, never parsed as a time."""
    try:
        return (folder / HEARTBEAT_FILE).read_text(encoding='utf-8')
    except OSError:
        return ''


def _read_customer(folder: Path) -> str:
    data = json.loads((folder / UPLOAD_MARKER).read_text(encoding='utf-8-sig'))
    customer = str(data.get('customer') or '').strip() if isinstance(data, dict) else ''
    if not customer:
        raise ValueError(f'{UPLOAD_MARKER} has no customer name')
    return customer


def _read_proposal_type(folder: Path) -> str:
    data = json.loads((folder / UPLOAD_MARKER).read_text(encoding='utf-8-sig'))
    prop_type = ''
    if isinstance(data, dict):
        prop_type = str(data.get('proposal_type') or data.get('proposalType') or '').strip().lower()
    return prop_type or 'inbound'


def default_watcher(run: RunMapping | None = None) -> IncomingWatcher:
    """Watcher with the configured folder and storage (INCOMING_DIR, SFTP_SHARED_*, AI_LIMIT_TARGETS)."""
    return IncomingWatcher(incoming_dir(), ProposalStore(proposal_storage()),
                           MappingSettings(limit_targets=ai_limit_targets(),
                                           source_samples=ai_source_samples(),
                                           history_pairs=ai_history_pairs(),
                                           batch_size=ai_batch_size()), run)


def start_in_background(watcher_factory: Callable[[], IncomingWatcher] = default_watcher
                        ) -> tuple[threading.Thread, threading.Event]:
    """Start watching in a background thread (used by api.py). Set the event to stop."""
    stop = threading.Event()
    thread = threading.Thread(target=watcher_factory().watch, args=(stop, incoming_poll_seconds()),
                              name='incoming-watcher', daemon=True)
    thread.start()
    return thread, stop


def main(argv: list[str] | None = None) -> None:
    parser = argparse.ArgumentParser(description='Start the AI for every complete upload in INCOMING_DIR.')
    parser.add_argument('--once', action='store_true', help='Handle the uploads that are there now, then stop.')
    args = parser.parse_args(argv)
    configure_ai_logging()
    watcher = default_watcher()
    if args.once:
        watcher.recover_interrupted()
        print(f'{watcher.run_once()} upload(s) handled.')
        return
    try:
        watcher.watch(threading.Event(), incoming_poll_seconds())
    except KeyboardInterrupt:
        print('Stopped.')


if __name__ == '__main__':
    main()
