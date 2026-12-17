"""Run the AI mapping for one customer and keep its proposal status up to date.

While the AI works, the proposals overview shows "AI maakt voorstel" + "Bezig".
Afterwards it shows "Klaar om na te kijken", or "Mislukt" when the run failed.

Only the result goes to the shared storage (the SFTP server, see services/proposals.py);
the uploaded XML files stay local and are not copied to SFTP:

    <customer folder>/v<N>/
        proposal.json            status, updated during the run
        MProposal-<Klant>_V<N>.xlsx   the AI result, once the run succeeded
                                      (e.g. MProposal-Brunos_V2.xlsx, see workbook_name())

Two steps, so several uploads can all get their row ("AI maakt voorstel") straight
away while the AI handles them one by one (see services/incoming_watcher.py):
    start_proposal()     -> new row in the overview
    generate_proposal()  -> AI run, Excel to SFTP, status "Klaar om na te kijken"
"""
from __future__ import annotations

import logging
import re
import time
import unicodedata
from collections.abc import Callable
from dataclasses import replace
from pathlib import Path

from scripts.config import SOURCE_DIR
from scripts.errors import AIProviderError, InputDataError, UploadTakenOver
from scripts.file_type import find_xml_files
from scripts.models import MappingResult, MappingSettings

from .metrics import metrics
from .proposals import AiStatus, ProposalRef, ProposalStatus, ProposalStore
from .storage import proposal_storage

logger = logging.getLogger(__name__)

def workbook_name(customer: str, version: int) -> str:
    """File name of the Excel proposal on SFTP: MProposal-<Klant>_V<N>.xlsx.

    The customer name keeps its capitals; spaces, accents and characters that are not
    allowed in file names are left out: "Brunos", 2 -> "MProposal-Brunos_V2.xlsx",
    "Voorbeeldbedrijf A", 1 -> "MProposal-VoorbeeldbedrijfA_V1.xlsx".
    """
    ascii_name = unicodedata.normalize('NFKD', customer).encode('ascii', 'ignore').decode('ascii')
    name = re.sub(r'[^A-Za-z0-9-]+', '', ascii_name) or 'Klant'
    return f'MProposal-{name}_V{version}.xlsx'

RunMapping = Callable[[MappingSettings], MappingResult]

def is_retryable_ai_error(error: BaseException) -> bool:
    """Only transient provider failures can keep an upload in RUNNING state."""
    if not isinstance(error, AIProviderError):
        return False
    from scripts.ai.retry_policy import should_retry
    return should_retry(error)


# Keep the old helper name as a compatibility alias for existing callers.
is_retryable_gemini_error = is_retryable_ai_error



def _default_run() -> RunMapping:
    from scripts.pipeline import (
        run_mapping,  # imported here: tests do not need Gemini packages
    )
    return run_mapping


def start_proposal(customer: str, store: ProposalStore, proposal_type: str = 'inbound',
                   reuse_guard: Callable[[str], bool] | None = None) -> ProposalRef:
    """Step 1: the new row appears in the overview: "AI maakt voorstel" / "Bezig".

    ``reuse_guard``: see ProposalStore.create_proposal (only one upload reuses a failed version).
    """
    try:
        if reuse_guard is None:
            ref = store.create_proposal(customer, proposal_type=proposal_type)
        else:
            ref = store.create_proposal(customer, proposal_type=proposal_type, reuse_guard=reuse_guard)
    except TypeError:
        ref = store.create_proposal(customer)
    logger.info(f'Proposal {ref.id} created for {ref.customer} ({ref.proposal_type}); AI status: running.')
    return ref


def generate_proposal(
    ref: ProposalRef,
    settings: MappingSettings,
    source_dir: Path,
    store: ProposalStore,
    run: RunMapping | None = None,
    *,
    retry_temporary: bool = False,
) -> MappingResult:
    """Step 2: let the AI analyse the XML in ``source_dir`` and store the Excel on SFTP.

    For automatic uploads, transient AI provider failures keep the status RUNNING so
    the watcher can resume the same checkpoints. Permanent errors still fail.
    """
    run = run or _default_run()
    started = time.monotonic()
    try:
        if not find_xml_files(Path(source_dir)):
            raise InputDataError(f'No customer XML files in {source_dir}.')
        result = run(replace(settings, source_dir=Path(source_dir), proposal_type=ref.proposal_type))
        still_owner = getattr(settings, 'still_owner', None)
        if still_owner is not None and not still_owner():
            # Several replicas: another worker took the upload over while the AI ran
            raise UploadTakenOver('Another worker took the upload over; its result is not saved.')
        store.save_file(ref, result.workbook_path, workbook_name(ref.customer, ref.version))
    except BaseException as error:
        elapsed = time.monotonic() - started
        if isinstance(error, UploadTakenOver):
            # The proposal belongs to the new owner now: leave its status alone
            logger.warning('Proposal %s: %s', ref.id, error)
        elif retry_temporary and is_retryable_ai_error(error):
            metrics.record_ai_run('retrying', elapsed)
            logger.warning('Proposal %s: temporary AI provider failure; keeping it in progress.', ref.id)
        else:
            store.set_status(ref, ProposalStatus.AI_GENERATING, AiStatus.FAILED,
                             error=f'{type(error).__name__}: {error}'[:300])
            metrics.record_ai_run('failed', elapsed)
            logger.warning('Proposal %s: AI run failed.', ref.id)
        raise

    # Done: "Klaar om na te kijken".
    store.set_status(ref, ProposalStatus.READY_FOR_REVIEW, None)
    metrics.record_ai_run('succeeded', time.monotonic() - started)
    logger.info(f'Proposal {ref.id} is ready for review.')
    return result


def run_for_customer(
    customer: str,
    settings: MappingSettings,
    *,
    proposal_type: str = 'inbound',
    source_dir: Path = SOURCE_DIR,
    store: ProposalStore | None = None,
    run: RunMapping | None = None,
) -> tuple[ProposalRef, MappingResult]:
    """Both steps at once (used by ``python main.py --customer``).

    ``store`` and ``run`` can be replaced in tests, so no real Gemini call or SFTP share is needed.
    """
    store = store or ProposalStore(proposal_storage())
    if not find_xml_files(Path(source_dir)):
        raise InputDataError(f'No customer XML files in {source_dir}.')  # no row for an empty upload
    ref = start_proposal(customer, store, proposal_type=proposal_type)
    return ref, generate_proposal(ref, settings, source_dir, store, run)
