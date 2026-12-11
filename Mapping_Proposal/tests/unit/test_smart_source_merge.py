"""Smart source merge: no entire customer documents or paths are dropped."""
import json
from pathlib import Path

import pytest

from scripts import pipeline
from scripts.compact_source import build_compact_source
from scripts.models import MappingSettings
from scripts.prompt_builder import build_mapping_contents
from scripts.xml_parser import parse_xml_files


def _write(folder: Path, filename: str, xml: str) -> Path:
    folder.mkdir(parents=True, exist_ok=True)
    p = folder / filename
    p.write_text(xml, encoding='utf-8')
    return p


def _flatten_paths(tree, prefix=''):
    """Derive exact source paths using only the compact tree sent to Gemini."""
    result = set()
    for key, node in tree.items():
        path = prefix + '/' + key.removesuffix('[]')
        if '$' in node:
            result.add(path)
        result.update(_flatten_paths({k: v for k, v in node.items() if k not in ('$', '#')}, path))
    return result


def test_merges_all_fields_and_preserves_associated_partner_records(tmp_path):
    files = [
        _write(tmp_path, 'a.xml', '''<Order><Partners>
            <Partner><Role>SHIP_TO</Role><ID>123</ID></Partner>
            <Partner><Role>BILL_TO</Role><ID>456</ID></Partner>
          </Partners><Items>
            <Item code="one"><SKU>A</SKU><Detail><Qty>1</Qty></Detail></Item>
            <Item code="two"><SKU>B</SKU><Detail><Qty>2</Qty></Detail></Item>
          </Items></Order>'''),
        _write(tmp_path, 'b.xml', '<Order><RareField>ONLY_HERE</RareField></Order>'),
    ]
    fields = parse_xml_files(files)
    merged = build_compact_source(files, fields)
    assert merged['files'] == 2
    assert merged['unique_paths'] == len(fields)
    assert _flatten_paths(merged['tree']) == {f['path'] for f in fields}
    assert merged['tree']['Order']['RareField']['$'] == ['ONLY_HERE']
    assert merged['tree']['Order']['Items']['Item[]']['@code']['$'] == ['one', 'two']
    assert 'Detail[]' not in merged['tree']['Order']['Items']['Item[]']
    assert merged['records']['/Order/Partners/Partner'] == [
        {'Role': 'SHIP_TO', 'ID': '123'}, {'Role': 'BILL_TO', 'ID': '456'},
    ]
    item = next(f for f in fields if f['path'].endswith('/Qty'))
    assert item['repeating_ancestors'] == ['/Order/Items/Item']
    assert 'Detail' not in str(merged['records'].keys())


def test_compact_mode_replaces_inventory_and_raw_xml_but_keeps_historical(tmp_path):
    files = [_write(tmp_path, 'a.xml', '<Order><ID>123</ID></Order>'),
             _write(tmp_path, 'b.xml', '<Order><Rare>UNIQUE</Rare></Order>')]
    fields = parse_xml_files(files)
    source_json = build_compact_source(files, fields)
    history = [{'company': 'example', 'pair_id': '1',
                'original_filename': 'o.xml', 'converted_filename': 'c.xml',
                'original_xml': '<Original><Field>HISTORICAL</Field></Original>',
                'converted_xml': '<Converted><Field>HISTORICAL</Field></Converted>'}]
    target = [{'path': '/Target/X'}]
    prompt = build_mapping_contents(fields, target, target, [], history, compact_source=source_json)
    assert 'merged_customer_source_json' in prompt
    assert '"source_inventory_all_valid_paths":' not in prompt
    assert 'ORIGINAL CUSTOMER XML FILE' not in prompt
    assert '<Order>' not in prompt
    assert 'HISTORICAL ORIGINAL' in prompt
    assert '<Original><Field>HISTORICAL</Field></Original>' in prompt
    assert 'UNIQUE' in prompt
    assert '"Rare"' in prompt
    # The compact JSON saved to disk and the JSON nested in the prompt agree.
    parsed = json.loads(prompt.split('STRUCTURED CONTEXT (JSON):\n')[1].split('\n\nNEW CUSTOMER SOURCE:')[0])
    assert parsed['merged_customer_source_json'] == source_json


