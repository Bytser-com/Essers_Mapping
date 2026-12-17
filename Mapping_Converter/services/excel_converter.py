"""Parse an Excel mapping proposal into a Java Runtime-compatible v3.0 JSON mapping package.

Supports the standardized v6/v7 Excel template ('Mapping Proposal' sheet, headers on row 2
with Parent path / Segment name / Field name, Proposed rule type and Transformation logic),
while preserving fallback support for legacy source/target path layouts.
"""
from __future__ import annotations

import io
import zipfile
from pathlib import Path
from typing import Any, BinaryIO

import openpyxl

from scripts.errors import MappingConversionError, RowValidationError
from scripts.file_type import has_zip_magic
from scripts.mapping_expressions import ConstantExpression, FieldExpression
from scripts.models import MappingEntry, MappingPackage
from services.path_builder import extract_paths
from services.rule_parser import normalize_rule_type, parse_mapping_rule

MAX_FILE_BYTES = 5 * 1024 * 1024
MAX_UNCOMPRESSED_BYTES = 25 * 1024 * 1024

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
    stream = _open_validated_stream(file_source)
    try:
        workbook = openpyxl.load_workbook(stream, data_only=True, read_only=True)
    except MappingConversionError:
        raise
    except Exception as exc:
        raise MappingConversionError('Failed to parse Excel workbook: invalid or corrupted .xlsx file') from exc
    try:
        sheet = _select_mapping_sheet(workbook)
        sheet.reset_dimensions()
        rows = list(sheet.iter_rows(values_only=True))
        header_row = _find_header_row(rows)
        header_values = rows[header_row - 1] if header_row - 1 < len(rows) else ()
        columns = _column_mapping(_get_column_indices(header_values))
        _validate_required_columns(columns)
        mappings = _read_mapping_rows(rows, header_row, columns)
        return MappingPackage(schema_version='3.0', mappings=mappings)
    finally:
        workbook.close()


def convert_excel_to_json_file(excel_path: str | Path, output_json_path: str | Path) -> MappingPackage:
    """Convert an Excel proposal file to JSON and save it locally."""
    package = parse_mapping_excel(excel_path)
    output_path = Path(output_json_path)
    output_path.parent.mkdir(parents=True, exist_ok=True)
    output_path.write_text(package.model_dump_json(indent=2), encoding='utf-8')
    return package


def _open_validated_stream(file_source: str | Path | bytes | BinaryIO) -> io.BytesIO:
    """Read workbook bytes and enforce size and zip-bomb limits before opening with openpyxl."""
    if isinstance(file_source, (str, Path)):
        raw = Path(file_source).read_bytes()
    elif isinstance(file_source, bytes):
        raw = file_source
    else:
        raw = file_source.read()

    if not raw or len(raw) > MAX_FILE_BYTES:
        raise MappingConversionError('Excel file is empty or exceeds the 5 MB limit')

    if not has_zip_magic(raw):
        raise MappingConversionError('Failed to parse Excel workbook: invalid or corrupted .xlsx file')

    stream = io.BytesIO(raw)
    try:
        with zipfile.ZipFile(stream) as archive:
            if sum(info.file_size for info in archive.infolist()) > MAX_UNCOMPRESSED_BYTES:
                raise MappingConversionError('Workbook exceeds the decompressed size limit')
            names = {name.lower() for name in archive.namelist()}
            if 'xl/workbook.xml' not in names and not any(name.startswith('xl/') for name in names):
                raise MappingConversionError('Failed to parse Excel workbook: invalid or corrupted .xlsx file')
    except zipfile.BadZipFile as exc:
        raise MappingConversionError('Failed to parse Excel workbook: invalid or corrupted .xlsx file') from exc

    stream.seek(0)
    return stream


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


def _find_header_row(rows: list[tuple[Any, ...]]) -> int:
    """Locate the 1-based row containing the column headers (row 2 in the standard template)."""
    for row_idx, row_values in enumerate(rows[:5], start=1):
        normalized = [_normalize_header(val) for val in row_values]
        if any(marker in value for value in normalized for marker in _HEADER_MARKERS):
            return row_idx
    return 2


