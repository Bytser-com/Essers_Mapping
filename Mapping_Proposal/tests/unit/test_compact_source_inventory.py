"""Token engineering: all customer fields survive when raw XML samples are disabled."""

import pytest

from scripts import pipeline
from scripts.models import MappingSettings
from scripts.prompt_builder import build_mapping_contents


def test_compact_mode_includes_all_source_paths_and_repeat_metadata(tmp_path, monkeypatch):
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

    prepared = pipeline._prepare(MappingSettings(
        source_dir=source, source_samples=0, history_pairs=1, limit_targets=1
    ))
    assert prepared.source_docs == []
    paths = {f['path'] for f in prepared.source_fields}
    assert paths == {'/Order/Items/Item/SKU', '/Order/Customer/ID'}
    repeated = next(f for f in prepared.source_fields if f['path'].endswith('/SKU'))
    assert repeated['repeating_ancestors'] == ['/Order/Items/Item']
    prompt = build_mapping_contents(prepared.source_fields, prepared.target_fields,
                                    prepared.all_target_fields, prepared.source_docs, prepared.historical_docs)
    assert '/Order/Items/Item/SKU' in prompt
    assert '/Order/Customer/ID' in prompt
    assert 'compact inventory mode' in prompt.lower()
    assert 'ORIGINAL CUSTOMER XML FILE' not in prompt
    assert 'HISTORICAL ORIGINAL' in prompt
    assert prepared.first_request_chars == len(prompt)


def test_raw_customer_xml_still_available_in_original_mode(tmp_path):
    from scripts.xml_parser import select_raw_examples
    file = tmp_path / 'example.xml'
    file.write_text('<Customer><Name>raw</Name></Customer>')
    source_docs = select_raw_examples([file], 1)
    prompt = build_mapping_contents([], [{'path': '/Target/X'}],
                                    [{'path': '/Target/X'}], source_docs, [])
    assert 'ORIGINAL CUSTOMER XML FILE: example.xml' in prompt
    assert '<Customer><Name>raw</Name></Customer>' in prompt


def test_zero_is_valid_but_negative_source_samples_is_not():
    MappingSettings(source_samples=0).validate()
    with pytest.raises(ValueError):
        MappingSettings(source_samples=-1).validate()
