"""IT2627T06: AI rule restrictions, XML repeats and v8 workbook output."""
import json
from pathlib import Path

from openpyxl import load_workbook

from scripts.excel_generator import export_excel
from scripts.mapping_validator import structural_problems, validate_mappings
from scripts.xml_parser import parse_xml_files


def _mapping(source='', target='/Target/Line/Value', rule='DIRECT', **changes):
    value = {
        'source_path': source, 'target_path': target, 'rule_type': rule,
        'confidence': 90, 'requires_review': False, 'review_priority': 'Medium',
        'reason': 'Example', 'fixed_value': '', 'fixed_type': '',
        'transformation': '', 'condition': '', 'lookup': '', 'loop': '',
        'review_question': '',
    }
    value.update(changes)
    return value


def test_direct_requires_source_and_empty_calculation():
    valid = _mapping('/Source/Item/Value')
    assert structural_problems(valid, {'/Source/Item/Value'})[1] == []
    invalid = _mapping('/Source/Item/Value', transformation='FORM($1)')
    assert any('DIRECT must have empty transformation logic' in error for error in structural_problems(invalid, {'/Source/Item/Value'})[1])


def test_fixed_requires_literal_and_type_not_ai_expression():
    valid = _mapping(rule='FIXED', fixed_value='BE', fixed_type='S')
    assert structural_problems(valid, set())[1] == []
    invalid = _mapping(rule='FIXED', source='/Source/Item/Value', fixed_value='BE',
                       fixed_type='S', transformation="FIXED('BE',S)")
    assert structural_problems(invalid, {'/Source/Item/Value'})[1]


def test_unsupported_rule_type_is_not_accepted_as_executable():
    invalid = _mapping('/Source/Item/Value', rule='CONCAT')
    rule, errors = structural_problems(invalid, {'/Source/Item/Value'})
    assert rule == 'BLANK'
    assert any('Unknown rule type' in error for error in errors)


def test_blank_is_review_required():
    accepted, rejected, issues = validate_mappings(
        [_mapping(rule='BLANK', requires_review=False)], [],
        [{'path': '/Target/Line/Value'}],
    )
    assert not rejected and not issues
    assert accepted[0]['requires_review'] is True


def test_repeated_ancestors_only_detect_within_one_file(tmp_path):
    first = tmp_path / 'a.xml'
    second = tmp_path / 'b.xml'
    first.write_text('<Source><Item><Value>1</Value></Item><Item><Value>2</Value></Item></Source>')
    second.write_text('<Source><Other><Value>3</Value></Other></Source>')
    fields = parse_xml_files([first, second])
    matching = next(field for field in fields if field['path'] == '/Source/Item/Value')
    assert matching['repeating_ancestors'] == ['/Source/Item']
    other = next(field for field in fields if field['path'] == '/Source/Other/Value')
    assert other['repeating_ancestors'] == []


def test_loop_context_must_respect_source_and_target_boundaries():
    sources = [{'path': '/Source/Item/Value', 'repeating_ancestors': ['/Source/Item']}]
    targets = [{'path': '/Target/Line/Value', 'repeating_ancestors': ['/Target/Line']}]
    loop = json.dumps({'source_segment_path': '/Source/Item', 'target_segment_path': '/Target/Line'})
    accepted, rejected, issues = validate_mappings(
        [_mapping('/Source/Item/Value', loop=loop)], sources, targets)
    assert not rejected and not issues
    assert accepted[0]['requires_review'] is True
    wrong_loop = json.dumps({'source_segment_path': '/Source/Other', 'target_segment_path': '/Target/Line'})
    _, _, issues = validate_mappings([_mapping('/Source/Item/Value', loop=wrong_loop)], sources, targets)
    assert issues and any('parent-child' in i for i in issues[0]['issues'])


