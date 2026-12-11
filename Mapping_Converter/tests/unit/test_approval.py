import json
from datetime import UTC, datetime

import pytest

from scripts.errors import ProposalConflictError, ProposalNotFoundError
from services.approval import approve_proposal, clean_description
from services.statuses import ProposalStatus

AI_CHECKING_REVIEW = ProposalStatus.AI_CHECKING_REVIEW.value
NOW = datetime(2026, 11, 20, 10, 0, tzinfo=UTC)


def write_metadata(root, status='In review', *, customer='nouryon', version='v1',
                   proposal_type='inbound', filename='metadata.json', **extra):
    folder = root / customer / version / proposal_type
    folder.mkdir(parents=True, exist_ok=True)
    path = folder / filename
    path.write_text(json.dumps({'customer': 'Nouryon', 'status': status, **extra}), encoding='utf-8')
    return path


def read(path):
    return json.loads(path.read_text(encoding='utf-8'))


# --- happy path -------------------------------------------------------------

def test_approve_sets_ai_checking_review_and_stores_description(proposals_root, proposals_storage):
    path = write_metadata(proposals_root, uploaded_at='2026-11-19T09:00:00+00:00')

    result = approve_proposal(proposals_storage, 'nouryon', 'v1', 'inbound',
                              'Eerste versie voor Nouryon', now=NOW)

    data = read(path)
    assert data['status'] == AI_CHECKING_REVIEW
    assert data['approval_description'] == 'Eerste versie voor Nouryon'
    assert data['approved_at'] == '2026-11-20T10:00:00+00:00'
    assert data['uploaded_at'] == '2026-11-19T09:00:00+00:00'  # other fields are kept
    assert result.status == AI_CHECKING_REVIEW
    assert result.to_dict()['proposal_type'] == 'inbound'


def test_tc_63_02_approving_starts_the_review_and_not_the_conversion(proposals_root, proposals_storage):
    """TC-63-02 step 1: after approving, AI review 'Bezig' and conversion 'Niet uitgevoerd'."""
    path = write_metadata(proposals_root, review_status='FAILED', conversion_status='FAILED')

    approve_proposal(proposals_storage, 'nouryon', 'v1', 'inbound', 'Ok', now=NOW)

    data = read(path)
    assert data['review_status'] == 'RUNNING'
    assert data['conversion_status'] == 'NOT_RUN'


def test_approving_again_clears_the_results_of_the_previous_attempt(proposals_root, proposals_storage):
    path = write_metadata(proposals_root, ai_status='FAILED', review_status='FAILED', conversion_status='NOT_RUN',
                          ai_review={'decision': 'REJECTED'}, ai_review_error='timeout',
                          conversion_error='boom', cleanup_error='sftp')

    result = approve_proposal(proposals_storage, 'nouryon', 'v1', 'inbound', 'Ok', now=NOW)

    data = read(path)
    assert data['ai_status'] == 'RUNNING'
    for field in ('ai_review', 'ai_review_error', 'conversion_error', 'cleanup_error'):
        assert field not in data
    assert result.review_passed is False


def test_approving_after_a_failed_conversion_keeps_the_passed_review(proposals_root, proposals_storage):
    path = write_metadata(proposals_root, review_status='SUCCEEDED', conversion_status='FAILED')

    result = approve_proposal(proposals_storage, 'nouryon', 'v1', 'inbound', 'Ok', now=NOW)

    data = read(path)
    assert data['review_status'] == 'SUCCEEDED'
    assert data['conversion_status'] == 'NOT_RUN'
    assert result.review_passed is True


@pytest.mark.parametrize('status', ['READY_FOR_REVIEW', 'IN_REVIEW', 'In review'])
def test_approvable_statuses(proposals_root, proposals_storage, status):
    write_metadata(proposals_root, status=status)
    assert approve_proposal(proposals_storage, 'nouryon', 'v1', 'inbound', 'Ok').status == AI_CHECKING_REVIEW


def test_description_is_stripped(proposals_root, proposals_storage):
    path = write_metadata(proposals_root)
    approve_proposal(proposals_storage, 'nouryon', 'v1', 'inbound', '  Kolom datum aangepast  ')
    assert read(path)['approval_description'] == 'Kolom datum aangepast'


def test_lookup_is_case_insensitive(proposals_root, proposals_storage):
    write_metadata(proposals_root, customer='Nouryon', proposal_type='Inbound')
    result = approve_proposal(proposals_storage, 'NOURYON', 'V1', 'inbound', 'Ok')
    assert (result.company, result.version, result.proposal_type) == ('Nouryon', 'v1', 'Inbound')