def test_merging_caps_values_and_records_without_losing_field_paths(tmp_path):
    xml = '<Root><Item>' + ''.join(f'<V{i}>{"X" * 200}</V{i}>' for i in range(25)) + '</Item>'
    xml += '<Item>' + ''.join(f'<V{i}>{"Y" * 200}</V{i}>' for i in range(25)) + '</Item></Root>'
    files = [_write(tmp_path, 'oversized.xml', xml)]
    fields = parse_xml_files(files)
    compact = build_compact_source(files, fields)
    assert len(_flatten_paths(compact['tree'])) == 25
    assert len(compact['records']['/Root/Item']) == 2
    assert all(len(record) <= 12 for record in compact['records']['/Root/Item'])
    assert all(len(value) <= 100 for record in compact['records']['/Root/Item'] for value in record.values())


def test_preview_compares_identical_historical_data_and_different_source_formats(tmp_path, monkeypatch):
    source = tmp_path / 'source'
    _write(source, 'a.xml', '<Order><Item><SKU>ABC</SKU></Item></Order>')
    _write(source, 'b.xml', '<Order><Rare>new field</Rare></Order>')
    hist = tmp_path / 'historical' / 'inbound' / 'example'
    _write(hist, 'pair_Original.xml', '<Old><SKU>ABC</SKU></Old>')
    _write(hist, 'pair_Converted.xml', '<New><Code>ABC</Code></New>')
    monkeypatch.setattr(pipeline, 'HISTORICAL_DIR', tmp_path / 'historical')
    opts = dict(source_dir=source, source_samples=2, history_pairs=1, limit_targets=1)
    legacy = pipeline._prepare(MappingSettings(source_format='legacy', **opts))
    compact = pipeline._prepare(MappingSettings(source_format='compact-json', **opts))
    assert len(legacy.source_docs) == 2
    assert compact.source_docs == []
    assert compact.compact_source['unique_paths'] == len(compact.source_fields) == 2
    assert legacy.historical_docs == compact.historical_docs
    assert legacy.all_target_fields == compact.all_target_fields
    assert compact.first_request_chars != legacy.first_request_chars
    assert len(compact.historical_docs) == 1
    assert pipeline._preview(compact, MappingSettings(source_format='compact-json', **opts)).source_budget_warning is False


def test_source_format_settings_are_explicit_and_opt_in():
    assert MappingSettings().source_format == 'legacy'
    MappingSettings(source_format='compact-json').validate()
    with pytest.raises(ValueError, match='source-format'):
        MappingSettings(source_format='nonsense').validate()


