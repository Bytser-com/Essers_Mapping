"""Workflow statuses of a mapping proposal, shared by all converter services.

Same codes as Mapping_Proposal (services/proposals.py) writes in proposal.json; the
frontend translates them to Dutch labels.
"""
from __future__ import annotations

from enum import StrEnum


class ProposalStatus(StrEnum):
    AI_GENERATING = 'AI_GENERATING'            # "AI maakt voorstel"
    READY_FOR_REVIEW = 'READY_FOR_REVIEW'      # "Klaar om na te kijken"
    IN_REVIEW = 'IN_REVIEW'                    # "In review"
    AI_CHECKING_REVIEW = 'AI_CHECKING_REVIEW'  # "AI-controle bezig"
    RETURNED = 'RETURNED'                      # "Teruggestuurd"


class StepStatus(StrEnum):
    """Status of one step after approving a proposal: the AI review or the conversion
    to a mapping package (story IT2627T06-63). The frontend shows the Dutch label."""
    NOT_RUN = 'NOT_RUN'      # "Niet uitgevoerd"
    RUNNING = 'RUNNING'      # "Bezig"
    SUCCEEDED = 'SUCCEEDED'  # "Geslaagd"
    FAILED = 'FAILED'        # "Mislukt"


# Fields in proposal.json / metadata.json; a missing field means NOT_RUN.
REVIEW_STATUS_FIELD = 'review_status'
CONVERSION_STATUS_FIELD = 'conversion_status'


# Version_Control writes this spelling after a reviewed Excel was uploaded again.
LEGACY_IN_REVIEW = 'In review'

# Statuses in which an analyst may approve a proposal.
APPROVABLE_STATUSES = frozenset({ProposalStatus.READY_FOR_REVIEW, ProposalStatus.IN_REVIEW, LEGACY_IN_REVIEW})

# Statuses in which an analyst may approve a proposal despite the AI rejection (story IT2627T06-318).
OVERRIDABLE_STATUSES = frozenset({ProposalStatus.RETURNED})
