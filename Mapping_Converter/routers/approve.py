"""Approve endpoint for a reviewed mapping proposal (story IT2627T06-185).

POST /approve?company=<customer>&version=v<N>&proposalType=<type>
    body: {"description": "<what changed, optional, max 200 characters>"}

Sets the proposal to AI_CHECKING_REVIEW ("AI-controle bezig"), stores the
description, and launches the AI review in the backend.

    400  invalid input (too long description, invalid parameters)
    404  customer, version, proposal type or metadata not found
    409  proposal cannot be approved in its current status (e.g. AI review running)
    502  the shared SFTP storage is not reachable
"""

from __future__ import annotations

import json
import logging
import re
import time
from typing import Annotated

from fastapi import APIRouter, BackgroundTasks, Depends, HTTPException, Query
from pydantic import BaseModel

from scripts.errors import MappingConversionError, ProposalConflictError, ProposalNotFoundError, StorageError
from services.approval import approve_proposal
from services.auth import AuthenticatedUser, require_authorized_user
from services.metrics import metrics
from services.proposal_files import (
    METADATA_FILES,
    ProposalLocation,
    read_metadata,
    write_metadata,
)
from services.statuses import (
    CONVERSION_STATUS_FIELD,
    REVIEW_STATUS_FIELD,
    ProposalStatus,
    StepStatus,
)
from services.storage import Storage, packages_storage, proposal_storage

logger = logging.getLogger(__name__)

router = APIRouter()

_VERSION = re.compile(r"^v\d+$", re.IGNORECASE)
_active_reviews: set[tuple[str, str, str]] = set()


class ApproveRequest(BaseModel):
    description: str = ""
    # Approve despite a content AI rejection (story IT2627T06-318)
    override: bool = False


def get_proposal_storage() -> Storage:
    return proposal_storage()


def get_packages_storage() -> Storage:
    return packages_storage()


# Documented in the OpenAPI schema (/docs); the frontend shows ``detail`` to the analyst.
ERROR_RESPONSES: dict[int | str, dict] = {
    400: {"description": "Invalid input: too long description, invalid parameters"},
    404: {"description": "Customer, version, proposal type or metadata not found"},
    409: {
        "description": "Proposal cannot be approved in its current status (e.g. AI review running)"
    },
    422: {"description": "Proposal rejected by AI review or contains invalid mapping rules"},
    502: {
        "description": "The shared SFTP storage is not reachable, the AI review could not complete or the conversion failed"
    },
}


def _update_metadata(
    storage: Storage, company: str, version: str, proposal_type: str, fields: dict
) -> None:
    """Write a few fields into the proposal's metadata; a failure is only logged."""
    from services.proposal_files import find_proposal

    try:
        with storage.session() as s:
            location = find_proposal(s, company, version, proposal_type)
            meta = read_metadata(s, location)
            meta.update(fields)
            write_metadata(s, location, meta)
    except Exception as exc:
        logger.warning(
            "Could not update metadata of %s/%s/%s: %s",
            company,
            version,
            proposal_type,
            exc,
        )