@pytest.mark.parametrize('rule, unresolved_count', [('DIRECT', 0), ('BLANK', 1)])
def test_full_compact_run_writes_one_source_json_and_excel(tmp_path, monkeypatch, rule, unresolved_count):
    """Real pipeline and workbook, fake provider: no external API request."""
    from types import SimpleNamespace
    source = tmp_path / 'source'
    _write(source, 'one.xml', '<Order><OrderNumber>123</OrderNumber><Extra>new</Extra></Order>')
    hist = tmp_path / 'historical' / 'inbound' / 'example'
    _write(hist, 'pair_Original.xml', '<Old><SKU>ABC</SKU></Old>')
    _write(hist, 'pair_Converted.xml', '<New><Code>ABC</Code></New>')
    monkeypatch.setattr(pipeline, 'HISTORICAL_DIR', tmp_path / 'historical')
    monkeypatch.setattr(pipeline, 'ROOT', tmp_path)
    monkeypatch.setattr(pipeline, 'RUNS_DIR', tmp_path / 'runs')
    monkeypatch.setattr(pipeline, 'OUTPUT_DIR', tmp_path / 'output')
    monkeypatch.setattr(pipeline, 'create_provider',
                        lambda *_: SimpleNamespace(close=lambda: None))
    seen = []

    def fake_ai(source_fields, target_fields, **kwargs):
        seen.append(kwargs)
        return [{
            'source_path': '/Order/OrderNumber' if rule == 'DIRECT' else '',
            'target_path': target_fields[0]['path'],
            'rule_type': rule, 'confidence': 70, 'requires_review': True,
            'reason': 'Test only', 'review_question': 'Check meaning',
            'fixed_value': '', 'transformation': '', 'condition': '',
            'lookup': '', 'loop': '', 'review_priority': 'Medium',
        }]

    monkeypatch.setattr(pipeline, 'run_ai', fake_ai)
    result = pipeline.run_mapping(MappingSettings(
        source_dir=source, source_format='compact-json',
        source_samples=5, history_pairs=1, limit_targets=1,
    ))
    assert result.workbook_path.is_file()
    artifact = result.run_dir / 'merged_source.json'
    assert artifact.is_file()
    assert json.loads(artifact.read_text(encoding='utf-8')) == seen[0]['compact_source']
    assert seen[0]['source_documents'] == []
    assert len(seen[0]['historical_pairs']) == 1
    assert json.loads((result.run_dir / 'run_info.json').read_text())['source_format'] == 'compact-json'
    experiment = json.loads((tmp_path / 'output' / 'experiments' / f'{result.run_id}.json').read_text())
    assert experiment['placeholders'] == 0  # No target was omitted by Gemini.
    assert experiment['unresolved_mappings'] == unresolved_count  # Includes AI BLANK proposals.


def test_diverse_records_include_late_optional_email_and_its_partner_qualifier(tmp_path):
    """The fifth+ occurrence can be more informative than the first four."""
    common = ''.join(f'<Common{i}>C{i}</Common{i}>' for i in range(14))
    frequent = ''.join(
        f'<Partner><PARTNER_Q>AG</PARTNER_Q><PARTNER_ID>{i}</PARTNER_ID>{common}</Partner>'
        for i in range(5)
    )
    files = [
        _write(tmp_path, 'a.xml', '<Root>' + frequent + '</Root>'),
        _write(tmp_path, 'z.xml', '<Root><Partner><PARTNER_Q>LF</PARTNER_Q>'
               '<PARTNER_ID>last</PARTNER_ID>' + common +
               '<E_MAIL>shipping@example.test</E_MAIL></Partner></Root>'),
    ]
    inventory = parse_xml_files(files)
    merged = build_compact_source(files, inventory)
    assert _flatten_paths(merged['tree']) == {field['path'] for field in inventory}
    assert 'E_MAIL' in merged['tree']['Root']['Partner[]']
    group = merged['records']['/Root/Partner']
    assert 1 <= len(group) <= 4
    assert all(len(record) <= 12 for record in group)
    assert any(record.get('PARTNER_Q') == 'LF' and
               record.get('E_MAIL') == 'shipping@example.test' for record in group)
    # The sample does not need to include all 14 common values to retain paths.
    assert '/Root/Partner/Common13' in _flatten_paths(merged['tree'])
    assert merged['format'] == 'compact-xml-v2'


def test_diverse_records_keep_distinct_qualifier_values(tmp_path):
    files = [_write(tmp_path, 'a.xml', '<Root>' + ''.join(
        f'<Partner><Role>{role}</Role><ID>{i}</ID></Partner>'
        for i, role in enumerate(['SHIP_TO', 'SHIP_TO', 'SHIP_TO', 'SHIP_TO',
                                  'BILL_TO', 'CARRIER', 'SOLD_TO'])) + '</Root>')]
    merged = build_compact_source(files, parse_xml_files(files))
    group = merged['records']['/Root/Partner']
    assert {'SHIP_TO', 'BILL_TO', 'CARRIER', 'SOLD_TO'} <= {r['Role'] for r in group}
    assert len(group) <= 4
