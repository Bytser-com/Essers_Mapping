"""Build and validate normalized XML paths from Excel mapping columns.

Supports both the v6/v7 3-column layout (parent path + segment name + field name)
and legacy layouts (full path, or segment path + field name), including numbered
multi-line cells (``1. ...``, ``2. ...``) used by multi-source and MANY rules.

Validation aligns with Java Runtime's ``XmlPath.parse()`` and additionally allows
well-formed XPath qualifier predicates on element segments (e.g. ``E1EDT13[QUALF=001]``).
"""
from __future__ import annotations

import re

_PREDICATE_RE = re.compile(
    r"""^([^\[\]]+)\[\s*(@?[^\s=\[\]'"]+)\s*=\s*(?:'([^']*)'|"([^"]*)"|([^\s\[\]'"=]+))\s*\]$"""
)


def validate_xml_path(raw_path: str, label: str = 'XML path') -> str:
    """Validate and normalize an XML element or attribute path."""
    trimmed = (raw_path or '').strip()
    if not trimmed:
        raise ValueError(f'{label} must not be blank')

    without_leading = trimmed[1:] if trimmed.startswith('/') else trimmed
    if not without_leading or without_leading.endswith('/'):
        raise ValueError(f"Invalid {label} '{raw_path}'")

    parts = without_leading.split('/')
    elements, attribute = _parse_path_segments(parts, raw_path, label)
    if not elements:
        raise ValueError(f"{label} must contain at least one element segment: '{raw_path}'")

    normalized = '/' + '/'.join(elements)
    return f'{normalized}/@{attribute}' if attribute is not None else normalized


def _parse_path_segments(parts: list[str], raw_path: str, label: str) -> tuple[list[str], str | None]:
    elements: list[str] = []
    attribute: str | None = None
    last_idx = len(parts) - 1

    for idx, raw_segment in enumerate(parts):
        segment = raw_segment.strip()
        if not segment or segment in ('.', '..'):
            raise ValueError(f"Invalid segment in {label} '{raw_path}'")
        if segment.startswith('@'):
            attribute = _validate_attribute_segment(segment, is_last=(idx == last_idx), full_path=raw_path, label=label)
        else:
            elements.append(_validate_element_segment(segment, raw_path, label))

    return elements, attribute


def _validate_attribute_segment(segment: str, *, is_last: bool, full_path: str, label: str) -> str:
    if not is_last or len(segment) == 1:
        raise ValueError(f"Attribute segment must be non-empty and last in {label} '{full_path}'")
    attr_name = _validate_qname(segment[1:], full_path, label)
    if attr_name.split(':', 1)[-1] == 'xmlns':
        raise ValueError(f"Reserved namespace attribute 'xmlns' is not allowed in {label} '{full_path}'")
    return attr_name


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
    """Extract and validate one or more ordered XML paths from Excel path columns."""
    if full and full.strip():
        entries, _ = _parse_cell_lines(full, label)
        return [validate_xml_path(path, label) for path in entries]

    parsed_cols = [_parse_cell_lines(value, label) for value in (parent, segment, field)]
    max_count = max((len(entries) for entries, _ in parsed_cols), default=0)
    if max_count == 0:
        return []

    resolved_cols = _broadcast_columns(parsed_cols, max_count, label)
    return _join_and_validate_rows(resolved_cols, max_count, label)


def _join_and_validate_rows(
    resolved_cols: list[list[str | None]],
    max_count: int,
    label: str,
) -> list[str]:
    paths: list[str] = []
    for idx in range(max_count):
        joined = _join_path_parts(resolved_cols[0][idx], resolved_cols[1][idx], resolved_cols[2][idx])
        if not joined:
            raise ValueError(f'Empty {label} at entry {idx + 1}')
        entry_label = label if max_count == 1 else f'{label} #{idx + 1}'
        paths.append(validate_xml_path(joined, entry_label))
    return paths


def _broadcast_columns(
    parsed_cols: list[tuple[list[str], bool]],
    max_count: int,
    label: str,
) -> list[list[str | None]]:
    resolved: list[list[str | None]] = []
    for entries, is_numbered in parsed_cols:
        if len(entries) == 0:
            resolved.append([None] * max_count)
        elif len(entries) == max_count:
            resolved.append(list(entries))
        elif len(entries) == 1 and not is_numbered:
            resolved.append([entries[0]] * max_count)
        else:
            raise ValueError(
                f'Mismatched number of lines in {label} columns ({len(entries)} vs {max_count})'
            )
    return resolved


def _parse_cell_lines(value: str | None, label: str) -> tuple[list[str], bool]:
    """Split a cell into ``(entries, is_numbered)``, validating sequential ``1.``, ``2.``, ... prefixes."""
    if not value:
        return [], False
    lines = [
        line.strip()
        for line in value.replace('\r\n', '\n').replace('\r', '\n').split('\n')
        if line.strip()
    ]
    if not lines:
        return [], False

    parsed = [entry for line in lines if (entry := _parse_numbered_line(line)) is not None]
    if not parsed:
        return lines, False
    if len(parsed) != len(lines):
        raise ValueError(f'Mixed numbered and unnumbered lines in {label}')

    return _order_numbered_entries(parsed, label), True


def _parse_numbered_line(line: str) -> tuple[int, str] | None:
    """Parse a stripped line starting with ``<digits>.`` into ``(number, content)``."""
    dot_idx = line.find('.')
    if dot_idx <= 0:
        return None
    prefix = line[:dot_idx]
    if not (prefix.isascii() and prefix.isdigit()):
        return None
    return int(prefix), line[dot_idx + 1:].strip()


def _order_numbered_entries(entries: list[tuple[int, str]], label: str) -> list[str]:
    indexed: dict[int, str] = {}
    for num, content in entries:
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
    pieces = [cleaned for raw in (parent, segment, field) if raw and (cleaned := raw.strip().strip('/'))]
    return '/' + '/'.join(pieces) if pieces else ''
