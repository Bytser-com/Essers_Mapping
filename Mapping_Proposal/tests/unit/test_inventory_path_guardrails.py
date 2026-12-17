"""One-call source-path allowlist enforcement and safe local fallback."""
from pathlib import Path
from types import SimpleNamespace

from openpyxl import load_workbook

from scripts import pipeline
from scripts.compact_source import build_compact_source
from scripts.excel_generator import export_excel
from scripts.mapping_validator import validate_mappings
from scripts.prompt_builder import build_mapping_contents
from scripts.xml_parser import parse_xml_files


def _mapping(source, target='/Target/LOADINGGRP', **overrides):
    row = {
        'source_path': source, 'target_path': target, 'rule_type': 'DIRECT',
        'confidence': 95, 'requires_review': False, 'review_priority': 'Low',
        'reason': 'Assumed match', 'fixed_value': '', 'fixed_type': '', 'transformation': '',
        'condition': '', 'lookup': '', 'loop': '', 'review_question': '',
    }
    row.update(overrides)
    return row


def test_model_gets_exact_full_source_paths_in_compact_json(tmp_path):
    file = tmp_path / 'source.xml'
    file.write_text('<DELVRY03><IDOC><E1EDL20><E1EDL24><LADGR>A</LADGR>'
                    '</E1EDL24></E1EDL20></IDOC></DELVRY03>')
    source_fields = parse_xml_files([file])
    compact = build_compact_source([file], source_fields)
    exact = '/DELVRY03/IDOC/E1EDL20/E1EDL24/LADGR'
    assert compact['paths'] == [exact]
    prompt = build_mapping_contents(source_fields, [{'path': '/Target/LOADINGGRP'}],
                                    [{'path': '/Target/LOADINGGRP'}], [],
                                    compact_source=compact)
    assert exact in prompt
    assert 'COPY a complete string from `paths` verbatim' in prompt
    assert 'Never rebuild a source_path from tree keys' in prompt


def test_invalid_parent_is_non_executable_blank_and_candidate_is_advisory():
    exact = '/DELVRY03/IDOC/E1EDL20/E1EDL24/LADGR'
    incorrect = '/DELVRY03/IDOC/E1EDL20/LADGR'
    accepted, rejected, issues = validate_mappings(
        [_mapping(incorrect)], [{'path': exact}], [{'path': '/Target/LOADINGGRP'}])
    assert not rejected
    assert len(issues) == 1
    assert incorrect in issues[0]['issues'][0]
    [row] = accepted
    assert row['rule_type'] == 'BLANK'
    assert row['source_path'] == ''
    assert row['confidence'] == 0
    assert row['requires_review'] is True
    assert row['review_priority'] == 'Low'
    assert row['transformation'] == ''
    assert exact in row['reason']
    assert exact in row['review_question']
    assert 'not verified business mappings' in row['reason']
    assert row['safe_fallback'] is True


def test_field_name_with_multiple_candidates_does_not_get_auto_repaired():
    candidates = ['/Root/Item/TRAGR', '/Root/Partner/TRAGR']
    accepted, rejected, issues = validate_mappings(
        [_mapping('/Root/TRAGR')], [{'path': s} for s in candidates],
        [{'path': '/Target/LOADINGGRP'}])
    [row] = accepted
    assert not rejected and issues
    assert row['source_path'] == ''
    assert row['rule_type'] == 'BLANK'
    assert all(candidate in row['review_question'] for candidate in candidates)


def test_bad_fixed_expression_is_downgraded_without_executable_text():
    accepted, rejected, issues = validate_mappings(
        [_mapping('', rule_type='FIXED', fixed_value='A', fixed_type='S', transformation='FORM(1)')],
        [], [{'path': '/Target/LOADINGGRP'}])
    assert not rejected and issues
    [row] = accepted
    assert (row['rule_type'], row['transformation'], row['fixed_value']) == ('BLANK', '', '')
    assert row['requires_review'] is True