def _convert_and_remove_proposal(
    storage: Storage,
    pkg_storage: Storage | None,
    contents: bytes,
    company: str,
    version: str,
    proposal_type: str,
    *,
    overridden: bool = False,
    approved_by: str | None = None,
) -> tuple[bool, str | None, bool]:
    """Convert an accepted proposal to a mapping package and remove the proposal.

    Returns ``(succeeded, error_message, is_validation_error)``. When conversion fails,
    the proposal returns to ``IN_REVIEW`` with ``conversion_status`` ``FAILED``.
    """
    from services.packages import (
        DEFAULT_USER,
        convert_excel_to_package,
        format_semver,
        set_active_version,
    )
    from services.proposal_files import delete_proposal_after_conversion, find_proposal

    try:
        if pkg_storage is None:
            pkg_storage = get_packages_storage()

        with storage.session() as s:
            location = find_proposal(s, company, version, proposal_type)
            meta = read_metadata(s, location)
            user_created = (
                approved_by
                or meta.get("uploadUser")
                or meta.get("upload_user")
                or meta.get("createdBy")
                or DEFAULT_USER
            )
            package_ver = meta.get("package_version") or format_semver(version)
            description = meta.get("approval_description") or None

        _, sftp_path = convert_excel_to_package(
            pkg_storage,
            contents,
            company,
            version,
            proposal_type,
            user_created=user_created,
            package_version=package_ver,
            description=description,
        )
        # The new version becomes the active version of the customer for this type
        set_active_version(
            pkg_storage, company, version, proposal_type, updated_by=user_created
        )
    except Exception as exc:
        is_validation_error = isinstance(exc, MappingConversionError)
        logger.warning(
            "Conversion of %s/%s/%s failed: %s", company, version, proposal_type, exc
        )
        failure_fields = {
            "status": (
                ProposalStatus.RETURNED.value
                if overridden
                else ProposalStatus.IN_REVIEW.value
            ),
            # Validation errors are deterministic (analyst must fix the Excel); only technical
            # failures set ai_status='FAILED' so /ai-retry does not re-run Gemini on invalid rules.
            "ai_status": None if is_validation_error else "FAILED",
            "conversion_error": str(exc),
            CONVERSION_STATUS_FIELD: StepStatus.FAILED.value,
        }
        if overridden:
            failure_fields[REVIEW_STATUS_FIELD] = StepStatus.FAILED.value
        _update_metadata(
            storage,
            company,
            version,
            proposal_type,
            failure_fields,
        )
        return False, str(exc), is_validation_error

    logger.info(
        "Proposal %s/%s/%s converted and saved to package: %s",
        company,
        version,
        proposal_type,
        sftp_path,
    )
    # The package now holds the mapping; the proposal is removed (conversion succeeded)
    try:
        with storage.session() as s:
            delete_proposal_after_conversion(s, company, version, proposal_type)
    except Exception as exc:
        # The package is already saved, so the review and the conversion stay 'Geslaagd'
        logger.error(
            "Proposal %s/%s/%s was converted, but removing the proposal failed: %s",
            company,
            version,
            proposal_type,
            exc,
        )
        _update_metadata(
            storage,
            company,
            version,
            proposal_type,
            {
                "ai_status": None,
                "cleanup_error": str(exc),
                CONVERSION_STATUS_FIELD: StepStatus.SUCCEEDED.value,
            },
        )
    return True, None, False


def rejection_message(review_result: dict) -> str:
    """Short message for a rejection: how many problems, and where to read them with their solutions.

    The problems themselves are stored in the proposal metadata (ai_review) and shown on the
    proposal page, so they are not pasted into this one line.
    """
    findings = review_result.get("findings") or []
    issues = review_result.get("issues") or []
    stored_count = max(len(findings), len(issues))
    count = review_result.get("finding_count")
    if isinstance(count, bool) or not isinstance(count, int) or count < stored_count:
        count = stored_count
    if count == 0:
        summary = review_result.get("summary") or "Het voorstel voldoet niet aan de kwaliteitseisen."
        return f"Het voorstel is afgekeurd door de AI-controle: {summary}"
    problems = "1 probleem" if count == 1 else f"{count} problemen"
    return (
        f"Het voorstel is afgekeurd door de AI-controle: {problems} gevonden. "
        "Open het voorstel om de problemen en de oplossingen te bekijken."
    )


