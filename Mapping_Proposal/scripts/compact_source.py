"""Loss-bounded compact JSON representation of many customer XML documents.

This is not a copy of every XML record. All observed field paths remain in the
structure; a small diverse set of *associated* records illustrates optional
fields and qualifier-dependent relationships. No business mapping is inferred.
"""
from __future__ import annotations

from collections import Counter, defaultdict
from pathlib import Path
import xml.etree.ElementTree as ET

from defusedxml import ElementTree as SafeET
from defusedxml.common import DefusedXmlException

from .xml_parser import _local, _repeated_siblings


VALUES_PER_FIELD = 3
RECORDS_PER_SEGMENT = 4
MAX_SEGMENTS_WITH_RECORDS = 32
FIELDS_PER_RECORD = 12
# Read more keys per candidate than we send: a late optional field such as
# E_MAIL must be eligible even when 12 common fields precede it in the XML.
MAX_FIELDS_TO_INSPECT = 80
VALUE_CHARS = 100


def sibling_repetition_paths(xml_files: list[Path]) -> set[str]:
    """Union of segment paths repeated as siblings in at least one XML file."""
    result: set[str] = set()
    for file in sorted(map(Path, xml_files)):
        try:
            root = SafeET.parse(file).getroot()
        except (ET.ParseError, DefusedXmlException) as error:
            raise ValueError(f'Invalid XML file {file}: {error}') from error
        _repeated_siblings(root, f'/{_local(root.tag)}', result)
    return result


def _record_example(node: ET.Element) -> dict[str, str]:
    """A bounded candidate containing values from ONE segment occurrence.

    Nested repeated children are not collapsed into this parent record: doing
    so could falsely pair different child occurrences. Their paths and values
    remain in the tree, and their own record groups can be sampled separately.
    """
    values: dict[str, str] = {}

    def collect(element: ET.Element, prefix: str = '') -> None:
        if len(values) >= MAX_FIELDS_TO_INSPECT:
            return
        for name, value in element.attrib.items():
            if len(values) >= MAX_FIELDS_TO_INSPECT:
                return
            if str(value).strip():
                values.setdefault(f'{prefix}@{_local(name)}', str(value).strip()[:VALUE_CHARS])
        if not len(element) and (element.text or '').strip():
            values.setdefault(prefix.rstrip('/') or '$', element.text.strip()[:VALUE_CHARS])
        child_counts = Counter(_local(child.tag) for child in element)
        for child in element:
            if len(values) >= MAX_FIELDS_TO_INSPECT:
                break
            if child_counts[_local(child.tag)] > 1:
                continue
            collect(child, f'{prefix}{_local(child.tag)}/')

    collect(node)
    return values


def _is_qualifier(key: str) -> bool:
    """Only structural selectors, never business conclusions about a value."""
    name = key.rsplit('/', 1)[-1].lstrip('@').upper()
    return (name in {'PARTNER_Q', 'QUALF', 'QUALIFIER', 'ROLE', 'PARTNER_ROLE',
                     'TDID', 'TYPE', 'PARTNER_TYPE', 'CATEGORY'}
            or name.endswith(('_QUAL', '_ROLE', '_TYPE')))


def _record_set_score(records: list[dict[str, str]], rarity: dict[str, int]) -> tuple[int, int]:
    """Prefer optional-key coverage first, different qualifier values second."""
    all_keys = set().union(*(record.keys() for record in records)) if records else set()
    coverage = sum(rarity.get(key, 1) for key in all_keys)
    selectors = {
        (key, value)
        for record in records
        for key, value in record.items()
        if _is_qualifier(key)
    }
    return coverage, len(selectors)


def _keep_diverse_record(records: list[dict[str, str]], candidate: dict[str, str],
                         rarity: dict[str, int]) -> None:
    """Online bounded diversity sampling; rare records may appear in the last XML.

    At most four records are retained per segment, regardless of the total
    number of XMLs or repeating segment occurrences. Replacements only happen
    when they improve field coverage or qualifier diversity.
    """
    if not candidate or candidate in records:
        return
    if len(records) < RECORDS_PER_SEGMENT:
        records.append(candidate)
        return
    baseline = _record_set_score(records, rarity)
    best_score = baseline
    replace_at = None
    for index in range(len(records)):
        alternative = records[:index] + [candidate] + records[index + 1:]
        score = _record_set_score(alternative, rarity)
        if score > best_score:
            best_score = score
            replace_at = index
    if replace_at is not None:
        records[replace_at] = candidate


