"""Parse an Excel mapping proposal into a Java Runtime-compatible v3.0 JSON mapping package.

Supports the standardized v6/v7 Excel template ('Mapping Proposal' sheet, headers on row 2
with Parent path / Segment name / Field name, Proposed rule type and Transformation logic),
while preserving fallback support for legacy source/target path layouts.
"""
from __future__ import annotations

import io
from pathlib import Path
from typing import Any, BinaryIO

import openpyxl

from scripts.errors import MappingConversionError, RowValidationError
from scripts.mapping_expressions import ConstantExpression, FieldExpression
from scripts.models import MappingEntry, MappingPackage
from services.path_builder import extract_paths
from services.rule_parser import normalize_rule_type, parse_mapping_rule

_HEADER_MARKERS = (
    'sourceparentpath',
    'targetparentpath',
    'proposedruletype',
    'sourcefullpath',
    'sourcepath',
    'targetfield',
)


def parse_mapping_excel(file_source: str | Path | bytes | BinaryIO) -> MappingPackage:
    """Read an Excel mapping proposal and convert all mapping rules to schema v3.0.

    Args:
        file_source: File path, raw bytes, or readable binary stream.

    Returns:
        MappingPackage (schema_version='3.0') containing all normalized MappingEntry items.

    Raises:
        MappingConversionError: If required columns are missing or any mapping row is invalid.
    """
    if isinstance(file_source, bytes):
        file_source = io.BytesIO(file_source)

    workbook = openpyxl.load_workbook(file_source, data_only=True, read_only=False)
    try:
        sheet = _select_mapping_sheet(workbook)
        header_row = _find_header_row(sheet)
        columns = _column_mapping(_get_column_indices(sheet, header_row))
        _validate_required_columns(columns)
        return MappingPackage(schema_version='3.0', mappings=_read_mapping_rows(sheet, header_row, columns))
    finally:
        workbook.close()


def convert_excel_to_json_file(excel_path: str | Path, output_json_path: str | Path) -> MappingPackage:
    """Convert an Excel proposal file to JSON and save it locally."""
    package = parse_mapping_excel(excel_path)
    output_path = Path(output_json_path)
    output_path.parent.mkdir(parents=True, exist_ok=True)
    output_path.write_text(package.model_dump_json(indent=2), encoding='utf-8')
    return package


def _normalize_header(value: Any) -> str:
    """Normalize header text for case- and whitespace-insensitive matching."""
    if value is None:
        return ''
    return str(value).strip().lower().replace(' ', '').replace('_', '')


def _select_mapping_sheet(workbook: openpyxl.Workbook) -> Any:
    """Select the worksheet containing the mapping proposal."""
    for name in workbook.sheetnames:
        if name.strip().lower() == 'mapping proposal':
            return workbook[name]

    for name in workbook.sheetnames:
        lower = name.strip().lower()
        if 'mapping' in lower or 'proposal' in lower:
            return workbook[name]

    sheet = workbook.active
    if sheet is None:
        raise MappingConversionError('Workbook contains no readable worksheets')
    return sheet


def _find_header_row(sheet: Any) -> int:
    """Locate the row containing the column headers (row 2 in the standard template)."""
    for row in range(1, min(6, sheet.max_row + 1)):
        values = [_normalize_header(sheet.cell(row, col).value) for col in range(1, sheet.max_column + 1)]
        if any(marker in value for value in values for marker in _HEADER_MARKERS):
            return row
    return 2


def _get_column_indices(sheet: Any, header_row: int) -> dict[str, int]:
    """Index normalized column headers by their worksheet column."""
    return {
        _normalize_header(sheet.cell(header_row, col).value): col
        for col in range(1, sheet.max_column + 1)
        if sheet.cell(header_row, col).value is not None
    }


def _find_column(col_indices: dict[str, int], *candidates: str) -> int | None:
    """Find a column by trying multiple header names."""
    for candidate in candidates:
        column = col_indices.get(_normalize_header(candidate))
        if column is not None:
            return column
    return None


def _column_mapping(col_indices: dict[str, int]) -> dict[str, int | None]:
    """Resolve v6/v7 and legacy source, target and rule column positions."""
    return {
        'mapping_id': _find_column(col_indices, 'Mapping ID'),
        'source_full': _find_column(col_indices, 'Source full path', 'Source path'),
        'source_parent': _find_column(col_indices, 'Source parent path'),
        'source_segment_name': _find_column(col_indices, 'Source segment name'),
        'source_segment_path': _find_column(col_indices, 'Source segment path'),
        'source_field': _find_column(col_indices, 'Source field name', 'Source field'),
        'target_full': _find_column(col_indices, 'Target full path', 'Target path'),
        'target_parent': _find_column(col_indices, 'Target parent path'),
        'target_segment_name': _find_column(col_indices, 'Target segment name'),
        'target_segment_path': _find_column(col_indices, 'Target segment path', 'Target segment'),
        'target_field': _find_column(col_indices, 'Target field name', 'Target field'),
        'rule_type': _find_column(col_indices, 'Proposed rule type', 'Rule type'),
        'transformation_logic': _find_column(col_indices, 'Transformation logic'),
    }