def test_export_uses_v8_split_columns_without_loop_sheet(tmp_path):
    template = Path(__file__).resolve().parents[2] / 'templates' / 'mapping_template.xlsx'
    # The approved template intentionally has no separate Loop Definitions tab.
    edited_template = tmp_path / 'without_loop_definitions.xlsx'
    workbook = load_workbook(template)
    if 'Loop Definitions' in workbook.sheetnames:
        del workbook['Loop Definitions']
    workbook.save(edited_template)
    workbook.close()

    source = '/Source/Item/Value'
    target = '/Target/Line/Value'
    loop = json.dumps({'source_segment_path': '/Source/Item', 'target_segment_path': '/Target/Line'})
    proposals = [_mapping(source, target, loop=loop, requires_review=True),
                 _mapping(rule='FIXED', target='/Target/Line/Flag',
                          fixed_value='BE', fixed_type='S', loop=loop)]
    output = tmp_path / 'proposal.xlsx'
    accepted, _, _ = validate_mappings(proposals,
        [{'path': source, 'repeating_ancestors': ['/Source/Item']}],
        [{'path': target}, {'path': '/Target/Line/Flag'}])
    export_excel(accepted, [], [], [], output, edited_template)
    workbook = load_workbook(output)
    assert 'Loop Definitions' not in workbook.sheetnames
    assert {'Mapping Proposal', 'Rule Types', 'Summary'} <= set(workbook.sheetnames)
    sheet = workbook['Mapping Proposal']
    assert [sheet.cell(3, c).value for c in (2, 3, 4)] == ['/Source', 'Item', 'Value']
    assert [sheet.cell(3, c).value for c in (5, 6, 7)] == ['/Target', 'Line', 'Value']
    assert sheet.cell(3, 8).value == 'DIRECT'
    assert sheet.cell(3, 9).value is None
    assert sheet.cell(3, 11).value == 'Yes'
    assert 'Proposed repeating segment context' in sheet.cell(3, 12).value
    assert sheet.cell(4, 8).value == 'FIXED'
    assert sheet.cell(4, 9).value == "FIXED('BE',S)"
    assert workbook['Rule Types']['A3'].value == 'DIRECT'
    workbook.close()


def test_schema_matches_v8_without_evidence_or_risk():
    from scripts.config import ROOT
    schema = json.loads((ROOT / 'mapping_schema.json').read_text(encoding='utf-8'))
    item = schema['properties']['mappings']['items']
    assert 'evidence' not in item['properties']
    assert 'risk_category' not in item['properties']
    assert 'evidence' not in item['required']
    assert 'risk_category' not in item['required']
    assert item['properties']['confidence']['minimum'] == 0
    assert item['properties']['confidence']['maximum'] == 100
    assert 'fixed_type' in item['required']
    assert item['properties']['fixed_type']['enum'] == ['', 'S', 'I', 'F']
    assert 'transformation' not in item['properties']


def test_validator_does_not_restore_removed_v8_fields():
    proposal = _mapping('/Source/Item/Value', evidence='old', risk_category='HIGH')
    accepted, rejected, issues = validate_mappings([proposal],
        [{'path': '/Source/Item/Value'}], [{'path': '/Target/Line/Value'}])
    assert not rejected and not issues
    assert 'risk_category' not in accepted[0]
    assert 'evidence' not in accepted[0]


def test_direct_from_repeated_source_requires_specific_occurrence_question():
    source = '/Source/Partner/CITY1'
    target = '/Target/Header/CITY'
    accepted, rejected, issues = validate_mappings(
        [_mapping(source, target, confidence=95)],
        [{'path': source, 'repeating_ancestors': ['/Source/Partner']}],
        [{'path': target, 'repeating_ancestors': []}],
    )
    assert not rejected and not issues
    assert accepted[0]['requires_review'] is True
    assert 'Which occurrence of repeating source segment /Source/Partner' in accepted[0]['review_question']
    assert 'qualifier or selection rule' in accepted[0]['review_question']


def test_loop_target_not_seen_repeating_is_unverified_not_impossible():
    source = '/Source/Partner/CITY1'
    target = '/Target/Address/CITY'
    loop = json.dumps({'source_segment_path': '/Source/Partner',
                       'target_segment_path': '/Target/Address'})
    accepted, rejected, issues = validate_mappings(
        [_mapping(source, target, loop=loop)],
        [{'path': source, 'repeating_ancestors': ['/Source/Partner']}],
        [{'path': target, 'repeating_ancestors': []}],
    )
    assert not rejected
    assert len(issues) == 1
    assert 'not observed repeating' in issues[0]['issues'][0]
    assert 'cardinality remains unverified' in issues[0]['issues'][0]
    assert accepted[0]['loop'] == loop  # Advisory context is not silently discarded.
    assert accepted[0]['requires_review'] is True
    assert 'Can target segment /Target/Address repeat' in accepted[0]['review_question']
    assert 'parent-child' in accepted[0]['review_question']


def test_review_question_is_added_when_ai_only_sets_review_flag():
    accepted, rejected, issues = validate_mappings(
        [_mapping('/Source/ID', requires_review=True, review_question='')],
        [{'path': '/Source/ID'}], [{'path': '/Target/Line/Value'}],
    )
    assert not rejected and not issues
    assert accepted[0]['requires_review'] is True
    assert 'uncertainty must be resolved' in accepted[0]['review_question']