def trigger_ai_review(
    storage: Storage,
    company: str,
    version: str,
    proposal_type: str,
    pkg_storage: Storage | None = None,
    review_passed: bool = False,
    overridden: bool = False,
    approved_by: str | None = None,
) -> dict | None:
    """Download the proposal's Excel file from storage, run the Gemini review,
    and if accepted by AI, convert the proposal to a mapping package on the packages storage.

    Story IT2627T06-63: keeps review_status and conversion_status up to date. When the
    conversion fails, the result gets conversion_status FAILED and the proposal stays.
    With review_passed the AI already accepted this Excel, so only the conversion runs.
    """
    from scripts.pipeline import run_review
    from services.proposal_files import find_proposal, read_metadata, write_metadata

    review_key = (
        company.strip().lower(),
        version.strip().lower(),
        proposal_type.strip().lower(),
    )
    _active_reviews.add(review_key)
    started = time.monotonic()
    logger.info("Starting AI review for %s/%s/%s", company, version, proposal_type)
    try:
        contents = None
        with storage.session() as s:
            location = find_proposal(s, company, version, proposal_type)
            meta = read_metadata(s, location)
            filename = meta.get("filename")
            folder = location.folder
            if filename and s.exists(f"{folder}/{filename}"):
                contents = s.read_bytes(f"{folder}/{filename}")

        if contents is None:
            import sftp_service

            contents, _ = sftp_service.download_proposal_excel_from_sftp(
                company, version, proposal_type
            )

        if review_passed:
            review_result = {"decision": "ACCEPTED", "summary": "", "findings": []}
            logger.info(
                "AI review already passed for %s/%s/%s; retrying only the conversion",
                company,
                version,
                proposal_type,
            )
        else:
            review_result = run_review(contents)
        decision = review_result.get("decision", "ACCEPTED")
        if not review_passed:
            logger.info(
                "AI review completed for %s/%s/%s: %s",
                company,
                version,
                proposal_type,
                decision,
            )

        if decision == "REJECTED":
            with storage.session() as s:
                location = find_proposal(s, company, version, proposal_type)
                meta = read_metadata(s, location)
                meta["ai_review"] = review_result
                meta["status"] = "RETURNED"
                # The AI review itself succeeded and found content mistakes; ai_status is only FAILED on technical errors
                meta["ai_status"] = None
                # Rejected by the AI: the conversion does not start
                meta[REVIEW_STATUS_FIELD] = StepStatus.FAILED.value
                meta[CONVERSION_STATUS_FIELD] = StepStatus.NOT_RUN.value
                write_metadata(s, location, meta)
        else:
            _update_metadata(
                storage,
                company,
                version,
                proposal_type,
                {
                    REVIEW_STATUS_FIELD: StepStatus.SUCCEEDED.value,
                    CONVERSION_STATUS_FIELD: StepStatus.RUNNING.value,
                },
            )
            converted, conv_error, is_validation_error = _convert_and_remove_proposal(
                storage,
                pkg_storage,
                contents,
                company,
                version,
                proposal_type,
                overridden=overridden,
                approved_by=approved_by,
            )
            if not converted:
                review_result = {
                    **review_result,
                    CONVERSION_STATUS_FIELD: StepStatus.FAILED.value,
                    "conversion_error": conv_error,
                    "conversion_validation_error": is_validation_error,
                }
            else:
                review_result = {
                    **review_result,
                    CONVERSION_STATUS_FIELD: StepStatus.SUCCEEDED.value,
                }

        if not review_passed:
            metrics.record_ai_review(decision, time.monotonic() - started)
        return review_result

    except Exception as exc:
        if not review_passed:
            metrics.record_ai_review("FAILED", time.monotonic() - started)
        logger.warning(
            "AI review for %s/%s/%s did not complete: %s",
            company,
            version,
            proposal_type,
            exc,
        )
        if overridden:
            steps = {
                REVIEW_STATUS_FIELD: StepStatus.FAILED.value,
                CONVERSION_STATUS_FIELD: StepStatus.FAILED.value,
            }
        elif review_passed:
            steps = {
                REVIEW_STATUS_FIELD: StepStatus.SUCCEEDED.value,
                CONVERSION_STATUS_FIELD: StepStatus.FAILED.value,
            }
        else:
            steps = {
                REVIEW_STATUS_FIELD: StepStatus.FAILED.value,
                CONVERSION_STATUS_FIELD: StepStatus.NOT_RUN.value,
            }
        # Back to the analyst, who can approve (or override) it again
        _update_metadata(
            storage,
            company,
            version,
            proposal_type,
            {
                "status": (
                    ProposalStatus.RETURNED.value
                    if overridden
                    else ProposalStatus.IN_REVIEW.value
                ),
                "ai_status": "FAILED",
                "ai_review_error": str(exc),
                **steps,
            },
        )
        return None
    finally:
        _active_reviews.discard(review_key)


