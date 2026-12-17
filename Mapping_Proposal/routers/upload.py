"""Upload endpoint for customer XML files (user stories 48, 60 and 292).

POST /upload  (multipart form)
    customer_name   the customer entered on the Home page
    proposal_type   type of proposal (e.g. inbound, outbound, inboud-accept)
    files           one or more XML files of that customer

The files are checked first (type, number, size, names; services/upload_files.py) and copied
in chunks to a hidden staging folder, so nothing is stored when an upload is refused.

The metadata document is then created directly on the shared storage (SFTP server).
If storing the metadata on SFTP fails, an HTTP error is returned immediately and nothing
is stored locally.

Once the metadata document exists on SFTP, the uploaded files are stored together in a new
folder in the source folder (data/source/, or INCOMING_DIR):

    data/source/<YYYYMMDD-HHMMSS>_<customer>_<random>/
        order_1.xml, order_2.xml, ...
        proposal_ref.json    {"customer": "Ostavel", "version": 1, "folder": "ostavel/v1/inbound", "proposal_type": "inbound"}
        upload.json          written LAST: {"customer": "Ostavel", "proposal_type": "inbound"}

As soon as upload.json is there, the watcher (services/incoming_watcher.py) picks up the
existing proposal reference and runs the AI mapping.
"""
from __future__ import annotations

import json
import logging
import os
import shutil
import uuid
from datetime import datetime
from pathlib import Path

from fastapi import APIRouter, BackgroundTasks, Depends, File, Form, HTTPException, Query, UploadFile

from scripts.config import incoming_dir
from services.auth import AuthenticatedUser, require_authorized_user
from services.incoming_watcher import PROPOSAL_REF, UPLOAD_MARKER
from services.metrics import metrics
from services.proposals import AiStatus, ProposalStatus, ProposalStore, customer_folder_name
from services.reuse_claims import claim_failed_version
from services.storage import proposal_storage
from services.upload_files import (
    STAGING_PREFIX,
    UploadLimits,
    UploadRejected,
    checked_file_names,
    remove_stale_staging,
    save_uploaded_files,
)

logger = logging.getLogger(__name__)

router = APIRouter()


def get_proposal_store() -> ProposalStore:
    return ProposalStore(proposal_storage())


@router.post('/upload', status_code=201)
async def upload_xml(
    files: list[UploadFile] = File(...),
    customer_name: str = Form(''),
    proposal_type: str | None = Form(None),
    store: ProposalStore = Depends(get_proposal_store),
    current_user: AuthenticatedUser = Depends(require_authorized_user),
):
    customer = customer_name.strip()
    if not customer:
        metrics.record_upload('rejected_validation')
        raise HTTPException(status_code=400, detail='Upload mislukt: Vul eerst een klant in.')

    prop_type = (proposal_type or '').strip().lower()
    if not prop_type:
        metrics.record_upload('rejected_validation')
        raise HTTPException(status_code=400, detail='Upload mislukt: proposal_type is verplicht (field is required).')

    # File types (verified by magic bytes/content), number of files, sizes and names (user story 292)
    limits = UploadLimits.from_config()
    remove_stale_staging(incoming_dir())
    staging = incoming_dir() / f'{STAGING_PREFIX}{uuid.uuid4().hex}'
    try:
        names = checked_file_names([file.filename for file in files], limits, check_extensions=False)
        await save_uploaded_files(files, names, staging, limits)
        return _register_upload(store, customer, prop_type, names, staging, created_by=current_user.display_name)
    except UploadRejected as rejected:
        metrics.record_upload('rejected_validation')
        raise HTTPException(status_code=rejected.status_code, detail=rejected.detail) from None
    except HTTPException:
        raise
    except Exception as error:
        metrics.record_upload('error')
        logger.error('Failed to receive the uploaded files for %r: %s', customer, error)
        # The details stay in the log; the analist gets a message without internal paths
        raise HTTPException(status_code=500, detail='Upload mislukt: de bestanden konden niet ontvangen worden. Probeer het opnieuw.') from None
    finally:
        # A rejected or half-failed upload leaves nothing behind (after success the folder was moved)
        shutil.rmtree(staging, ignore_errors=True)