def test_proposal_json_is_used_when_metadata_json_is_missing(proposals_root, proposals_storage):
    path = write_metadata(proposals_root, filename='proposal.json')
    approve_proposal(proposals_storage, 'nouryon', 'v1', 'inbound', 'Ok')
    assert read(path)['status'] == AI_CHECKING_REVIEW


def test_metadata_json_wins_over_proposal_json(proposals_root, proposals_storage):
    preferred = write_metadata(proposals_root, filename='metadata.json')
    other = write_metadata(proposals_root, filename='proposal.json')
    approve_proposal(proposals_storage, 'nouryon', 'v1', 'inbound', 'Ok')
    assert read(preferred)['status'] == AI_CHECKING_REVIEW
    assert read(other)['status'] == 'In review'


# --- description ------------------------------------------------------------

@pytest.mark.parametrize('description', [None, '', '   ', '\t\n'])
def test_empty_description_is_allowed(description):
    assert clean_description(description) == ''


def test_description_of_200_characters_is_allowed():
    assert len(clean_description('a' * 200)) == 200


def test_description_longer_than_200_characters_is_rejected():
    with pytest.raises(ValueError, match='200'):
        clean_description('a' * 201)


def test_invalid_description_does_not_change_metadata(proposals_root, proposals_storage):
    path = write_metadata(proposals_root)
    with pytest.raises(ValueError):
        approve_proposal(proposals_storage, 'nouryon', 'v1', 'inbound', 'a' * 201)
    assert read(path)['status'] == 'In review'


# --- status -----------------------------------------------------------------

def test_cannot_approve_while_ai_review_is_running(proposals_root, proposals_storage):
    path = write_metadata(proposals_root, status=AI_CHECKING_REVIEW, approval_description='Eerste')
    with pytest.raises(ProposalConflictError, match='AI-controle is al bezig'):
        approve_proposal(proposals_storage, 'nouryon', 'v1', 'inbound', 'Tweede')
    assert read(path)['approval_description'] == 'Eerste'  # cannot be changed afterwards


@pytest.mark.parametrize('status', ['AI_GENERATING', 'RETURNED', None])
def test_other_statuses_cannot_be_approved(proposals_root, proposals_storage, status):
    write_metadata(proposals_root, status=status)
    with pytest.raises(ProposalConflictError):
        approve_proposal(proposals_storage, 'nouryon', 'v1', 'inbound', 'Ok')


def test_invalid_json_is_a_conflict(proposals_root, proposals_storage):
    path = write_metadata(proposals_root)
    path.write_text('{niet geldig', encoding='utf-8')
    with pytest.raises(ProposalConflictError, match='geen geldige JSON'):
        approve_proposal(proposals_storage, 'nouryon', 'v1', 'inbound', 'Ok')


# --- not found / invalid parameters -----------------------------------------

@pytest.mark.parametrize(('company', 'version', 'proposal_type'), [
    ('onbekend', 'v1', 'inbound'),
    ('nouryon', 'v9', 'inbound'),
    ('nouryon', 'v1', 'outbound'),
])
def test_unknown_proposal_is_not_found(proposals_root, proposals_storage, company, version, proposal_type):
    write_metadata(proposals_root)
    with pytest.raises(ProposalNotFoundError):
        approve_proposal(proposals_storage, company, version, proposal_type, 'Ok')


def test_folder_without_metadata_is_not_found(proposals_root, proposals_storage):
    (proposals_root / 'nouryon' / 'v1' / 'inbound').mkdir(parents=True)
    with pytest.raises(ProposalNotFoundError, match='Geen metadata'):
        approve_proposal(proposals_storage, 'nouryon', 'v1', 'inbound', 'Ok')


@pytest.mark.parametrize(('company', 'version', 'proposal_type', 'message'), [
    ('', 'v1', 'inbound', 'Bedrijf'),
    ('a' * 21, 'v1', 'inbound', 'Bedrijf'),
    ('nouryon', 'v1', '', 'Proposaltype'),
    ('nouryon', 'v1', 'a' * 21, 'Proposaltype'),
    ('nouryon', '1', 'inbound', 'Versie'),
    ('nouryon', 'versie1', 'inbound', 'Versie'),
])
def test_invalid_parameters_are_rejected(proposals_storage, company, version, proposal_type, message):
    with pytest.raises(ValueError, match=message):
        approve_proposal(proposals_storage, company, version, proposal_type, 'Ok')


# --- Story IT2627T06-318: override an AI rejection ---------------------------

AI_FINDINGS = {'decision': 'REJECTED', 'summary': 'Tegenstrijdige mappings',
               'findings': ['INCOTERMS1 twee keer gemapt']}


