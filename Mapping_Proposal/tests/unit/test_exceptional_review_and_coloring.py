"""Draft-first review flag and full workbook conditional formatting."""

from pathlib import Path

from openpyxl import load_workbook
from scripts.excel_generator import export_excel
from scripts.mapping_validator import validate_mappings
from scripts.config import ROOT


def _mapping(confidence=90, priority='Medium', ai_review=True, source='/Source/Field'):
    return {
        'source_path': source, 'target_path': '/Target/Field',
        'rule_type': 'DIRECT', 'confidence': confidence,
        'requires_review': ai_review, 'review_priority': priority,
        'reason': 'Candidate from source inventory', 'review_question': '',
        'fixed_value': '', 'fixed_type': '', 'loop': '', 'lookup': '', 'condition': '',
    }


def _validate(mapping, source_repeats=None, target_repeats=None):
    return validate_mappings([mapping],
        [{'path': '/Source/Field', 'repeating_ancestors': source_repeats or []}],
        [{'path': '/Target/Field', 'repeating_ancestors': target_repeats or []}])[0][0]


def test_90_percent_confidence_does_not_inherit_ordinary_ai_review_flag():
    mapping = _validate(_mapping(confidence=90, ai_review=True))
    assert mapping['requires_review'] is False
    assert mapping['review_question'] == ''


def test_very_low_confidence_is_exceptional_review():
    mapping = _validate(_mapping(confidence=35, ai_review=False))
    assert mapping['requires_review'] is True
    assert mapping['review_question']


def test_critical_priority_is_exceptional_even_with_high_confidence():
    mapping = _validate(_mapping(confidence=95, priority='Critical', ai_review=False))
    assert mapping['requires_review'] is True


def test_repeated_source_into_singleton_keeps_caveat_without_extra_flag():
    mapping = _validate(_mapping(confidence=95, ai_review=False),
                        source_repeats=['/Source'])
    assert mapping['requires_review'] is False
    assert mapping['review_question'] == ''
    assert 'correct occurrence or qualifier' in mapping['reason']


def test_high_confidence_corresponding_repetitions_do_not_force_extra_review():
    mapping = _validate(_mapping(confidence=90, ai_review=True),
                        source_repeats=['/Source'], target_repeats=['/Target'])
    assert mapping['requires_review'] is False


def test_excel_colors_extend_beyond_64_rows(tmp_path):
    template = ROOT / 'templates' / 'mapping_template.xlsx'
    row = _validate(_mapping(confidence=90, ai_review=False))
    rows = [dict(row, target_path=f'/Target/Field{i}') for i in range(157)]
    out = tmp_path / 'mapped.xlsx'
    export_excel(rows, [], [], [], out, template)
    book = load_workbook(out)
    sheet = book['Mapping Proposal']
    cf = {str(k.sqref) for k in sheet.conditional_formatting._cf_rules}
    assert 'J3:J159' in cf
    assert 'K3:K159' in cf
    assert 'H3:I159' in cf
    assert sheet['H159'].value == 'DIRECT'
    assert sheet['K159'].value == 'No'
    book.close()
