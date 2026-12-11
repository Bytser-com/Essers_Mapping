"""Build and validate normalized XML paths from Excel mapping columns.

Supports both the v6/v7 3-column layout (parent path + segment name + field name)
and legacy layouts (full path, or segment path + field name), including numbered
multi-line cells (``1. ...``, ``2. ...``) used by multi-source and MANY rules.

Validation aligns with Java Runtime's ``XmlPath.parse()`` and additionally allows
well-formed XPath qualifier predicates on element segments (e.g. ``E1EDT13[QUALF=001]``).
"""
from __future__ import annotations

import re

_NUMBERED_LINE_RE = re.compile(r'^\s*(\d+)\.\s*(.+?)\s*$')
_PREDICATE_RE = re.compile(
    r'^([^\[\]]+)\[\s*(@?[^\s=\[\]]+)\s*=\s*(?:\'([^\']*)\'|"([^"]*)"|([^\s\[\]]+))\s*\]$'
)


def validate_xml_path(raw_path: str, label: str = 'XML path') -> str:
    """Validate and normalize an XML element or attribute path."""
    if not raw_path or not raw_path.strip():
        raise ValueError(f'{label} must not be blank')

    trimmed = raw_path.strip()
    without_leading = trimmed[1:] if trimmed.startswith('/') else trimmed
    if not without_leading or without_leading.endswith('/'):
        raise ValueError(f"Invalid {label} '{raw_path}'")

    parts = without_leading.split('/')
    elements: list[str] = []
    attribute: str | None = None

    for idx, raw_segment in enumerate(parts):
        segment = raw_segment.strip()
        is_last = idx == len(parts) - 1
        if not segment or segment in ('.', '..'):
            raise ValueError(f"Invalid segment in {label} '{raw_path}'")
        if segment.startswith('@'):
            if not is_last or len(segment) == 1:
                raise ValueError(f"Attribute segment must be non-empty and last in {label} '{raw_path}'")
            attr_name = _validate_qname(segment[1:], raw_path, label)
            if attr_name.split(':', 1)[-1] == 'xmlns':
                raise ValueError(f"Reserved namespace attribute 'xmlns' is not allowed in {label} '{raw_path}'")
            attribute = attr_name
        else:
            elements.append(_validate_element_segment(segment, raw_path, label))

    if not elements:
        raise ValueError(f"{label} must contain at least one element segment: '{raw_path}'")

    normalized = '/' + '/'.join(elements)
    if attribute is not None:
        normalized = f'{normalized}/@{attribute}'
    return normalized


def _validate_element_segment(segment: str, full_path: str, label: str) -> str:
    """Validate an XML element segment, with optional qualifier predicate [FIELD=VALUE]."""
    if '[' not in segment and ']' not in segment:
        return _validate_qname(segment, full_path, label)

    match = _PREDICATE_RE.fullmatch(segment)
    if not match:
        raise ValueError(f"Invalid qualifier predicate in {label} '{full_path}'")

    element_name = _validate_qname(match.group(1), full_path, label)
    pred_target = match.group(2)
    pred_name = pred_target[1:] if pred_target.startswith('@') else pred_target
    _validate_qname(pred_name, full_path, label)

    if match.group(3) is not None:
        pred_value = f"'{match.group(3)}'"
    elif match.group(4) is not None:
        pred_value = f'"{match.group(4)}"'
    else:
        pred_value = match.group(5)
    return f'{element_name}[{pred_target}={pred_value}]'


def _validate_qname(qname: str, full_path: str, label: str) -> str:
    if ':' not in qname:
        _validate_ncname(qname, full_path, label)
        return qname
    if qname.count(':') > 1:
        raise ValueError(f"Multiple colons in XML name in {label} '{full_path}'")
    prefix, local = qname.split(':', 1)
    _validate_ncname(prefix, full_path, label)
    _validate_ncname(local, full_path, label)
    return qname


def _validate_ncname(name: str, full_path: str, label: str) -> None:
    if not name:
        raise ValueError(f"Empty XML name in {label} '{full_path}'")
    if not _is_ncname_start(name[0]):
        raise ValueError(f"Invalid XML name start character '{name[0]}' in {label} '{full_path}'")
    for ch in name[1:]:
        if not _is_ncname_char(ch):
            raise ValueError(f"Illegal character '{ch}' in {label} '{full_path}'")


