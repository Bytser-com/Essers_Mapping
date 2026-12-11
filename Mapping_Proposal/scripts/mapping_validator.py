"""Structural checks only. These do not verify business semantics.

All structural rules live here, so the batch-retry check in the pipeline and the
final validation can never disagree with each other.
"""
from collections import Counter
import json
import re

# The only rule types Gemini may use (also listed in prompt.txt).
# Only DIRECT/FIXED are generated as executable rules; BLANK means unresolved.
# Old checkpoint placeholders remain readable but are not emitted by the prompt.
RULE_TYPES = {'DIRECT', 'FIXED', 'BLANK', 'REVIEW_REQUIRED', 'NOT_MAPPED'}

FIXED_EXPRESSION = re.compile(
    r"^FIXED\((?:'(?:[^']|'')*',S|[+-]?\d+,I|[+-]?(?:\d+\.\d+|\d+),F)\)$"
)


def loop_definition(value: str) -> dict[str, str] | None:
    """Parse the non-executable LOOP description embedded in a field proposal."""
    if not value:
        return None
    try:
        data = json.loads(value)
    except (TypeError, ValueError):
        return None
    if not isinstance(data, dict) or set(data) != {'source_segment_path', 'target_segment_path'}:
        return None
    if not all(isinstance(v, str) and v.startswith('/') and v == v.strip()
               for v in data.values()):
        return None
    return data


# The 13 fields of a v8 proposal, in the order of the Gemini response schema.
MAPPING_KEYS = (
    'source_path', 'target_path', 'rule_type', 'confidence',
    'requires_review', 'review_priority', 'reason',
    'fixed_value', 'transformation', 'condition', 'lookup', 'loop',
    'review_question',
)


def _clean(value) -> str:
    # None becomes '' (instead of the text 'None'); surrounding spaces are removed.
    return str(value if value is not None else '').strip()


def structural_problems(proposal: dict, source_paths: set[str]) -> tuple[str, list[str]]:
    """Reject non-standard AI rules and any executable logic on DIRECT."""
    source_path = _clean(proposal.get('source_path'))
    rule = _clean(proposal.get('rule_type')).upper()
    problems = []
    if rule not in RULE_TYPES:
        problems.append(f'Unknown rule type: {rule}')
        rule = 'BLANK'
    if source_path and source_path not in source_paths:
        problems.append(f'Source path not found: {source_path}')
    if not source_path and rule == 'DIRECT':
        problems.append('DIRECT proposal has no source path')
    if rule in {'FIXED', 'BLANK', 'NOT_MAPPED'} and source_path:
        problems.append(f'{rule} must have an empty source path')
    transformation = _clean(proposal.get('transformation'))
    if rule in {'DIRECT', 'BLANK', 'REVIEW_REQUIRED', 'NOT_MAPPED'} and transformation:
        problems.append(f'{rule} must have empty transformation logic')
    if rule == 'FIXED':
        if not _clean(proposal.get('fixed_value')):
            problems.append('FIXED mapping has no fixed value')
        if not FIXED_EXPRESSION.fullmatch(transformation):
            problems.append('FIXED requires a typed FIXED(value,type) expression')
    if any(_clean(proposal.get(key)) for key in ('condition', 'lookup')):
        problems.append('Unsupported condition/lookup executable logic')
    if rule == 'DIRECT' and _clean(proposal.get('fixed_value')):
        problems.append('DIRECT must not define a fixed value')
    if _clean(proposal.get('loop')) and not loop_definition(_clean(proposal['loop'])):
        problems.append('Invalid LOOP context JSON')
    return rule, problems


def find_proposals_needing_retry(proposals: list, batch: list[dict], source_paths: set[str]) -> list[dict]:
    """Target fields of this batch that Gemini omitted, duplicated, or answered invalidly."""
    retry = []
    for field in batch:
        path = field['path']
        choices = [p for p in proposals if isinstance(p, dict) and p.get('target_path') == path]
        # Exactly one proposal per target is expected: 0 = omitted, 2+ = duplicated.
        if len(choices) != 1:
            retry.append(field)
            continue
        _, problems = structural_problems(choices[0], source_paths)
        if problems:
            retry.append(field)
    return retry



def _normalize_confidence(value, problems: list[str]) -> int:
    """Convert confidence to an integer between 0 and 100."""
    try:
        confidence = int(float(value))
    except (ValueError, TypeError):
        confidence = 0
        problems.append('Invalid confidence value')

    if not 0 <= confidence <= 100:
        confidence = max(0, min(100, confidence))
        problems.append('Confidence outside 0–100')

    return confidence


