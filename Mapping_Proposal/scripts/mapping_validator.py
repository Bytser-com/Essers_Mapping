"""Structural checks only. These do not verify business semantics.

All structural rules live here, so the batch-retry check in the pipeline and the
final validation can never disagree with each other.
"""
from collections import Counter
from decimal import Decimal, InvalidOperation
import json
import re

# The only rule types Gemini may use (also listed in prompt.txt).
# Only DIRECT/FIXED are generated as executable rules; BLANK means unresolved.
# Old checkpoint placeholders remain readable but are not emitted by the prompt.
RULE_TYPES = {'DIRECT', 'FIXED', 'BLANK', 'REVIEW_REQUIRED', 'NOT_MAPPED'}

# The AI returns data, not executable expressions. Only Python constructs FIXED.
INTEGER_VALUE = re.compile(r"[+-]?\d+")
FLOAT_VALUE = re.compile(r"[+-]?(?:(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][+-]?\d+)?)")
ILLEGAL_EXCEL_CHARS = re.compile(r"[\x00-\x08\x0b-\x0c\x0e-\x1f]")


def format_fixed(value: str, kind: str) -> str:
    """Format an already validated FIXED value/type, preserving string content.

    Strings are single quoted, with embedded single quotes doubled. Numeric
    literals are kept as supplied and never silently coerced or rounded.
    """
    if kind == 'S':
        if ILLEGAL_EXCEL_CHARS.search(value):
            raise ValueError('FIXED string contains invalid Excel/XML control characters')
        return "FIXED('" + value.replace("'", "''") + "',S)"
    if kind == 'I' and INTEGER_VALUE.fullmatch(value):
        return f'FIXED({value},I)'
    if kind == 'F' and FLOAT_VALUE.fullmatch(value) and len(value) <= 256:
        try:
            number = Decimal(value)
        except InvalidOperation as error:
            raise ValueError('Invalid FIXED decimal number') from error
        if not number.is_finite():
            raise ValueError('FIXED decimal number must be finite')
        # Avoid scientific notation in executable rules, because the template
        # accepts decimal literals. Bound exponents before formatting to avoid
        # potentially enormous strings (e.g. 1E+999999999).
        exponent = number.as_tuple().exponent
        if not isinstance(exponent, int) or abs(exponent) > 256 or number.adjusted() > 256:
            raise ValueError('FIXED decimal exponent outside supported range')
        normalized = format(number, 'f')
        if len(normalized) > 512:
            raise ValueError('FIXED decimal expansion too long')
        return f'FIXED({normalized},F)'
    raise ValueError('FIXED value is not valid for the selected datatype')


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


