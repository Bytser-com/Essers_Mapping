"""Write standardized Mapping Proposal rows without a separate LOOP worksheet.

LOOP context, when proposed, is advisory information for human review, never
an executable field rule or a separate required sheet.
"""
from __future__ import annotations

import logging
from copy import copy
from pathlib import Path

from openpyxl import load_workbook
from openpyxl.formatting.rule import FormulaRule
from openpyxl.styles import PatternFill

from .mapping_validator import loop_definition

logger = logging.getLogger(__name__)
MAX_CELL_CHARS = 32000
MAPPING_SHEET = 'Mapping Proposal'


def _text(value):
    if value is None:
        return None
    if isinstance(value, str):
        return value[:MAX_CELL_CHARS]
    return value


def _headers(sheet, header_row: int) -> list[str]:
    return [cell.value for cell in sheet[header_row] if cell.value]


def _prepare_data_rows(sheet, start_row: int) -> None:
    """Clear sample values, not formatting, validations or column widths."""
    for row in sheet.iter_rows(min_row=start_row):
        for cell in row:
            cell.value = None


def _write_records(sheet, records: list[dict], header_row: int, data_row: int) -> None:
    headers = _headers(sheet, header_row)
    for index, record in enumerate(records):
        row_no = data_row + index
        for column, header in enumerate(headers, 1):
            cell = sheet.cell(row_no, column)
            if row_no != data_row:
                base = sheet.cell(data_row, column)
                if base.has_style:
                    cell._style = copy(base._style)
                cell.alignment = copy(base.alignment)
            value = _text(record.get(header))
            if isinstance(value, str):
                # Never evaluate AI text as a spreadsheet formula.
                cell.value = value
                cell.data_type = 's'
            else:
                cell.value = value


def _parts(path: str) -> tuple[str, str, str]:
    """Split /Parent/Segment/Field into distinct template columns."""
    if not path:
        return '', '', ''
    pieces = path.strip('/').split('/')
    if len(pieces) < 2:
        return '/', pieces[0], ''
    return ('/' + '/'.join(pieces[:-2]) if len(pieces) > 2 else '/',
            pieces[-2], pieces[-1])


def _reason(mapping: dict) -> str:
    reason = str(mapping.get('reason') or '').strip()
    # Keep raw validator diagnostics in validation_issues.json. For safely
    # downgraded BLANK rows, only show actionable analyst-facing context.
    issues = [] if mapping.get('safe_fallback') else (mapping.get('validation_issues') or [])
    fragments = [reason]
    if issues:
        fragments.append('Validation: ' + '; '.join(issues))
    loop = loop_definition(mapping.get('loop', ''))
    if loop:
        fragments.append(
            'Proposed repeating segment context: '
            + loop['source_segment_path'] + ' -> ' + loop['target_segment_path']
            + '; requires analyst validation and converter support.'
        )
    if mapping.get('review_question'):
        fragments.append('Review: ' + str(mapping['review_question']))
    return ' | '.join(p for p in fragments if p)


def _mapping_records(mappings: list[dict]) -> list[dict]:
    records = []
    for index, mapping in enumerate(mappings, 1):
        sp, ss, sf = _parts(mapping.get('source_path', ''))
        tp, ts, tf = _parts(mapping['target_path'])
        rule = mapping['rule_type'].upper()
        if rule not in {'DIRECT', 'FIXED'}:
            rule = 'BLANK'  # Safe non-executable review placeholder.
        records.append({
            'Mapping ID': f'MP-{index:03d}',
            'Source parent path': sp,
            'Source segment name': ss,
            'Source field name': sf,
            'Target parent path': tp,
            'Target segment name': ts,
            'Target field name': tf,
            'Proposed rule type': rule,
            'Transformation logic': mapping.get('transformation', '') if rule == 'FIXED' else '',
            'Confidence %': mapping.get('confidence', 0),
            'Requires review': 'Yes' if mapping.get('requires_review') or mapping.get('loop') or rule == 'BLANK' else 'No',
            'Confidence reason': _reason(mapping),
            'Reviewer decision': '',
        })
    return records