def _validate_required_columns(columns: dict[str, int | None]) -> None:
    has_target = any(
        columns[key] is not None
        for key in ('target_full', 'target_parent', 'target_segment_name', 'target_segment_path', 'target_field')
    )
    if not has_target:
        raise MappingConversionError('Worksheet is missing required target path columns')


def _get_cell_text(sheet: Any, row: int, col: int | None) -> str | None:
    """Read a trimmed, non-empty cell value."""
    if col is None:
        return None
    value = sheet.cell(row, col).value
    text = str(value).strip() if value is not None else ''
    return text or None


def _is_row_empty(sheet: Any, row: int, columns: dict[str, int | None]) -> bool:
    return all(_get_cell_text(sheet, row, col) is None for col in columns.values() if col is not None)


def _extract_side_paths(
    sheet: Any,
    row: int,
    columns: dict[str, int | None],
    side: str,
) -> list[str]:
    """Extract ordered XML paths for either 'source' or 'target' columns."""
    parent_val = _get_cell_text(sheet, row, columns[f'{side}_parent'])
    seg_name_val = _get_cell_text(sheet, row, columns[f'{side}_segment_name'])
    field_val = _get_cell_text(sheet, row, columns[f'{side}_field'])

    # Prefer the v6/v7 3-column layout when present in the worksheet.
    if columns[f'{side}_parent'] is not None:
        return extract_paths(
            parent=parent_val,
            segment=seg_name_val,
            field=field_val,
            label=f'{side} path',
        )

    # Legacy layout fallback: full path, or segment path + field name.
    full_val = _get_cell_text(sheet, row, columns[f'{side}_full'])
    seg_path_val = _get_cell_text(sheet, row, columns[f'{side}_segment_path'])
    return extract_paths(
        full=full_val,
        parent=seg_path_val,
        segment=seg_name_val if seg_path_val is None else None,
        field=field_val,
        label=f'{side} path',
    )


def _read_mapping_rows(
    sheet: Any,
    header_row: int,
    columns: dict[str, int | None],
) -> list[MappingEntry]:
    """Convert all non-empty rows, collecting every validation failure before raising."""
    mappings: list[MappingEntry] = []
    errors: list[RowValidationError] = []
    is_standardized_layout = columns['source_parent'] is not None or columns['target_parent'] is not None

    for row in range(header_row + 1, sheet.max_row + 1):
        if _is_row_empty(sheet, row, columns):
            continue

        mapping_id = _get_cell_text(sheet, row, columns['mapping_id'])
        try:
            entry = (
                _parse_standardized_row(sheet, row, columns)
                if is_standardized_layout
                else _parse_legacy_row(sheet, row, columns)
            )
            if entry is not None:
                mappings.append(entry)
        except ValueError as exc:
            errors.append(RowValidationError(row=row, mapping_id=mapping_id, message=str(exc)))

    if errors:
        raise MappingConversionError('Invalid mapping rules in Excel proposal', errors)
    return mappings


def _parse_standardized_row(
    sheet: Any,
    row: int,
    columns: dict[str, int | None],
) -> MappingEntry | None:
    """Parse a row from a v6/v7 workbook with a Proposed rule type column."""
    raw_rule_type = _get_cell_text(sheet, row, columns['rule_type'])
    transformation_logic = _get_cell_text(sheet, row, columns['transformation_logic'])

    canonical = normalize_rule_type(raw_rule_type)
    if canonical == 'BLANK':
        # Validate BLANK logic early so ignored rows with empty/partial paths do not fail.
        parse_mapping_rule(raw_rule_type, transformation_logic, [], [])
        return None

    source_paths = _extract_side_paths(sheet, row, columns, 'source')
    target_paths = _extract_side_paths(sheet, row, columns, 'target')
    parsed = parse_mapping_rule(raw_rule_type, transformation_logic, source_paths, target_paths)
    if parsed is None:
        return None

    if len(target_paths) > 1:
        return MappingEntry(
            mapping_type=parsed.mapping_type,
            target_paths=target_paths,
            data_type=parsed.data_type,
            expression=parsed.expression,
        )
    return MappingEntry(
        mapping_type=parsed.mapping_type,
        target_path=target_paths[0],
        data_type=parsed.data_type,
        expression=parsed.expression,
    )


def _parse_legacy_row(
    sheet: Any,
    row: int,
    columns: dict[str, int | None],
) -> MappingEntry | None:
    """Fallback parser for legacy Excel layouts without a Proposed rule type column."""
    target_paths = _extract_side_paths(sheet, row, columns, 'target')
    if not target_paths:
        return None
    source_paths = _extract_side_paths(sheet, row, columns, 'source')
    if source_paths:
        return MappingEntry(
            mapping_type='1:1',
            target_path=target_paths[0],
            data_type='S',
            expression=FieldExpression(path=source_paths[0]),
        )
    return MappingEntry(
        mapping_type='0:1',
        target_path=target_paths[0],
        data_type='S',
        expression=ConstantExpression(value='', data_type='S'),
    )
