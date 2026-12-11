"""Watch several workers share one upload folder (story IT2627T06-288), without Gemini or SFTP.

Run from the Mapping_Proposal folder:

    python tests/manual/demo_multiple_workers.py
    python tests/manual/demo_multiple_workers.py --uploads 8 --workers 3 --keep

What you see:
  * three workers (like three Kubernetes replicas) take uploads from the same folder;
  * every upload goes to the AI exactly once (the AI is faked: it waits 2 seconds);
  * worker C "crashes" (hangs without heartbeat) while its AI runs; after a few seconds
    another worker takes that upload over and finishes it;
  * at the end: per upload who handled it, how many AI calls and the status on Home.

Nothing is sent to Gemini and nothing is written to the SFTP server: the proposals go to a
temporary folder (printed at the start; kept with --keep, so you can open it in Explorer).
"""
from __future__ import annotations

import argparse
import json
import shutil
import sys
import tempfile
import threading
import time
from collections import Counter, defaultdict
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from scripts.models import MappingResult  # noqa: E402
from scripts.upload_names import upload_base_name  # noqa: E402
from services import incoming_watcher  # noqa: E402
from services.incoming_watcher import IncomingWatcher  # noqa: E402
from services.proposals import ProposalStore  # noqa: E402

STALE_SECONDS = 5           # in the app at least 60; shorter here so you do not wait long
HEARTBEAT_SECONDS = 1
AI_SECONDS = 2

started = time.monotonic()
print_lock = threading.Lock()


def say(message: str) -> None:
    with print_lock:
        print(f'{time.monotonic() - started:5.1f}s  {message}', flush=True)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('--uploads', type=int, default=6)
    parser.add_argument('--workers', type=int, default=3)
    parser.add_argument('--keep', action='store_true', help='keep the temporary folder to look at it')
    args = parser.parse_args()

    # Shorter timings for the demo only
    incoming_watcher.upload_stale_seconds = lambda: STALE_SECONDS
    incoming_watcher.upload_heartbeat_seconds = lambda: HEARTBEAT_SECONDS

    root = Path(tempfile.mkdtemp(prefix='demo-workers-'))
    incoming = root / 'incoming'
    store = ProposalStore(root / 'storage')
    for n in range(1, args.uploads + 1):
        folder = incoming / f'upload-{n}'
        folder.mkdir(parents=True)
        (folder / 'order.xml').write_text(f'<Order><ID>{n}</ID></Order>', encoding='utf-8')
        (folder / 'upload.json').write_text(json.dumps({'customer': f'Klant {n}'}), encoding='utf-8')
    say(f'{args.uploads} uploads in {incoming}')

    names = [chr(ord('A') + i) for i in range(args.workers)]
    calls: Counter[str] = Counter()
    handled_by: dict[str, list[str]] = defaultdict(list)
    lock = threading.Lock()
    crashed = threading.Event()
    stop = threading.Event()
    watchers: dict[str, IncomingWatcher] = {}

    def fake_ai_for(name: str):
        def run(settings):
            upload = upload_base_name(settings.source_dir.name)
            with lock:
                calls[upload] += 1
                handled_by[upload].append(name)
            say(f'worker {name}: AI starts  {upload}   (folder {settings.source_dir.name})')
            if name == names[-1] and not crashed.is_set():
                crashed.set()
                say(f'worker {name}: *** CRASH *** (hangs, no heartbeat any more)')
                for owned in watchers[name].heartbeats.owned():           # a crashed pod: all its
                    watchers[name].heartbeats.release(owned)               # heartbeats stop
                threading.Event().wait()                                  # and it never comes back
            time.sleep(AI_SECONDS)
            workbook = root / f'{upload}.xlsx'
            workbook.write_bytes(b'demo')
            say(f'worker {name}: AI done    {upload}')
            return MappingResult(run_id=upload, run_dir=root, workbook_path=workbook, mapping_rows=1,
                                 placeholders=0, rejected_proposals=0, structural_issues=0)
        return run

    def replica(name: str) -> None:
        watcher = watchers[name]
        while not stop.is_set():
            watcher.run_once()
            stop.wait(0.5)

    for name in names:
        watchers[name] = IncomingWatcher(incoming, store, run=fake_ai_for(name))
    threads = [threading.Thread(target=replica, args=(name,), daemon=True) for name in names]
    for thread in threads:
        thread.start()

    # Wait until every upload is handled (the crashed one needs STALE_SECONDS to be taken over)
    deadline = time.monotonic() + 60
    while time.monotonic() < deadline:
        left = [p.name for p in incoming.iterdir() if not p.name.startswith('.')]
        ready = [p for p in store.list_proposals() if p.ai_status is None]
        if not left and len(ready) == args.uploads:
            break
        time.sleep(0.5)
    stop.set()

    print()
    print('Result')
    print('------')
    print(f'{"upload":<10} {"AI calls":>8}  {"handled by":<14} status on Home')
    rows = {p.customer: p for p in store.list_proposals()}
    for n in range(1, args.uploads + 1):
        upload = f'upload-{n}'
        row = rows.get(f'Klant {n}')
        who = ' -> '.join(handled_by[upload]) or '-'
        status = f'{row.status.value} (v{row.version})' if row else 'missing'
        print(f'{upload:<10} {calls[upload]:>8}  {who:<14} {status}')
    leftovers = [p.name for p in incoming.iterdir()]
    print()
    print(f'Folders left in incoming/: {leftovers or "none"}')
    print(f'Proposals on "Home": {len(rows)} for {args.uploads} uploads')
    print('Note: the crashed worker started one AI call that never finished; the upload was then')
    print('      taken over and run once more by another worker. That is the only second call.')
    if args.keep:
        print(f'\nKept: {root}')
    else:
        shutil.rmtree(root, ignore_errors=True)


if __name__ == '__main__':
    main()