def test_override_on_returned_proposal_is_allowed(proposals_root, proposals_storage):
    path = write_metadata(proposals_root, status='RETURNED', ai_review=AI_FINDINGS,
                          review_status='FAILED', conversion_status='NOT_RUN')

    result = approve_proposal(proposals_storage, 'nouryon', 'v1', 'inbound',
                              'Bewust afgeweken van de AI', override=True, now=NOW)

    data = read(path)
    assert data['status'] == AI_CHECKING_REVIEW
    assert data['ai_review'] == AI_FINDINGS  # the original AI findings stay recognisable
    assert data['ai_review_overridden'] is True
    assert data['overridden_at'] == '2026-11-20T10:00:00+00:00'
    assert data['review_status'] == 'SUCCEEDED'  # the AI review does not run again
    assert data['conversion_status'] == 'NOT_RUN'
    assert data['approval_description'] == 'Bewust afgeweken van de AI'
    assert result.status == AI_CHECKING_REVIEW
    assert result.review_passed is True
    assert result.overridden is True


def test_override_clears_technical_errors_of_the_previous_attempt(proposals_root, proposals_storage):
    path = write_metadata(proposals_root, status='RETURNED', ai_review=AI_FINDINGS,
                          conversion_error='boom', cleanup_error='sftp')

    approve_proposal(proposals_storage, 'nouryon', 'v1', 'inbound', 'Ok', override=True, now=NOW)

    data = read(path)
    assert 'conversion_error' not in data
    assert 'cleanup_error' not in data
    assert data['ai_review'] == AI_FINDINGS


def test_normal_approval_is_not_marked_as_overridden(proposals_root, proposals_storage):
    path = write_metadata(proposals_root, status='IN_REVIEW')

    result = approve_proposal(proposals_storage, 'nouryon', 'v1', 'inbound', 'Ok', now=NOW)

    assert result.overridden is False
    assert 'ai_review_overridden' not in read(path)
    assert 'overridden_at' not in read(path)


@pytest.mark.parametrize('status', ['IN_REVIEW', 'READY_FOR_REVIEW', 'In review', 'AI_GENERATING', None])
def test_override_on_a_proposal_that_is_not_returned_is_a_conflict(proposals_root, proposals_storage, status):
    path = write_metadata(proposals_root, status=status)
    with pytest.raises(ProposalConflictError, match='afgekeurd'):
        approve_proposal(proposals_storage, 'nouryon', 'v1', 'inbound', 'Ok', override=True)
    assert read(path)['status'] == status  # metadata unchanged
    assert 'ai_review_overridden' not in read(path)


def test_override_after_a_technical_error_is_a_conflict(proposals_root, proposals_storage):
    """A technical error (no content rejection) puts the proposal back in review: no override."""
    path = write_metadata(proposals_root, status='IN_REVIEW', ai_status='FAILED',
                          ai_review_error='Gemini not reachable', review_status='FAILED')
    with pytest.raises(ProposalConflictError):
        approve_proposal(proposals_storage, 'nouryon', 'v1', 'inbound', 'Ok', override=True)
    data = read(path)
    assert data['status'] == 'IN_REVIEW'
    assert data['ai_review_error'] == 'Gemini not reachable'


def test_returned_proposal_without_override_is_a_conflict(proposals_root, proposals_storage):
    path = write_metadata(proposals_root, status='RETURNED', ai_review=AI_FINDINGS)
    with pytest.raises(ProposalConflictError):
        approve_proposal(proposals_storage, 'nouryon', 'v1', 'inbound', 'Ok')
    assert read(path)['status'] == 'RETURNED'


@pytest.mark.parametrize('ai_review', [None, {'decision': 'ACCEPTED', 'summary': 'Ok', 'findings': []}])
def test_override_on_returned_without_rejected_ai_review_is_a_conflict(proposals_root, proposals_storage, ai_review):
    extra = {'ai_review': ai_review} if ai_review is not None else {}
    path = write_metadata(proposals_root, status='RETURNED', **extra)
    with pytest.raises(ProposalConflictError, match='afgekeurd'):
        approve_proposal(proposals_storage, 'nouryon', 'v1', 'inbound', 'Ok', override=True)
    assert read(path)['status'] == 'RETURNED'
    assert 'ai_review_overridden' not in read(path)


def test_override_while_ai_check_is_running_is_a_conflict(proposals_root, proposals_storage):
    """Double click: the first override already set AI_CHECKING_REVIEW."""
    path = write_metadata(proposals_root, status='RETURNED', ai_review=AI_FINDINGS)
    approve_proposal(proposals_storage, 'nouryon', 'v1', 'inbound', 'Eerste', override=True, now=NOW)

    with pytest.raises(ProposalConflictError, match='AI-controle is al bezig'):
        approve_proposal(proposals_storage, 'nouryon', 'v1', 'inbound', 'Tweede', override=True)
    assert read(path)['approval_description'] == 'Eerste'