def find_stuck_proposals(
    storage: Storage,
    company: str | None = None,
    version: str | None = None,
    proposal_type: str | None = None,
) -> list[ProposalLocation]:
    company_filter = company.strip().lower() if company else None
    version_filter = version.strip().lower() if version else None
    type_filter = proposal_type.strip().lower() if proposal_type else None

    results: list[ProposalLocation] = []
    with storage.session() as s:
        try:
            customers = s.list_dirs("")
        except Exception as e:
            logger.warning("Failed to list root dirs on storage: %s", e)
            return []

        for cust in customers:
            if company_filter and cust.lower() != company_filter:
                continue
            try:
                versions = s.list_dirs(cust)
            except Exception:
                continue
            for ver in versions:
                if not _VERSION.fullmatch(ver):
                    continue
                if version_filter and ver.lower() != version_filter:
                    continue
                try:
                    types = s.list_dirs(f"{cust}/{ver}")
                except Exception:
                    continue
                for prop_t in types:
                    if type_filter and prop_t.lower() != type_filter:
                        continue
                    folder = f"{cust}/{ver}/{prop_t}"
                    meta_path = None
                    for name in METADATA_FILES:
                        if s.exists(f"{folder}/{name}"):
                            meta_path = f"{folder}/{name}"
                            break
                    if not meta_path:
                        continue
                    try:
                        meta = json.loads(s.read_text(meta_path))
                        if not isinstance(meta, dict):
                            continue
                    except Exception:
                        continue

                    # A proposal is stuck in AI review if status is AI_CHECKING_REVIEW,
                    # or if the AI review failed technically (RETURNED / IN_REVIEW + ai_status FAILED)
                    status = meta.get("status")
                    if (
                        status == ProposalStatus.AI_CHECKING_REVIEW.value
                        or status == "AI_CHECKING_REVIEW"
                        # The AI review failed on a technical error (story IT2627T06-155);
                        # a content rejection has no ai_status FAILED and is not retried
                        or (
                            status == ProposalStatus.RETURNED.value
                            and meta.get("ai_status") == "FAILED"
                        )
                        or (
                            status == ProposalStatus.IN_REVIEW.value
                            and meta.get("ai_status") == "FAILED"
                        )
                    ):
                        results.append(ProposalLocation(cust, ver, prop_t, meta_path))
    return results


@router.post("/ai-retry")
def ai_retry(
    background_tasks: BackgroundTasks,
    storage: Annotated[Storage, Depends(get_proposal_storage)],
    _current_user: Annotated[AuthenticatedUser, Depends(require_authorized_user)],
    company: Annotated[str | None, Query()] = None,
    version: Annotated[str | None, Query()] = None,
    proposal_type: Annotated[str | None, Query(alias="proposalType")] = None,
) -> dict:
    """Restart stuck AI reviews for all proposals currently in AI_CHECKING_REVIEW."""
    stuck_locations = find_stuck_proposals(
        storage, company=company, version=version, proposal_type=proposal_type
    )
    retried = []

    for loc in stuck_locations:
        key = (loc.customer.lower(), loc.version.lower(), loc.proposal_type.lower())
        if key in _active_reviews:
            logger.info(
                "Proposal %s/%s/%s is already actively reviewing; skipping retry enqueue.",
                loc.customer,
                loc.version,
                loc.proposal_type,
            )
            continue

        try:
            with storage.session() as s:
                meta = read_metadata(s, loc)
                meta["status"] = ProposalStatus.AI_CHECKING_REVIEW.value
                meta["ai_status"] = "RUNNING"
                meta.pop("ai_review_error", None)
                meta.pop("conversion_error", None)
                # The review runs again from the start
                meta[REVIEW_STATUS_FIELD] = StepStatus.RUNNING.value
                meta[CONVERSION_STATUS_FIELD] = StepStatus.NOT_RUN.value
                write_metadata(s, loc, meta)

            background_tasks.add_task(
                trigger_ai_review, storage, loc.customer, loc.version, loc.proposal_type
            )
            retried.append(
                {
                    "company": loc.customer,
                    "version": loc.version,
                    "proposal_type": loc.proposal_type,
                }
            )
            logger.info(
                "Restarted AI review for stuck proposal %s/%s/%s",
                loc.customer,
                loc.version,
                loc.proposal_type,
            )
        except Exception as e:
            logger.error(
                "Failed to restart AI review for %s/%s/%s: %s",
                loc.customer,
                loc.version,
                loc.proposal_type,
                e,
            )

    return {
        "status": "ok",
        "retried_count": len(retried),
        "retried_proposals": retried,
    }


