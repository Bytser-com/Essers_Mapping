"""Customer source XMLs are always merged into an exhaustive compact JSON."""

import pytest

from scripts import pipeline
from scripts.models import MappingSettings
from scripts.prompt_builder import build_mapping_contents


def test_compact_source_includes_all_paths_and_repeat_metadata(tmp_path, monkeypatch):
    source = tmp_path / 'source'
    source.mkdir()
    (source / 'a.xml').write_text(
        '<Order><Items><Item><SKU>A</SKU></Item><Item><SKU>B</SKU></Item></Items></Order>'
    )
    (source / 'b.xml').write_text('<Order><Customer><ID>123</ID></Customer></Order>')
    historical = tmp_path / 'historical' / 'inbound' / 'company'
    historical.mkdir(parents=True)
    (historical / 'Example_Original.xml').write_text('<Previous><Value>old</Value></Previous>')
    (historical / 'Example_Converted.xml').write_text('<Target><Field>old</Field></Target>')
    monkeypatch.setattr(pipeline, 'HISTORICAL_DIR', tmp_path / 'historical')

    settings = MappingSettings(source_dir=source, history_pairs=1)
    prepared = pipeline._prepare(settings)
    paths = {f['path'] for f in prepared.source_fields}
    assert paths == {'/Order/Items/Item/SKU', '/Order/Customer/ID'}
    assert set(prepared.compact_source['paths']) == paths
    repeated = next(f for f in prepared.source_fields if f['path'].endswith('/SKU'))
    assert repeated['repeating_ancestors'] == ['/Order/Items/Item']
    assert len(prepared.batches) == 1
    assert len(prepared.batches[0]) == len(prepared.all_target_fields)

    prompt = build_mapping_contents(prepared.source_fields, prepared.target_fields,
                                    prepared.all_target_fields, prepared.historical_docs,
                                    compact_source=prepared.compact_source)
    assert '/Order/Items/Item/SKU' in prompt
    assert '/Order/Customer/ID' in prompt
    assert 'merged_customer_source_json' in prompt
    assert 'ORIGINAL CUSTOMER XML FILE' not in prompt
    assert 'HISTORICAL ORIGINAL' in prompt
    assert prepared.first_request_chars == len(prompt)


def test_source_mode_cannot_be_selected_by_cli():
    from main import build_parser
    parser = build_parser()
    assert '--source-format' not in parser._option_string_actions
    assert '--source-samples' not in parser._option_string_actions
    assert '--max-source-chars' not in parser._option_string_actions
    assert parser.parse_args([]).batch_size == 0
    assert parser.parse_args([]).limit_targets == 0
    assert MappingSettings().batch_size == 0
    assert MappingSettings().limit_targets == 0


def test_developer_batch_size_still_supported():
    MappingSettings(batch_size=10, limit_targets=10).validate()
    MappingSettings(batch_size=0, limit_targets=0).validate()
    with pytest.raises(ValueError):
        MappingSettings(batch_size=-1).validate()