def _trim_record(record: dict[str, str], others: list[dict[str, str]],
                 rarity: dict[str, int]) -> dict[str, str]:
    """Retain associated qualifiers and rare/optional fields within the cap."""
    if len(record) <= FIELDS_PER_RECORD:
        return record
    other_keys = Counter(key for other in others if other is not record for key in other)
    original_order = {key: i for i, key in enumerate(record)}
    chosen = sorted(
        record,
        key=lambda key: (
            -int(_is_qualifier(key)),
            -int(other_keys[key] == 0),
            -rarity.get(key, 1),
            original_order[key],
        ),
    )[:FIELDS_PER_RECORD]
    # Use original XML field order in the emitted record for readability.
    selected = set(chosen)
    return {key: value for key, value in record.items() if key in selected}


def build_compact_source(xml_files: list[Path], source_fields: list[dict]) -> dict:
    """Merge every source field into one short JSON tree with diverse records.

    Syntax: `Segment[]` repeats as siblings; `@name` is an XML attribute;
    `$` has sampled field values; `#` = [files_present, occurrences].
    `records` contains bounded associated field examples, NOT mapping rules.
    `paths` is the authoritative flat allowlist, so the model need not
    reconstruct and accidentally truncate hierarchy from nested keys.
    Removing `[]` from a tree path yields an exact source-inventory path.
    """
    files = sorted(map(Path, xml_files))
    repeated = sibling_repetition_paths(files)
    tree: dict = {}
    counts = {field['path']: int(field.get('count', 0)) for field in source_fields}
    for field in sorted(source_fields, key=lambda entry: (entry['path'], entry.get('kind', ''))):
        parts = field['path'].lstrip('/').split('/')
        if not parts or any(not part for part in parts):
            raise ValueError(f'Invalid field path: {field["path"]!r}')
        current = tree
        parent = ''
        for part in parts:
            parent = f'{parent}/{part}'
            key = f'{part}[]' if parent in repeated else part
            current = current.setdefault(key, {})
        current['$'] = [str(value)[:VALUE_CHARS] for value in field.get('examples', [])[:VALUES_PER_FIELD]]
        current['#'] = [len(field.get('files', [])), int(field.get('count', 0))]

    # Keep samples only for a bounded set of repeat segments; every source
    # path remains in the tree even when its segment has no record examples.
    record_segments = set(sorted(repeated, key=lambda p: (p.count('/'), p))[:MAX_SEGMENTS_WITH_RECORDS])
    records: dict[str, list[dict[str, str]]] = defaultdict(list)
    rarity_by_segment: dict[str, dict[str, int]] = {}
    for segment in record_segments:
        segment_fields = {
            path.removeprefix(segment + '/'): count
            for path, count in counts.items() if path.startswith(segment + '/')
        }
        highest = max(segment_fields.values(), default=0)
        rarity_by_segment[segment] = {
            key: 1 + (2 if count and count < highest else 0)
            for key, count in segment_fields.items()
        }

    if record_segments:
        def collect_repeated(node: ET.Element, parent: str = '') -> None:
            path = f'{parent}/{_local(node.tag)}'
            if path in record_segments:
                _keep_diverse_record(records[path], _record_example(node),
                                     rarity_by_segment[path])
            for child in node:
                collect_repeated(child, path)

        # All files are considered, not just the first file(s). No early stop
        # when four records have already been selected.
        for file in files:
            try:
                root = SafeET.parse(file).getroot()
            except (ET.ParseError, DefusedXmlException) as error:
                raise ValueError(f'Invalid XML file {file}: {error}') from error
            collect_repeated(root)

    compact_records = {
        path: [_trim_record(record, group, rarity_by_segment[path]) for record in group]
        for path, group in sorted(records.items()) if group
    }
    return {
        'format': 'compact-xml-v2',
        'files': len(files),
        'unique_paths': len(source_fields),
        'paths': sorted({field['path'] for field in source_fields}),
        'tree': tree,
        'records': compact_records,
        'record_groups_omitted': len(repeated - record_segments),
    }