@router.post("/approve", responses=ERROR_RESPONSES)
def approve(
    request: ApproveRequest,
    storage: Annotated[Storage, Depends(get_proposal_storage)],
    current_user: Annotated[AuthenticatedUser, Depends(require_authorized_user)],
    company: Annotated[str, Query()] = "",
    version: Annotated[str, Query()] = "",
    proposal_type: Annotated[str, Query(alias="proposalType")] = "",
) -> dict:
    try:
        result = approve_proposal(
            storage,
            company,
            version,
            proposal_type,
            request.description,
            override=request.override,
        )
    except ValueError as error:
        metrics.record_approval("invalid")
        raise HTTPException(status_code=400, detail=str(error)) from error
    except ProposalNotFoundError as error:
        metrics.record_approval("not_found")
        raise HTTPException(status_code=404, detail=str(error)) from error
    except ProposalConflictError as error:
        metrics.record_approval("conflict")
        raise HTTPException(status_code=409, detail=str(error)) from error
    except StorageError as error:
        metrics.record_approval("error")
        logger.exception("Approving a proposal failed")
        raise HTTPException(
            status_code=502, detail="De bestanden zijn tijdelijk niet bereikbaar"
        ) from error

    metrics.record_approval("completed")
    if result.overridden:
        logger.warning(
            "Proposal %s/%s/%s approved despite the AI rejection (override); converting without a new AI review",
            result.company,
            result.version,
            result.proposal_type,
        )
    else:
        logger.info(
            "Proposal %s/%s/%s approved; running AI review synchronously...",
            result.company,
            result.version,
            result.proposal_type,
        )
    approved_by = None if current_user.sub == "auth-disabled" else current_user.display_name
    review_result = trigger_ai_review(
        storage,
        result.company,
        result.version,
        result.proposal_type,
        review_passed=result.review_passed,
        overridden=result.overridden,
        approved_by=approved_by,
    )

    if review_result is None:
        detail = (
            "De omzetting na overschrijving kon niet worden voltooid. Het voorstel staat terug op "
            "'Teruggestuurd'; probeer het later opnieuw te overschrijven."
            if result.overridden
            else "De AI-controle kon niet worden voltooid. Het voorstel staat terug op 'In review'; "
            "keur het later opnieuw goed."
        )
        raise HTTPException(status_code=502, detail=detail)

    decision = review_result.get("decision", "ACCEPTED")
    if decision == "REJECTED":
        raise HTTPException(status_code=422, detail=rejection_message(review_result))

    if review_result.get(CONVERSION_STATUS_FIELD) == StepStatus.FAILED:
        if review_result.get("conversion_validation_error"):
            raise HTTPException(
                status_code=422,
                detail=f"Ongeldige mappingregels in het Excel-voorstel: {review_result.get('conversion_error', '')}",
            )
        detail = (
            "De AI-controle is overschreven, maar de omzetting naar een mapping package is mislukt. "
            "Het voorstel staat terug op 'Teruggestuurd'; probeer het opnieuw te overschrijven om "
            "enkel de omzetting opnieuw te proberen."
            if result.overridden
            else "De AI-controle is geslaagd, maar de omzetting naar een mapping package is mislukt. "
            "Het voorstel staat terug op 'In review'; keur het opnieuw goed om enkel de omzetting "
            "opnieuw te proberen."
        )
        raise HTTPException(status_code=502, detail=detail)

    return {
        "status": "ACCEPTED",
        "decision": "ACCEPTED",
        REVIEW_STATUS_FIELD: StepStatus.SUCCEEDED.value,
        CONVERSION_STATUS_FIELD: StepStatus.SUCCEEDED.value,
        "company": result.company,
        "version": result.version,
        "proposal_type": result.proposal_type,
        "approval_description": result.approval_description,
        "summary": review_result.get("summary", ""),
        "findings": review_result.get("findings", []),
        "message": "Het voorstel is goedgekeurd en geconverteerd naar een Mapping Package.",
        "overridden": result.overridden,
    }
