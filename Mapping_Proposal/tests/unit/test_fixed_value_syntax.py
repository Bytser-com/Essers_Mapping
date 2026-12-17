"""Gemini decides the value/type; only deterministic Python creates FIXED syntax."""
import json
from pathlib import Path

import pytest
from openpyxl import load_workbook

from scripts.config import ROOT
from scripts.excel_generator import export_excel
from scripts.mapping_validator import format_fixed, validate_mappings
from scripts.prompt_builder import build_mapping_contents

TARGET = '/Target/Header/RECV_SYS'


def proposal(value='', kind='', rule='FIXED', **overrides):
    row = {
        'source_path': '', 'target_path': TARGET, 'rule_type': rule,
        'confidence': 90, 'requires_review': False, 'review_priority': 'Low',
        'reason': 'Verified interface constant', 'fixed_value': value,
        'fixed_type': kind, 'condition': '', 'lookup': '', 'loop': '',
        'review_question': '',
    }
    row.update(overrides)
    return row


@pytest.mark.parametrize(('value', 'kind', 'expected'), [
    ('ESSERS', 'S', "FIXED('ESSERS',S)"),
    ('000010', 'S', "FIXED('000010',S)"),
    ("O'Hare, Inc", 'S', "FIXED('O''Hare, Inc',S)"),
    ('(EU), West', 'S', "FIXED('(EU), West',S)"),
    ('1', 'S', "FIXED('1',S)"),
    ('370', 'I', 'FIXED(370,I)'),
    ('-12', 'I', 'FIXED(-12,I)'),
    ('7.5', 'F', 'FIXED(7.5,F)'),
    ('0', 'F', 'FIXED(0,F)'),
    ('0.0000000000000000E+00', 'F', 'FIXED(0.0000000000000000,F)'),
    ('1.2e+3', 'F', 'FIXED(1200,F)'),
    ('-5E-3', 'F', 'FIXED(-0.005,F)'),
])
def test_python_generates_typed_fixed_expressions(value, kind, expected):
    accepted, rejected, issues = validate_mappings(
        [proposal(value, kind)], [], [{'path': TARGET}])
    assert not rejected and not issues
    assert accepted[0]['rule_type'] == 'FIXED'
    assert accepted[0]['transformation'] == expected
    assert accepted[0]['fixed_value'] == value


@pytest.mark.parametrize(('value', 'kind'), [
    ('', 'S'), ('', ''), ('ESSERS', ''), ('abc', 'I'), ('7.5', 'I'),
    ('1e999999', 'F'), ('NaN', 'F'), ('Infinity', 'F'), ('200', 'BOOLEAN'), ('\x00bad', 'S'),
])
def test_invalid_fixed_type_or_value_is_safe_blank(value, kind):
    accepted, rejected, issues = validate_mappings(
        [proposal(value, kind)], [], [{'path': TARGET}])
    assert not rejected and issues
    row = accepted[0]
    assert row['rule_type'] == 'BLANK'
    assert row['transformation'] == ''
    assert row['fixed_value'] == ''
    assert row['fixed_type'] == ''
    assert row['requires_review'] is False  # Gemini supplied False; Python keeps it.
    assert row['review_question']


def test_ai_written_expression_is_not_accepted_even_when_correct():
    accepted, rejected, issues = validate_mappings(
        [proposal('ESSERS', 'S', transformation="FIXED('ESSERS',S)")],
        [], [{'path': TARGET}])
    assert not rejected and issues
    assert accepted[0]['rule_type'] == 'BLANK'
    assert accepted[0]['transformation'] == ''


def test_non_fixed_mappings_must_not_include_fixed_data():
    source = '/Source/ID'
    accepted, _, issues = validate_mappings(
        [proposal('ESSERS', 'S', rule='DIRECT', source_path=source)],
        [{'path': source}], [{'path': TARGET}])
    assert issues and accepted[0]['rule_type'] == 'BLANK'


def test_schema_excludes_transformations_and_requires_fixed_type():
    schema = json.loads((ROOT / 'mapping_schema.json').read_text(encoding='utf-8'))
    item = schema['properties']['mappings']['items']
    assert 'transformation' not in item['properties']
    assert 'fixed_type' in item['required']
    assert set(item['properties']['fixed_type']['enum']) == {'', 'S', 'I', 'F'}


def test_prompt_defers_executable_syntax_to_python():
    prompt = build_mapping_contents([], [{'path': TARGET}], [{'path': TARGET}], [], compact_source={'paths': [], 'tree': {}})
    assert 'Python alone constructs the executable FIXED(...) expression' in prompt
    assert 'NEVER a transformation' in prompt


def test_fixed_generation_survives_excel_export(tmp_path):
    accepted, _, issues = validate_mappings(
        [proposal("O'Hare, Inc", 'S')], [], [{'path': TARGET}])
    assert not issues
    path = tmp_path / 'mapping_package.xlsx'
    export_excel(accepted, [], [], [], path, ROOT / 'templates/mapping_template.xlsx')
    wb = load_workbook(path)
    try:
        ws = wb['Mapping Proposal']
        assert ws['H3'].value == 'FIXED'
        assert ws['I3'].value == "FIXED('O''Hare, Inc',S)"
    finally:
        wb.close()


def test_unambiguous_type_syntax_is_consistent():
    assert format_fixed('000010', 'S') == "FIXED('000010',S)"
    with pytest.raises(ValueError):
        format_fixed('not-a-number', 'I')
