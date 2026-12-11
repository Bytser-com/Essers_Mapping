"""Regression tests for both supported historical XML filename conventions.

Run from Mapping_Proposal with:
    python -m pytest tests/unit/test_historical_filename_conventions.py -v
"""

from pathlib import Path

import pytest

from scripts.xml_parser import discover_historical_pairs


def _write_pair(company_dir: Path, original_name: str, converted_name: str) -> None:
    company_dir.mkdir(parents=True, exist_ok=True)
    (company_dir / original_name).write_text('<Original />', encoding='utf-8')
    (company_dir / converted_name).write_text('<Converted />', encoding='utf-8')


@pytest.mark.parametrize(
    ('original_name', 'converted_name', 'expected_id'),
    [
        (
            'Outbound_Christeyns_002_Original.xml',
            'Outbound_Christeyns_002_Converted.xml',
            'Outbound_Christeyns_002',
        ),
        (
            'Christeyns_Inbound_Original_001.xml',
            'Christeyns_Inbound_Converted_001.xml',
            'Christeyns_Inbound_001',
        ),
    ],
)
def test_both_filename_conventions_pair_correctly(
    tmp_path: Path,
    original_name: str,
    converted_name: str,
    expected_id: str,
) -> None:
    """TC-276-04: both filename conventions form the correct pair."""
    company = tmp_path / 'historical' / 'company'
    _write_pair(company, original_name, converted_name)

    pairs = discover_historical_pairs(company.parent)

    assert len(pairs) == 1
    assert pairs[0]['company'] == 'company'
    assert pairs[0]['pair_id'] == expected_id
    assert pairs[0]['original_file'].name == original_name
    assert pairs[0]['converted_file'].name == converted_name


def test_multiple_numbered_inbound_pairs_stay_distinct(tmp_path: Path) -> None:
    """TC-276-04: numbered inbound pairs stay separate."""
    company = tmp_path / 'historical' / 'company'
    for number in ('001', '002'):
        _write_pair(
            company,
            f'Company_Inbound_Original_{number}.xml',
            f'Company_Inbound_Converted_{number}.xml',
        )

    pairs = discover_historical_pairs(company.parent)

    assert {pair['pair_id'] for pair in pairs} == {
        'Company_Inbound_001',
        'Company_Inbound_002',
    }
    assert len(pairs) == 2


def test_incomplete_numbered_pair_is_rejected(tmp_path: Path) -> None:
    """TC-276-04: an incomplete pair is rejected."""
    company = tmp_path / 'historical' / 'company'
    company.mkdir(parents=True)
    (company / 'Company_Inbound_Original_001.xml').write_text(
        '<Original />', encoding='utf-8'
    )

    with pytest.raises(ValueError, match='Incomplete historical pair'):
        discover_historical_pairs(company.parent)


def test_mismatched_numbers_do_not_form_a_pair(tmp_path: Path) -> None:
    """TC-276-04: files with different numbers do not form a pair."""
    company = tmp_path / 'historical' / 'company'
    _write_pair(
        company,
        'Company_Inbound_Original_001.xml',
        'Company_Inbound_Converted_002.xml',
    )

    with pytest.raises(ValueError, match='Incomplete historical pair'):
        discover_historical_pairs(company.parent)