def _requires_review(value, problems: list[str], rule: str) -> bool:
    """Determine whether the proposal requires human review."""
    return (
        value is True
        or str(value).lower() in {'true', 'yes', '1'}
        or bool(problems)
        or rule in {'BLANK', 'NOT_MAPPED', 'REVIEW_REQUIRED'}
    )


def _normalize_review_priority(mapping: dict, problems: list[str]) -> None:
    """Assign review priority when a proposal requires review."""
    if (
        mapping['requires_review']
        and str(mapping['review_priority']).lower() not in ('high', 'critical')
    ):
        mapping['review_priority'] = (
            'High' if problems else (mapping['review_priority'] or 'Medium')
        )


def _normalize_mapping(mapping: dict, source_paths: set[str],
                       source_fields: list[dict], target_fields: list[dict]) -> list[str]:
    """Normalize mapping fields and return structural validation issues."""
    rule, problems = structural_problems(mapping, source_paths)

    loop = loop_definition(_clean(mapping.get('loop')))
    if loop:
        initial_problem_count = len(problems)
        source_segment = loop['source_segment_path']
        target_segment = loop['target_segment_path']
        source_field = next((f for f in source_fields if f['path'] == _clean(mapping.get('source_path'))), None)
        target_field = next((f for f in target_fields if f['path'] == _clean(mapping.get('target_path'))), None)
        source_has_segment = any(f['path'].startswith(source_segment + '/') for f in source_fields)
        if (not source_has_segment or not _clean(mapping.get('target_path')).startswith(target_segment + '/')
                or (source_field is not None and not source_field['path'].startswith(source_segment + '/'))):
            problems.append('LOOP context violates source/target parent-child boundaries')
        if source_field and source_segment not in source_field.get('repeating_ancestors', []):
            problems.append('LOOP source segment has no observed repetition')
        if target_field and target_segment not in target_field.get('repeating_ancestors', []):
            problems.append('LOOP target segment has no observed repetition')
        # Invalid contexts must never be exported as real LOOP definitions.
        if len(problems) > initial_problem_count:
            mapping['loop'] = ''
        # LOOP execution is a separate converter concern; require expert approval.
        mapping['requires_review'] = True
    elif _clean(mapping.get('loop')):
        mapping['loop'] = ''
        mapping['requires_review'] = True

    target_field = next((f for f in target_fields if f['path'] == _clean(mapping.get('target_path'))), None)
    if (rule in {'DIRECT', 'FIXED'} and target_field
            and target_field.get('repeating_ancestors') and not loop_definition(mapping.get('loop', ''))):
        # A field copy does not itself construct repeated target records.
        mapping['requires_review'] = True

    mapping['target_path'] = _clean(mapping['target_path'])
    mapping['source_path'] = _clean(mapping['source_path'])
    mapping['rule_type'] = rule
    mapping['confidence'] = _normalize_confidence(
        mapping['confidence'], problems
    )
    mapping['requires_review'] = _requires_review(
        mapping['requires_review'], problems, rule
    )

    _normalize_review_priority(mapping, problems)

    mapping['validation_issues'] = problems
    return problems


def _flag_duplicate_targets(accepted: list[dict]) -> None:
    """Flag repeated target paths for human review."""
    counts = Counter(mapping['target_path'] for mapping in accepted)

    for mapping in accepted:
        if counts[mapping['target_path']] > 1:
            message = 'Multiple proposals for same target; verify conditions/priority'
            mapping['validation_issues'].append(message)
            mapping['requires_review'] = True



def validate_mappings(proposals: list, source_fields: list, target_fields: list):
    """Validate and normalize proposals without checking business semantics."""
    source_paths = {item['path'] for item in source_fields}
    target_paths = {item['path'] for item in target_fields}

    accepted, rejected, issues = [], [], []

    for index, original in enumerate(proposals, start=1):
        if not isinstance(original, dict):
            rejected.append({
                'index': index,
                'reason': 'Not an object',
                'proposal': original,
            })
            continue

        # Copy only the known keys; ignore extra fields from Gemini.
        mapping = {key: original.get(key, '') for key in MAPPING_KEYS}
        target_path = _clean(mapping['target_path'])

        if target_path not in target_paths:
            rejected.append({
                'index': index,
                'reason': 'Unknown target path',
                'proposal': original,
            })
            continue

        problems = _normalize_mapping(mapping, source_paths, source_fields, target_fields)
        accepted.append(mapping)

        if problems:
            issues.append({
                'index': index,
                'target_path': target_path,
                'issues': problems,
            })

    _flag_duplicate_targets(accepted)

    return accepted, rejected, issues