def test_duplicate_target_is_one_blank_review_row():
    sources = [{'path': '/Source/A'}, {'path': '/Source/B'}]
    proposals = [_mapping('/Source/A'), _mapping('/Source/B')]
    accepted, rejected, issues = validate_mappings(proposals, sources,
                                                    [{'path': '/Target/LOADINGGRP'}])
    assert len(accepted) == 1
    assert accepted[0]['rule_type'] == 'BLANK'
    assert accepted[0]['requires_review'] is True
    assert accepted[0]['source_path'] == ''
    assert len(rejected) == 1
    assert any('Multiple proposals' in str(issue) for issue in issues)


def test_review_workbook_shows_safe_blank_not_raw_invalid_path(tmp_path):
    incorrect = '/Source/WrongParent/LADGR'
    source_fields = [{'path': '/Source/Item/LADGR'}]
    accepted, _, issues = validate_mappings([_mapping(incorrect)], source_fields,
                                             [{'path': '/Target/LOADINGGRP'}])
    assert issues
    template = Path(__file__).resolve().parents[2] / 'templates/mapping_template.xlsx'
    dest = tmp_path / 'mapping.xlsx'
    export_excel(accepted, source_fields, [], [], dest, template)
    book = load_workbook(dest)
    row = book['Mapping Proposal']
    assert row['B3'].value is None and row['C3'].value is None
    assert row['D3'].value is None
    assert row['H3'].value == 'BLANK'
    assert row['I3'].value is None
    assert row['K3'].value == 'Yes'
    assert '/Source/Item/LADGR' in row['L3'].value
    assert incorrect not in row['L3'].value
    book.close()


def test_invalid_mapping_makes_no_extra_ai_request(monkeypatch):
    calls = []
    input_data = SimpleNamespace(source_fields=[{'path': '/Source/Item/LADGR'}],
                                 all_target_fields=[{'path': '/Target/LOADINGGRP'}],
                                 source_docs=[], historical_docs=[], compact_source={})
    def fake_ai(*args, **kwargs):
        calls.append(kwargs)
        return [_mapping('/Source/LADGR')]
    monkeypatch.setattr(pipeline, 'run_ai', fake_ai)
    adapter = SimpleNamespace()
    result = pipeline._map_batch(input_data, [{'path': '/Target/LOADINGGRP'}],
                                 'gemini', 'test-model', SimpleNamespace(event=lambda e: None), adapter)
    assert len(calls) == 1
    accepted, _, issues = validate_mappings(result, input_data.source_fields,
                                             input_data.all_target_fields)
    assert issues and accepted[0]['rule_type'] == 'BLANK'


def test_prompt_separates_target_schema_from_source_path_allowlist():
    source_fields = [{'path': '/Original/Item/POSNR', 'kind': 'element',
                      'count': 1, 'files': ['original.xml'], 'examples': ['10']}]
    target_fields = [{'path': '/Converted/ItemLine/ITM_NUMBER', 'kind': 'element'}]
    compact = {'format': 'compact-xml-v2', 'files': 1,
               'unique_paths': 1, 'paths': ['/Original/Item/POSNR'],
               'tree': {'Original': {'Item': {'POSNR': {'$': ['10'], '#': [1, 1]}}}},
               'records': {}, 'record_groups_omitted': 0}
    prompt = build_mapping_contents(source_fields, target_fields, target_fields,
                                    [], compact_source=compact)
    assert 'target field or segment names need NOT appear anywhere in the source files' in prompt
    assert 'target segment names NEVER need to exist' in prompt
    assert 'CONVERSION between different customers/interfaces' in prompt
    assert 'A target segment absent from the source is expected' in prompt
    assert '/Original/Item/POSNR' in prompt
    assert '/Converted/ItemLine/ITM_NUMBER' in prompt
    assert 'copying ONE FULL path exactly' in prompt