def _register_upload(
    store: ProposalStore,
    customer: str,
    prop_type: str,
    names: list[str],
    staging: Path,
    created_by: str = 'Analist A',
) -> dict:
    """Create the proposal on SFTP and hand the checked files in ``staging`` to the watcher."""
    # Check on SFTP if an active (non-failed) proposal already exists for this company + type
    try:
        if store.has_proposal(customer, proposal_type=prop_type):
            metrics.record_upload('rejected_active')
            raise HTTPException(
                status_code=400,
                detail=f'Upload mislukt: er is momenteel al een voorstel actief voor {customer} ({prop_type}). Dit voorstel moet eerst afgerond worden.',
            )
    except HTTPException:
        raise
    except Exception as error:
        metrics.record_upload('error')
        logger.error('Failed to check existing proposals on SFTP for %r: %s', customer, error)
        raise HTTPException(
            status_code=500,
            detail=f'Upload mislukt: kan metadata niet opslaan op SFTP server: {error}',
        )

    # First create the proposal metadata document on the SFTP storage.
    # If the SFTP server is unreachable or fails, return an error code instead of 200/201.
    try:
        # Only one upload may reuse the version of a failed proposal, also across replicas
        ref = store.create_proposal(
            customer,
            proposal_type=prop_type,
            created_by=created_by,
            reuse_guard=lambda key: claim_failed_version(key, incoming_dir()),
        )
    except Exception as error:
        metrics.record_upload('error')
        logger.error('Failed to create proposal metadata on SFTP for %r: %s', customer, error)
        raise HTTPException(
            status_code=500,
            detail=f'Upload mislukt: kan metadata niet opslaan op SFTP server: {error}',
        )

    # A new folder per upload, so the AI handles all files of this upload together
    upload_id = f'{datetime.now():%Y%m%d-%H%M%S}_{customer_folder_name(customer)}_{uuid.uuid4().hex[:6]}'
    folder = incoming_dir() / upload_id
    try:
        # The checked files become the upload folder in one step
        os.replace(staging, folder)

        # proposal_ref.json links this upload to the proposal already created on SFTP
        temp_ref = folder / f'.{PROPOSAL_REF}.tmp'
        temp_ref.write_text(
            json.dumps({'customer': ref.customer, 'version': ref.version, 'folder': ref.folder, 'proposal_type': ref.proposal_type}),
            encoding='utf-8',
        )
        os.replace(temp_ref, folder / PROPOSAL_REF)

        # upload.json LAST (written under another name first): only now the watcher picks it up
        temp = folder / f'.{UPLOAD_MARKER}.tmp'
        temp.write_text(json.dumps({'customer': customer, 'proposal_type': prop_type}, ensure_ascii=False), encoding='utf-8')
        os.replace(temp, folder / UPLOAD_MARKER)
    except Exception as error:
        metrics.record_upload('error')
        shutil.rmtree(folder, ignore_errors=True)
        try:
            store.set_status(ref, ProposalStatus.AI_GENERATING, AiStatus.FAILED, error=f'Upload error: {error}'[:300])
        except Exception as status_error:
            logger.error('Failed to mark upload %s as failed on SFTP: %s', upload_id, status_error)
        logger.error('Failed to save uploaded files for upload %s: %s', upload_id, error)
        raise HTTPException(status_code=500, detail=f'Upload mislukt: {error}')

    metrics.record_upload('accepted')
    return {'upload_id': upload_id, 'customer': customer, 'proposal_type': prop_type, 'files': names}


def trigger_watcher_retry(store: ProposalStore) -> None:
    from services.incoming_watcher import IncomingWatcher
    try:
        IncomingWatcher(incoming_dir(), store).run_once()
    except Exception as e:
        logger.warning('Error running watcher after ai-retry: %s', e)


@router.post('/ai-retry')
def ai_retry(
    background_tasks: BackgroundTasks,
    store: ProposalStore = Depends(get_proposal_store),
    customer: str | None = Query(None),
    version: int | None = Query(None),
    proposal_type: str | None = Query(None, alias='proposalType'),
    _current_user: AuthenticatedUser = Depends(require_authorized_user),
) -> dict:
    """Restart stuck (mislukt) proposals by recovering failed uploads and resetting status."""
    from services.retry import retry_failed_proposals

    retried = retry_failed_proposals(
        store=store,
        incoming=incoming_dir(),
        customer=customer,
        version=version,
        proposal_type=proposal_type,
    )

    metrics.record_retry(len(retried))
    background_tasks.add_task(trigger_watcher_retry, store)

    return {
        'status': 'ok',
        'retried_count': len(retried),
        'retried_proposals': retried,
    }