# AI fields plus the Python-owned transformation output field.
MAPPING_KEYS = (
    'source_path', 'target_path', 'rule_type', 'confidence',
    'requires_review', 'review_priority', 'reason',
    'fixed_value', 'fixed_type', 'transformation', 'condition', 'lookup', 'loop',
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
    if transformation:
        # A model response must never supply executable expressions, even for FIXED.
        problems.append(f'{rule} must have empty transformation logic (Python generates FIXED syntax)')
    fixed_value = proposal.get('fixed_value', '')
    fixed_type = _clean(proposal.get('fixed_type')).upper()
    if rule == 'FIXED':
        # Preserve string contents (including leading zeros and punctuation).
        if not isinstance(fixed_value, str) or not fixed_value.strip():
            problems.append('FIXED mapping requires a nonempty string fixed_value')
        if fixed_type not in {'S', 'I', 'F'}:
            problems.append('FIXED requires fixed_type S, I or F')
        elif isinstance(fixed_value, str) and fixed_value.strip():
            try:
                format_fixed(fixed_value, fixed_type)
            except ValueError:
                problems.append(f'FIXED value is not valid for datatype {fixed_type}')
    elif fixed_type or fixed_value not in ('', None):
        problems.append(f'{rule} must have empty fixed_value and fixed_type')
    if any(_clean(proposal.get(key)) for key in ('condition', 'lookup')):
        problems.append('Unsupported condition/lookup executable logic')
    if _clean(proposal.get('loop')) and not loop_definition(_clean(proposal['loop'])):
        problems.append('Invalid LOOP context JSON')
    return rule, problems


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


# 'Requires review' means EXTRA investigation, not the ordinary analyst approval
# every proposal already receives. Confidence alone never proves business accuracy.
EXTRA_REVIEW_BELOW = 50
HIGH_PRIORITY_BELOW = 70


def _requires_review(mapping: dict, problems: list[str], rule: str) -> bool:
    """Reserve the Excel highlight for low certainty and exceptional risks.

    Do not copy Gemini's often over-used boolean verbatim. Keep all safety
    issues in validation_issues regardless of their review-display priority.
    """
    confidence = mapping['confidence']
    priority = _clean(mapping.get('review_priority')).lower()
    return (
        rule in {'BLANK', 'NOT_MAPPED', 'REVIEW_REQUIRED'}
        or bool(mapping.get('_critical_review'))
        or bool(problems) and any(
            'parent-child' in issue.lower() or 'source path' in issue.lower()
            or 'source segment has no observed' in issue.lower()
            for issue in problems
        )
        or confidence < EXTRA_REVIEW_BELOW
        or priority == 'critical'
        or (priority == 'high' and confidence < HIGH_PRIORITY_BELOW)
    )


def _normalize_review_priority(mapping: dict, problems: list[str]) -> None:
    """Avoid an alarming priority when no extra investigation is required."""
    if not mapping['requires_review']:
        mapping['review_priority'] = 'Low'
    elif mapping['rule_type'] == 'BLANK' or problems:
        mapping['review_priority'] = 'High'
    elif _clean(mapping.get('review_priority')).lower() not in ('high', 'critical'):
        mapping['review_priority'] = 'Medium'


def _add_review_question(mapping: dict, question: str) -> None:
    """Append a concrete validator concern without replacing Gemini's question."""
    if not question:
        return
    existing = _clean(mapping.get('review_question'))
    if question not in existing:
        mapping['review_question'] = f'{existing} {question}'.strip()


def _safe_unresolved_mapping(mapping: dict, source_paths: set[str], problems: list[str]) -> None:
    """Never export an invalid source path or executable rule as a usable mapping.

    Original diagnostics are retained in validation_issues.json, but the Excel
    contains an actionable, non-executable BLANK rather than a faulty DIRECT.
    Similar field names are suggestions to an analyst, NOT automatic repairs.
    """
    target_path = _clean(mapping.get('target_path'))
    proposed = _clean(mapping.get('source_path'))
    leaf = proposed.rsplit('/', 1)[-1] if proposed else ''
    matches = sorted(path for path in source_paths if leaf and path.rsplit('/', 1)[-1] == leaf)
    preview = matches[:4]
    candidates = ', '.join(preview)
    if len(matches) > len(preview):
        candidates += f' (+{len(matches) - len(preview)} more)'

    invalid_path = any(message.startswith('Source path not found:') for message in problems)
    if invalid_path:
        reason = ('The suggested field could not be verified at the proposed XML hierarchy. '
                  'No executable mapping was selected.')
        if matches:
            reason += f' Inventory-backed candidate(s) for {leaf}: {candidates}. '
            reason += 'These are field-name matches, not verified business mappings.'
            question = (f'For target {target_path}, is one of these complete source paths '
                        f'correct, including its parent segment and occurrence context: {candidates}?')
        else:
            question = (f'Which valid source field or business rule should populate {target_path}?')
    else:
        reason = ('The proposed mapping did not satisfy the standardized rule contract. '
                  'No executable mapping was selected.')
        question = (f'Which valid inventory source field or justified FIXED value and datatype '
                    f'should populate {target_path}?')

    mapping.update({
        'source_path': '', 'rule_type': 'BLANK', 'confidence': 0,
        'requires_review': True, 'review_priority': 'High',
        'reason': reason, 'fixed_value': '', 'fixed_type': '', 'transformation': '',
        'condition': '', 'lookup': '', 'loop': '',
        'review_question': question,
        # Suppress low-level diagnostics in the reviewer-friendly Excel only.
        # The full problems remain in the JSON validation audit.
        'safe_fallback': True,
    })


def _normalize_mapping(mapping: dict, source_paths: set[str],
                       source_fields: list[dict], target_fields: list[dict]) -> list[str]:
    """Normalize field proposals and highlight unverified repetition handling."""
    rule, problems = structural_problems(mapping, source_paths)
    # Invalid source paths, illegal calculations and unsupported executable
    # fields are NEVER left in a usable DIRECT/FIXED mapping. Only malformed
    # advisory LOOP metadata can be discarded without rejecting the field rule.
    hard_problems = [issue for issue in problems if issue != 'Invalid LOOP context JSON']
    if hard_problems:
        _safe_unresolved_mapping(mapping, source_paths, hard_problems)
        rule = 'BLANK'
    elif rule in {'NOT_MAPPED', 'REVIEW_REQUIRED'}:
        # Backwards compatibility with old checkpoints, but standard v8 Excel
        # should only receive DIRECT / FIXED / BLANK.
        rule = 'BLANK'
    elif rule == 'FIXED':
        # This is the ONLY place that synthesizes executable FIXED syntax.
        mapping['fixed_type'] = _clean(mapping['fixed_type']).upper()
        mapping['transformation'] = format_fixed(mapping['fixed_value'], mapping['fixed_type'])
    source_path = _clean(mapping.get('source_path'))
    target_path = _clean(mapping.get('target_path'))
    source_field = next((f for f in source_fields if f['path'] == source_path), None)
    target_field = next((f for f in target_fields if f['path'] == target_path), None)

    loop = loop_definition(_clean(mapping.get('loop')))
    if loop:
        source_segment = loop['source_segment_path']
        target_segment = loop['target_segment_path']
        source_has_segment = any(f['path'].startswith(source_segment + '/') for f in source_fields)
        boundaries_valid = (
            source_has_segment
            and target_path.startswith(target_segment + '/')
            and (source_field is None or source_path.startswith(source_segment + '/'))
        )
        if not boundaries_valid:
            problems.append('LOOP context violates source/target parent-child boundaries')
            mapping['loop'] = ''
            _add_review_question(mapping, 'Which source and target parent segments should be associated?')
        elif source_field and source_segment not in source_field.get('repeating_ancestors', []):
            problems.append('Proposed LOOP source segment has no observed sibling repetition')
            mapping['loop'] = ''
            _add_review_question(mapping, f'Does source segment {source_segment} actually repeat?')
        else:
            # This is a question about *historical observations*, not proof that
            # the target schema cannot repeat. Keep the loop as advisory metadata.
            if target_field and target_segment not in target_field.get('repeating_ancestors', []):
                mapping['_critical_review'] = True
                problems.append('LOOP target segment not observed repeating in historical converted XML; '
                                'target cardinality remains unverified')
                _add_review_question(
                    mapping,
                    f'Can target segment {target_segment} repeat once per {source_segment} '
                    'occurrence? Verify parent-child boundaries and target cardinality.',
                )
            else:
                _add_review_question(
                    mapping,
                    f'Is the proposed LOOP {source_segment} -> {target_segment} valid '
                    'for each corresponding record? Confirm converter support.',
                )
        # LOOP is advisory and not yet executable by the converter.
        # Valid loop context is advisory; ordinary analyst approval still applies.
    elif _clean(mapping.get('loop')):
        mapping['loop'] = ''
        _add_review_question(mapping, 'What repeating source/target context was intended?')

    # DIRECT does not select one occurrence from a repeating source on its own.
    # Even a plausible name match may require a partner qualifier or condition.
    source_repeats = (source_field or {}).get('repeating_ancestors', [])
    target_repeats = (target_field or {}).get('repeating_ancestors', [])
    if rule == 'DIRECT' and source_repeats and not loop_definition(mapping.get('loop', '')):
        # Repetition alone is NOT an exceptional-review trigger. Analysts
        # already review every proposal; preserve the occurrence caveat in the
        # reason without painting high-confidence mappings as review-required.
        if not target_repeats:
            caveat = (
                f'Note: source segment {source_repeats[-1]} repeats; the '
                'correct occurrence or qualifier still needs normal analyst approval.'
            )
            current_reason = _clean(mapping.get('reason'))
            if caveat not in current_reason:
                mapping['reason'] = f'{current_reason} {caveat}'.strip()
    if rule in {'DIRECT', 'FIXED'} and target_repeats and not loop_definition(mapping.get('loop', '')):
        # Target iteration is a converter-level concern, not automatic low confidence.
        _add_review_question(
            mapping,
            f'How should repeating target segment {target_repeats[-1]} be created '
            'and matched to source records?',
        )

    mapping['target_path'] = target_path
    mapping['source_path'] = source_path
    mapping['rule_type'] = rule
    mapping['confidence'] = _normalize_confidence(mapping['confidence'], problems)
    mapping['requires_review'] = _requires_review(mapping, problems, rule)
    if not mapping['requires_review']:
        # Avoid displaying routine/obsolete review questions when the field is
        # not marked for exceptional investigation. Business reasoning remains.
        mapping['review_question'] = ''
    if mapping['requires_review'] and not _clean(mapping.get('review_question')):
        if rule in {'BLANK', 'NOT_MAPPED', 'REVIEW_REQUIRED'}:
            _add_review_question(mapping, f'Which source or business rule should populate {target_path}?')
        elif problems:
            _add_review_question(mapping, f'How should the validation issue be resolved: {problems[0]}?')
        else:
            _add_review_question(mapping, f'What uncertainty must be resolved for {target_path}?')
    _normalize_review_priority(mapping, problems)
    mapping.pop('_critical_review', None)
    mapping['validation_issues'] = problems
    return problems


def _resolve_duplicate_targets(accepted: list[dict], rejected: list[dict],
                               issues: list[dict]) -> list[dict]:
    """One safe row per target, even if the AI supplied contradictory duplicates."""
    totals = Counter(mapping['target_path'] for mapping in accepted)
    seen: set[str] = set()
    unique: list[dict] = []
    for mapping in accepted:
        target = mapping['target_path']
        if target in seen:
            rejected.append({'reason': 'Duplicate target proposal', 'proposal': mapping})
            continue
        seen.add(target)
        if totals[target] > 1:
            message = 'Multiple proposals returned for the same requested target'
            mapping.update({
                'source_path': '', 'rule_type': 'BLANK', 'confidence': 0,
                'requires_review': True, 'review_priority': 'High',
                'reason': 'Conflicting proposals need analyst selection; no executable mapping was selected.',
                'fixed_value': '', 'fixed_type': '', 'transformation': '', 'condition': '',
                'lookup': '', 'loop': '',
                'review_question': f'Which source field or rule should populate {target}?',
                'safe_fallback': True,
            })
            mapping['validation_issues'].append(message)
            issues.append({'target_path': target, 'issues': [message]})
        unique.append(mapping)
    return unique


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

    accepted = _resolve_duplicate_targets(accepted, rejected, issues)

    return accepted, rejected, issues