def _is_ncname_start(ch: str) -> bool:
    return ch == '_' or ch.isalpha()


def _is_ncname_char(ch: str) -> bool:
    return _is_ncname_start(ch) or ch.isdigit() or ch in ('-', '.')


def extract_paths(
    *,
    full: str | None = None,
    parent: str | None = None,
    segment: str | None = None,
    field: str | None = None,
    label: str = 'path',
) -> list[str]:
    """Extract and validate one or more ordered XML paths from Excel path columns.

    Supports:
    - Single path built from ``full`` OR ``(parent, segment, field)``.
    - Numbered multi-line paths (``1. ...``, ``2. ...``) in a single column or split
      across ``parent``, ``segment`` and ``field`` (a single unnumbered value in one
      column is broadcast across all numbered entries in the other columns).
    """
    if full:
        raw_paths = _parse_cell_lines(full, label)
        return [validate_xml_path(path, label) for path in raw_paths]

    components = (parent, segment, field)
    if not any(components):
        return []

    parsed_cols = [_parse_cell_lines(value, label) for value in components]
    max_count = max(len(col) for col in parsed_cols)
    if max_count == 0:
        return []

    if max_count == 1:
        joined = _join_path_parts(
            parsed_cols[0][0] if parsed_cols[0] else None,
            parsed_cols[1][0] if parsed_cols[1] else None,
            parsed_cols[2][0] if parsed_cols[2] else None,
        )
        return [validate_xml_path(joined, label)] if joined else []

    resolved_cols = _broadcast_columns(parsed_cols, max_count, label)
    paths: list[str] = []
    for idx in range(max_count):
        joined = _join_path_parts(resolved_cols[0][idx], resolved_cols[1][idx], resolved_cols[2][idx])
        if not joined:
            raise ValueError(f'Empty {label} at entry {idx + 1}')
        paths.append(validate_xml_path(joined, f'{label} #{idx + 1}'))
    return paths


def _broadcast_columns(
    parsed_cols: list[list[str]],
    max_count: int,
    label: str,
) -> list[list[str | None]]:
    resolved: list[list[str | None]] = []
    for col in parsed_cols:
        if len(col) == 0:
            resolved.append([None] * max_count)
        elif len(col) == 1:
            resolved.append([col[0]] * max_count)
        elif len(col) == max_count:
            resolved.append(list(col))
        else:
            raise ValueError(
                f'Mismatched number of lines in {label} columns ({len(col)} vs {max_count})'
            )
    return resolved


def _parse_cell_lines(value: str | None, label: str) -> list[str]:
    """Split a cell into ordered entries, validating sequential ``1.``, ``2.``, ... prefixes."""
    if not value:
        return []
    lines = [
        line.strip()
        for line in value.replace('\r\n', '\n').replace('\r', '\n').split('\n')
        if line.strip()
    ]
    if not lines:
        return []

    matches = [_NUMBERED_LINE_RE.match(line) for line in lines]
    numbered_count = sum(1 for match in matches if match is not None)
    if numbered_count == 0:
        return lines
    if numbered_count != len(lines):
        raise ValueError(f'Mixed numbered and unnumbered lines in {label}')

    indexed: dict[int, str] = {}
    for match in matches:
        assert match is not None
        num = int(match.group(1))
        content = match.group(2).strip()
        if num < 1:
            raise ValueError(f'Path numbering in {label} must start at 1 (got {num})')
        if num in indexed:
            raise ValueError(f'Duplicate path number {num} in {label}')
        if not content:
            raise ValueError(f'Empty path for entry {num} in {label}')
        indexed[num] = content

    expected = list(range(1, len(indexed) + 1))
    if sorted(indexed) != expected:
        raise ValueError(
            f'Path numbering in {label} must be sequential 1..{len(indexed)} (got {sorted(indexed)})'
        )
    return [indexed[i] for i in expected]


def _join_path_parts(parent: str | None, segment: str | None, field: str | None) -> str:
    """Join non-empty parent, segment and field parts into a single slash-delimited path."""
    pieces: list[str] = []
    for raw in (parent, segment, field):
        if raw is None:
            continue
        cleaned = raw.strip().strip('/')
        if cleaned:
            pieces.append(cleaned)
    if not pieces:
        return ''
    return '/' + '/'.join(pieces)
