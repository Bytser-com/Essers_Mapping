"""Unit tests for services/path_builder.py: XML path construction and validation."""
import pytest

from services.path_builder import extract_paths, validate_xml_path


def test_extract_single_path_from_three_columns():
    paths = extract_paths(
        parent='/DELVRY03/IDOC',
        segment='E1EDL20',
        field='VBELN',
        label='source path',
    )
    assert paths == ['/DELVRY03/IDOC/E1EDL20/VBELN']


def test_extract_path_normalizes_extra_slashes_and_root_parent():
    assert extract_paths(parent='/', segment='SHP_OBDLV_SAVE_REPLICA05', field='root') == [
        '/SHP_OBDLV_SAVE_REPLICA05/root'
    ]
    assert extract_paths(parent='/A/B/', segment='/C/', field='/D') == ['/A/B/C/D']


def test_extract_numbered_paths_across_all_three_columns():
    paths = extract_paths(
        parent='1. /DELVRY03/IDOC/E1EDL20\n2. /DELVRY03/IDOC/E1EDL20/E1EDL24',
        segment='1. E1EDL24\n2. ZE1EDL24ZOUT',
        field='1. LGORT\n2. ZLGORT',
        label='source path',
    )
    assert paths == [
        '/DELVRY03/IDOC/E1EDL20/E1EDL24/LGORT',
        '/DELVRY03/IDOC/E1EDL20/E1EDL24/ZE1EDL24ZOUT/ZLGORT',
    ]


def test_extract_numbered_paths_broadcasts_shared_parent_and_segment():
    paths = extract_paths(
        parent='/DELVRY03/IDOC/E1EDL20',
        segment='E1ADRM1',
        field='1. TELF1\n2. TELF2\n3. E_MAIL',
        label='source path',
    )
    assert paths == [
        '/DELVRY03/IDOC/E1EDL20/E1ADRM1/TELF1',
        '/DELVRY03/IDOC/E1EDL20/E1ADRM1/TELF2',
        '/DELVRY03/IDOC/E1EDL20/E1ADRM1/E_MAIL',
    ]


def test_extract_numbered_full_paths_in_single_column():
    paths = extract_paths(
        full='1. /ROOT/SEG/A\n2. /ROOT/SEG/B',
        label='target path',
    )
    assert paths == ['/ROOT/SEG/A', '/ROOT/SEG/B']


def test_extract_paths_supports_xpath_qualifier_predicates():
    paths = extract_paths(
        parent='1. /DELVRY03/IDOC/E1EDL20\n2. /DELVRY03/IDOC/E1EDL20',
        segment='1. E1EDT13[QUALF=001]\n2. E1EDT13[QUALF=001]',
        field='1. NTANF\n2. NTANZ',
    )
    assert paths == [
        '/DELVRY03/IDOC/E1EDL20/E1EDT13[QUALF=001]/NTANF',
        '/DELVRY03/IDOC/E1EDL20/E1EDT13[QUALF=001]/NTANZ',
    ]


def test_extract_paths_supports_attributes_and_namespaces():
    assert validate_xml_path('/ns0:DELVRY03/ns0:IDOC/@BEGIN') == '/ns0:DELVRY03/ns0:IDOC/@BEGIN'
    assert validate_xml_path("/DELVRY03/E1ADRM1[PARTNER_Q='WE']/NAME1") == "/DELVRY03/E1ADRM1[PARTNER_Q='WE']/NAME1"


def test_extract_paths_reorders_out_of_order_numbered_entries():
    paths = extract_paths(
        parent='/ROOT',
        segment='SEG',
        field='2. SECOND\n1. FIRST',
    )
    assert paths == ['/ROOT/SEG/FIRST', '/ROOT/SEG/SECOND']


def test_extract_paths_returns_empty_for_blank_cells():
    assert extract_paths(parent=None, segment='', field='   ') == []


@pytest.mark.parametrize(
    'bad_path',
    [
        '',
        '   ',
        '/',
        '/ROOT/',
        '/ROOT//CHILD',
        '/ROOT/../CHILD',
        '/ROOT/./CHILD',
        '/@ATTR',
        '/ROOT/@BEGIN/CHILD',
        '/ROOT/@',
        '/ROOT/@xmlns',
        '/ROOT/1INVALID',
        '/ROOT/A:B:C',
        '/ROOT/BAD SPACE',
        '/ROOT/E1EDT13[QUALF=001',
        '/ROOT/E1EDT13[]',
        '/ROOT/E1EDT13[QUALF=]',
        "/ROOT/E1EDT13[QUALF='001]/NTANF",
        "/ROOT/E1EDT13[QUALF=001']/NTANF",
        '/ROOT/E1EDT13[QUALF=a=b]/NTANF',
    ],
)
def test_validate_xml_path_rejects_invalid_paths(bad_path):
    with pytest.raises(ValueError):
        validate_xml_path(bad_path)


def test_extract_paths_rejects_gaps_duplicates_mixed_and_mismatched_counts():
    with pytest.raises(ValueError, match='sequential'):
        extract_paths(parent='/R', segment='S', field='1. A\n3. B')

    with pytest.raises(ValueError, match='Duplicate'):
        extract_paths(parent='/R', segment='S', field='1. A\n1. B')

    with pytest.raises(ValueError, match='Mixed'):
        extract_paths(parent='/R', segment='S', field='1. A\nB')

    with pytest.raises(ValueError, match='Empty path for entry 2'):
        extract_paths(parent='/R', segment='S', field='1. A\n2. ')

    with pytest.raises(ValueError, match='Mismatched'):
        extract_paths(parent='/R', segment='1. S1\n2. S2', field='1. A\n2. B\n3. C')

    with pytest.raises(ValueError, match='Mismatched'):
        extract_paths(parent='1. /R', segment='1. S1\n2. S2', field='1. A\n2. B')

    with pytest.raises(ValueError, match='start at 1'):
        extract_paths(parent='/R', segment='S', field='0. A\n1. B')

    # Whitespace-only full falls back to parent/segment/field cleanly
    assert extract_paths(full='   ', parent='/R', segment='S', field='F') == ['/R/S/F']
