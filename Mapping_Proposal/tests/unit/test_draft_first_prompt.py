"""Prompt policy: useful drafts without giving up exact-path guardrails."""

from scripts.prompt_builder import build_mapping_contents


def test_prompt_supports_reviewable_hypotheses_and_exact_paths():
    prompt = build_mapping_contents(
        [{'path': '/Original/Item/POSNR', 'kind': 'element', 'count': 1}],
        [{'path': '/Converted/Line/ITM_NUMBER', 'kind': 'element'}],
        [{'path': '/Converted/Line/ITM_NUMBER'}],
        [], compact_source={'paths': ['/Original/Item/POSNR'], 'tree': {}},
    )
    assert 'DRAFT-FIRST DECISION POLICY' in prompt
    assert 'propose the BEST candidate as DIRECT even if uncertain' in prompt
    assert 'SOURCE allowlist' in prompt
    assert 'Never construct, shorten, guess, re-parent' in prompt
    assert 'no plausible supported rule exists' in prompt
    assert 'requires_review=true' in prompt
    assert 'Python alone constructs the executable FIXED(...) expression' in prompt


def test_target_segment_does_not_need_to_exist_in_source():
    prompt = build_mapping_contents([], [{'path': '/Target/Item/ID'}],
                                    [{'path': '/Target/Item/ID'}], [], compact_source={'paths': [], 'tree': {}})
    assert 'target segment names NEVER need to exist' in prompt
    assert 'target segment missing from the source is expected' in prompt.lower()


def test_uncertain_valid_direct_remains_draft_for_review():
    from scripts.mapping_validator import validate_mappings

    source = '/Source/Item/POSNR'
    target = '/Target/Item/ITM_NUMBER'
    proposals = [{
        'source_path': source, 'target_path': target,
        'rule_type': 'DIRECT', 'confidence': 45,
        'requires_review': True, 'review_priority': 'Medium',
        'reason': 'Plausible item-number correspondence but not verified',
        'review_question': 'Does POSNR identify the target item within the same delivery?',
        'fixed_value': '', 'fixed_type': '', 'condition': '',
        'lookup': '', 'loop': '',
    }]
    accepted, rejected, issues = validate_mappings(
        proposals, [{'path': source, 'repeating_ancestors': []}],
        [{'path': target, 'repeating_ancestors': []}],
    )
    assert not rejected and not issues
    assert accepted[0]['rule_type'] == 'DIRECT'
    assert accepted[0]['confidence'] == 45
    assert accepted[0]['requires_review'] is True
    assert accepted[0]['review_question']


def test_reviewable_historical_constant_still_generates_fixed_syntax():
    from scripts.mapping_validator import validate_mappings

    target = '/Target/Header/RECV_SYS'
    mapping = {
        'source_path': '', 'target_path': target,
        'rule_type': 'FIXED', 'confidence': 55,
        'requires_review': True, 'review_priority': 'Medium',
        'reason': 'Observed in historical examples; customer scope unverified',
        'review_question': 'Is this receiver value correct for the current interface?',
        'fixed_value': 'ESSERS', 'fixed_type': 'S',
        'condition': '', 'lookup': '', 'loop': '',
    }
    accepted, rejected, issues = validate_mappings([mapping], [], [{'path': target}])
    assert not rejected and not issues
    assert accepted[0]['rule_type'] == 'FIXED'
    assert accepted[0]['transformation'] == "FIXED('ESSERS',S)"
    assert accepted[0]['confidence'] == 55
    assert accepted[0]['requires_review'] is False