def _summary_values(mappings, source_files, target_files, historical_pairs):
    return {
        'Aantal aangeleverde bestanden': len(source_files) + 2 * len(historical_pairs),
        'Aantal Historical Original-bestanden': len(historical_pairs),
        'Aantal Historical Converted-bestanden': len(historical_pairs),
        'Aantal gekoppelde Historical Reference Pairs': len(historical_pairs),
        'Aantal Runtime Original-bestanden': len(source_files),
        'Aantal Unknown or Ambiguous bestanden': 0,
        'Gekozen werkingsmodus': 'AI standardized DIRECT / FIXED proposals (human review)',
        'Aantal voorgestelde mappings': len(mappings),
        'Aantal high confidence mappings': sum(m.get('confidence', 0) >= 90 for m in mappings),
        'Aantal mappings die review vereisen': sum(bool(m.get('requires_review')) or m['rule_type'] not in {'DIRECT', 'FIXED'} for m in mappings),
        'Aantal NOT_MAPPED velden': sum(m['rule_type'] not in {'DIRECT', 'FIXED'} for m in mappings),
        'Scopebevestiging': (f'{len(source_files)} runtime XML files; '
                             f'{len(target_files)} historical converted XML files.'),
    }


def _write_summary(workbook, summary_values):
    sheet = workbook['Summary']
    for row in range(2, sheet.max_row + 1):
        key = sheet.cell(row, 1).value
        if key in summary_values:
            sheet.cell(row, 2).value = summary_values[key]


def _extend_conditional_coloring(sheet, last_data_row: int) -> None:
    """Expand the template rules beyond its sample 64 rows.

    The template's confidence (J) and review (K) rules stop at row 64.
    Openpyxl can also discard Excel-only extension formatting, so provide
    standard supported rule-type highlighting in H:I explicitly.
    """
    final = max(last_data_row, 64)
    existing = []
    for cell_range, rules in list(sheet.conditional_formatting._cf_rules.items()):
        address = str(cell_range.sqref)
        if address in {'J3:J64', 'K3:K64'}:
            existing.append((address[0], list(rules)))
            del sheet.conditional_formatting[address]
    for col, rules in existing:
        for rule in rules:
            sheet.conditional_formatting.add(f'{col}3:{col}{final}', rule)
    # Use standard formula rules rather than Excel-specific extensions.
    for value, color in [('DIRECT', 'DFF2E1'), ('FIXED', 'E3EDFC'),
                         ('BLANK', 'FCE8D5')]:
        sheet.conditional_formatting.add(
            f'H3:I{final}',
            FormulaRule(formula=[f'$H3="{value}"'],
                        fill=PatternFill(fill_type='solid', fgColor=color)),
        )


def export_excel(mappings, source_inventory, source_files, target_files,
                 output_path: str | Path, template_path: str | Path,
                 historical_pairs=None, selected_historical_examples=None,
                 verified_historical_evidence=None):
    """Populate only sheets supported by the standardized mapping template."""
    del source_inventory, selected_historical_examples, verified_historical_evidence
    historical_pairs = historical_pairs or []
    output_path, template_path = Path(output_path), Path(template_path)
    if not template_path.is_file():
        raise FileNotFoundError(f'Excel template not found: {template_path}')
    workbook = load_workbook(template_path)
    required = {MAPPING_SHEET, 'Rule Types', 'Summary'}
    if missing := required - set(workbook.sheetnames):
        raise ValueError(f'Standardized Excel template missing sheets: {sorted(missing)}')
    sheet = workbook[MAPPING_SHEET]
    _prepare_data_rows(sheet, 3)
    _write_records(sheet, _mapping_records(mappings), 2, 3)
    _extend_conditional_coloring(sheet, 2 + len(mappings))
    # The template's Rule Types sheet is a reference guide, never cleared.
    _write_summary(workbook, _summary_values(mappings, source_files, target_files,
                                             historical_pairs))
    output_path.parent.mkdir(parents=True, exist_ok=True)
    try:
        workbook.save(output_path)
    except PermissionError:
        output_path = output_path.with_name(output_path.stem + '_new.xlsx')
        workbook.save(output_path)
        logger.warning('Workbook was locked; saved to: %s', output_path)
    return output_path
