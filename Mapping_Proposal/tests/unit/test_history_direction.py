"""The upload direction determines the historical dataset used by AI."""

import pytest

from scripts import pipeline
from scripts.errors import InputDataError
from scripts.models import MappingSettings
from services.proposal_runner import generate_proposal
from services.proposals import ProposalStore


def _pair(root, direction, company, value):
    folder = root / direction / company
    folder.mkdir(parents=True, exist_ok=True)
    (folder / 'Example_Original.xml').write_text(f'<Source><Value>{value}</Value></Source>')
    (folder / 'Example_Converted.xml').write_text(f'<Target><Value>{value}</Value></Target>')


def test_selects_only_matching_historical_pairs(tmp_path, monkeypatch):
    """TC-276-01: only historical pairs of the chosen direction are used."""
    root = tmp_path / 'historical'
    _pair(root, 'inbound', 'in_company', 'IN')
    _pair(root, 'outbound', 'out_company', 'OUT')
    source = tmp_path / 'source'
    source.mkdir()
    (source / 'new.xml').write_text('<Source><Value>new</Value></Source>')
    monkeypatch.setattr(pipeline, 'HISTORICAL_DIR', root)
    inbound = pipeline._prepare(MappingSettings(source_dir=source, proposal_type='inbound'))
    outbound = pipeline._prepare(MappingSettings(source_dir=source, proposal_type='outbound'))
    assert {pair['company'] for pair in inbound.pairs} == {'in_company'}
    assert {pair['company'] for pair in outbound.pairs} == {'out_company'}
    assert all('inbound' in pair['original_file'].parts for pair in inbound.pairs)
    assert all('outbound' in pair['original_file'].parts for pair in outbound.pairs)


def test_missing_direction_never_uses_other_direction(tmp_path, monkeypatch):
    """TC-276-02: a missing direction folder gives an error, no fallback."""
    root = tmp_path / 'historical'
    _pair(root, 'outbound', 'only_outbound', 'OUT')
    source = tmp_path / 'source'
    source.mkdir()
    (source / 'new.xml').write_text('<Source><Value>new</Value></Source>')
    monkeypatch.setattr(pipeline, 'HISTORICAL_DIR', root)
    with pytest.raises(InputDataError, match='Missing historical folder'):
        pipeline._prepare(MappingSettings(source_dir=source, proposal_type='inbound'))


def test_generation_uses_saved_proposal_direction(tmp_path):
    """TC-276-01: generation uses the direction saved on the proposal."""
    incoming = tmp_path / 'upload'
    incoming.mkdir()
    (incoming / 'input.xml').write_text('<Source />')
    store = ProposalStore(tmp_path / 'storage')
    ref = store.create_proposal('Client', proposal_type='outbound')
    seen = []

    def fake_run(settings):
        seen.append(settings)
        result = tmp_path / 'proposal.xlsx'
        result.write_bytes(b'fake excel')
        from scripts.models import MappingResult
        return MappingResult('run', tmp_path, result, 0, 0, 0, 0)

    generate_proposal(ref, MappingSettings(proposal_type='inbound'), incoming, store, run=fake_run)
    assert len(seen) == 1
    assert seen[0].history_direction == 'outbound'


def test_proposal_type_variants_and_validation():
    """TC-276-03: proposal types map to inbound/outbound, unknown is rejected."""
    assert MappingSettings(proposal_type='inbound-accept').history_direction == 'inbound'
    assert MappingSettings(proposal_type='outbound-accept').history_direction == 'outbound'
    with pytest.raises(ValueError):
        MappingSettings(proposal_type='unknown').validate()