def _get_column_indices(header_values: tuple[Any, ...]) -> dict[str, int]:
    """Index normalized column headers by their 0-based tuple index."""
    return {
        _normalize_header(val): idx
        for idx, val in enumerate(header_values)
        if val is not None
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


def _is_standardized_layout(columns: dict[str, int | None]) -> bool:
    return columns['source_parent'] is not None or columns['target_parent'] is not None


def _validate_required_columns(columns: dict[str, int | None]) -> None:
    has_target = any(
        columns[key] is not None
        for key in ('target_full', 'target_parent', 'target_segment_name', 'target_segment_path', 'target_field')
    )
    if not has_target:
        raise MappingConversionError('Worksheet is missing required target path columns')
    if _is_standardized_layout(columns) and columns['rule_type'] is None:
        raise MappingConversionError("Worksheet is missing required 'Proposed rule type' column")


def _get_cell_text(row_values: tuple[Any, ...], col: int | None) -> str | None:
    """Read a trimmed, non-empty cell value from a row tuple."""
    if col is None or col >= len(row_values):
        return None
    value = row_values[col]
    text = str(value).strip() if value is not None else ''
    return text or None


def _is_row_empty(row_values: tuple[Any, ...], columns: dict[str, int | None]) -> bool:
    return all(_get_cell_text(row_values, col) is None for col in columns.values() if col is not None)


def _extract_side_paths(
    row_values: tuple[Any, ...],
    columns: dict[str, int | None],
    side: str,
) -> list[str]:
    """Extract ordered XML paths for either 'source' or 'target' columns."""
    parent_val = _get_cell_text(row_values, columns[f'{side}_parent'])
    seg_name_val = _get_cell_text(row_values, columns[f'{side}_segment_name'])
    field_val = _get_cell_text(row_values, columns[f'{side}_field'])

    if columns[f'{side}_parent'] is not None:
        return extract_paths(
            parent=parent_val,
            segment=seg_name_val,
            field=field_val,
            label=f'{side} path',
        )

    full_val = _get_cell_text(row_values, columns[f'{side}_full'])
    seg_path_val = _get_cell_text(row_values, columns[f'{side}_segment_path'])
    return extract_paths(
        full=full_val,
        parent=seg_path_val,
        segment=seg_name_val if seg_path_val is None else None,
        field=field_val,
        label=f'{side} path',
    )


def _read_mapping_rows(
    rows: list[tuple[Any, ...]],
    header_row: int,
    columns: dict[str, int | None],
) -> list[MappingEntry]:
    """Convert all non-empty rows, collecting every validation failure before raising."""
    mappings: list[MappingEntry] = []
    errors: list[RowValidationError] = []
    standardized = _is_standardized_layout(columns)

    for row_num, row_values in enumerate(rows[header_row:], start=header_row + 1):
        if _is_row_empty(row_values, columns):
            continue

        mapping_id = _get_cell_text(row_values, columns['mapping_id'])
        try:
            entry = (
                _parse_standardized_row(row_values, columns)
                if standardized
                else _parse_legacy_row(row_values, columns)
            )
            if entry is not None:
                mappings.append(entry)
        except ValueError as exc:
            errors.append(RowValidationError(row=row_num, mapping_id=mapping_id, message=str(exc)))

    if errors:
        raise MappingConversionError('Invalid mapping rules in Excel proposal', errors)
    if standardized and not mappings:
        raise MappingConversionError('Excel proposal contains no executable mapping rules')
    return mappings


def _parse_standardized_row(
    row_values: tuple[Any, ...],
    columns: dict[str, int | None],
) -> MappingEntry | None:
    """Parse a row from a v6/v7 workbook with a Proposed rule type column."""
    raw_rule_type = _get_cell_text(row_values, columns['rule_type'])
    transformation_logic = _get_cell_text(row_values, columns['transformation_logic'])

    canonical = normalize_rule_type(raw_rule_type)
    if canonical == 'BLANK':
        parse_mapping_rule(raw_rule_type, transformation_logic, [], [])
        return None

    source_paths = _extract_side_paths(row_values, columns, 'source')
    target_paths = _extract_side_paths(row_values, columns, 'target')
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
    row_values: tuple[Any, ...],
    columns: dict[str, int | None],
) -> MappingEntry | None:
    """Fallback parser for legacy Excel layouts without a Proposed rule type column."""
    target_paths = _extract_side_paths(row_values, columns, 'target')
    if not target_paths:
        return None
    source_paths = _extract_side_paths(row_values, columns, 'source')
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
