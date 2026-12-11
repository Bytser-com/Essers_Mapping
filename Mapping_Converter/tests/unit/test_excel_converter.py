"""Unit tests for services/excel_converter.py: v7 Excel proposal -> v3.0 JSON mapping package."""
import io
import json
from pathlib import Path

import openpyxl
import pytest

from scripts.errors import MappingConversionError
from scripts.mapping_expressions import ConstantExpression, FieldExpression
from scripts.models import MappingEntry, MappingPackage
from services.excel_converter import convert_excel_to_json_file, parse_mapping_excel

# Optional real example; the tests that need it are skipped when it is not there.
SAMPLE_PROPOSAL = Path(__file__).resolve().parents[3] / 'data/shared-sftp/Proposals/nouryon/v4/MProposal-Nouryon_V4.xlsx'

V7_GROUP_ROW = [
    'IDENTIFICATION', 'SOURCE', '', '', 'TARGET', '', '',
    'PROPOSED MAPPING LOGIC', '', 'CONFIDENCE & EVIDENCE', '', '', 'REVIEWER INPUT',
]
V7_HEADER_ROW = [
    'Mapping ID',
    'Source parent path', 'Source segment name', 'Source field name',
    'Target parent path', 'Target segment name', 'Target field name',
    'Proposed rule type', 'Transformation logic',
    'Confidence %', 'Requires review', 'Confidence reason', 'Reviewer decision',
]


def workbook_bytes(rows, title='Mapping Proposal'):
    wb = openpyxl.Workbook()
    ws = wb.active
    ws.title = title
    for row in rows:
        ws.append(row)
    buf = io.BytesIO()
    wb.save(buf)
    return buf.getvalue()


def v7_workbook_bytes(data_rows):
    return workbook_bytes([V7_GROUP_ROW, V7_HEADER_ROW, *data_rows])


def test_parse_mapping_excel_v7_all_twelve_rule_types():
    content = v7_workbook_bytes([
        # DIRECT
        [
            'MP-007', '/DELVRY03/IDOC', 'E1EDL20', 'VBELN',
            '/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA', 'E1BPOBDLVHDR', 'DELIV_NUMB',
            'DIRECT', None, 95, 'No', 'Clear match', 'Accepted',
        ],
        # LOOP
        [
            'MP-021', '/DELVRY03/IDOC/E1EDL20', 'E1ADRM1', 'PARTNER_Q',
            '/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA', 'E1BPDLVPARTNER', 'PARTN_ROLE',
            'LOOP', None, 75, 'Yes', 'Partner loop', 'Rejected',  # Reviewer decision must be ignored!
        ],
        # FIXED (int, float, string)
        [
            'MP-060', None, None, None,
            '/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA', 'E1BPEXT', 'ROW',
            'FIXED', '1, I', 70, 'Yes', 'Constant row', None,
        ],
        [
            'MP-001', None, None, None,
            '/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA', 'E1BPOBDLVHDR', 'TEMPERATURE',
            'FIXED', '15.5, F', 95, 'No', 'Fixed float', None,
        ],
        [
            'MP-005', None, None, None,
            '/SHP_OBDLV_SAVE_REPLICA05/IDOC', 'EDI_DC40', 'IDOCTYP',
            'FIXED', "'SHP_OBDLV_SAVE_REPLICA05', S", 70, 'Yes', 'IDoc type', None,
        ],
        # BLANK (must be omitted!)
        [
            'MP-062', None, None, None,
            '/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA', 'E1BPEXT', 'VALUE',
            'BLANK', None, 45, 'Yes', 'Ignored', None,
        ],
        # IGNORE (must be omitted!)
        [
            'MP-063', '/DELVRY03/IDOC/E1EDL20', 'E1ADRM1', 'REGION',
            None, None, None,
            'IGNORE', None, 90, 'No', 'Ignored source', None,
        ],
        # FALLBACK (numbered 3 columns + curly quotes)
        [
            'MP-009',
            '1. /DELVRY03/IDOC\n2. /DELVRY03/IDOC',
            '1. E1EDL20\n2. E1EDL20',
            '1. INCO2_L\n2. INCO3_L',
            '/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA', 'E1BPOBDLVHDR', 'INCOTERMS2',
            'FALLBACK', '$1, $2, ‘Unknown’', 90, 'Yes', 'Fallback', 'Not applicable',
        ],
        # CONCAT (v7 bare $2, $1)
        [
            'MP-043',
            '1. /DELVRY03/IDOC/E1EDL20\n2. /DELVRY03/IDOC/E1EDL20',
            '1. E1EDL24\n2. E1EDL24',
            '1. MATNA\n2. MATNR',
            '/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA', 'E1BPOBDLVITEM', 'MATERIAL',
            'CONCAT', '$2, $1', 94, 'No', 'Concat order', None,
        ],
        # FORM (v7 EvalEx IF with empty string)
        [
            'MP-059',
            '1. /DELVRY03/IDOC\n2. /DELVRY03/IDOC/E1EDL20',
            '1. E1EDL20\n2. E1EDL24',
            '1. VBELN\n2. POSNR',
            '/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA', 'E1BPEXT', 'PARAM',
            'FORM', "IF($2 != '', $1 + $2, $1)", 82, 'Yes', 'EvalEx formula', None,
        ],
        # DATETIME (v7 XPath qualifier predicate)
        [
            'MP-037',
            '1. /DELVRY03/IDOC/E1EDL20\n2. /DELVRY03/IDOC/E1EDL20',
            '1. E1EDT13[QUALF=001]\n2. E1EDT13[QUALF=001]',
            '1. NTANF\n2. NTANZ',
            '/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA', 'E1BPDLVDEADLN', 'TIMESTAMP_UTC',
            'DATETIME', '$1%Y, $1%m, $1%d, $2%H, $2%M, $2%S', 70, 'Yes', 'Timestamp', None,
        ],
        # DATE + TIME
        [
            'MP-070', '/DELVRY03/IDOC/E1EDL20', 'E1EDT13', 'NTANF',
            '/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA', 'E1BPOBDLVHDR', 'DELIV_DATE',
            'DATE', '$Cur%Y, $1%m, $1%d', 90, 'No', 'Date parts', None,
        ],
        [
            'MP-071', '/DELVRY03/IDOC/E1EDL20', 'E1EDT13', 'NTANZ',
            '/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA', 'E1BPOBDLVHDR', 'DELIV_TIME',
            'TIME', '$Cur%H, $1%M, $1%S', 90, 'No', 'Time parts', None,
        ],
        # LOOKUP (v7 row 5 with empty default '')
        [
            'MP-061', '/DELVRY03/IDOC/E1EDL20', 'E1TXTH8', 'TDID',
            '/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA', 'E1BPEXT', 'FIELD',
            'LOOKUP', "$1, 'E1BPEXT_FIELD_MAP', ''", 45, 'Yes', 'Lookup table', None,
        ],
        # MANY (1 source -> 2 numbered targets)
        [
            'MP-080', '/DELVRY03/IDOC', 'E1EDL20', 'VBELN',
            '/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA',
            '1. E1BPDLVHDUNITM\n2. E1BPOBDLVHDR',
            'DELIV_NUMB',
            'MANY', '$1', 95, 'No', 'Fan out', None,
        ],
        # Empty row (must be skipped cleanly)
        [None] * 13,
    ])

    package = parse_mapping_excel(content)

    assert package.schema_version == '3.0'
    # 15 non-empty rows minus 2 skipped (BLANK + IGNORE) = 13 mappings
    assert len(package.mappings) == 13

    dumped = json.loads(package.model_dump_json())
    assert dumped['schema_version'] == '3.0'

    by_type = [m['mapping_type'] for m in dumped['mappings']]
    assert by_type == [
        '1:1', 'LOOP', '0:1', '0:1', '0:1',
        'COND', 'CONCAT', 'FORM', 'DATETIME', 'DATE', 'TIME', 'LOOKUP', '1:N',
    ]

    # Single-target entries never include target_paths; multi-target entries never include target_path
    for entry in dumped['mappings'][:-1]:
        assert 'target_path' in entry
        assert 'target_paths' not in entry
    many_entry = dumped['mappings'][-1]
    assert 'target_paths' in many_entry
    assert 'target_path' not in many_entry
    assert many_entry['target_paths'] == [
        '/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPDLVHDUNITM/DELIV_NUMB',
        '/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPOBDLVHDR/DELIV_NUMB',
    ]

    # Verify DATETIME kept XPath qualifier predicate
    dt_entry = dumped['mappings'][8]
    assert dt_entry['expression']['parts'][0] == {
        'component': 'Y',
        'source': {'type': 'field', 'path': '/DELVRY03/IDOC/E1EDL20/E1EDT13[QUALF=001]/NTANF'},
    }
    # Verify LOOKUP preserved empty string default ''
    lookup_entry = dumped['mappings'][11]
    assert lookup_entry['expression']['default'] == ''


def test_parse_mapping_excel_collects_multiple_row_errors_with_row_and_id():
    content = v7_workbook_bytes([
        # Missing ', F' on FIXED (like unfixed v7 row 3)
        [
            'MP-001', None, None, None,
            '/', 'SHP_OBDLV_SAVE_REPLICA05', 'root',
            'FIXED', 15.5, 95, 'No', 'Missing type', None,
        ],
        # Prose text instead of formula
        [
            'MP-009', '/DELVRY03/IDOC', 'E1EDL20', 'INCO2_L',
            '/SHP_OBDLV_SAVE_REPLICA05/IDOC', 'E1BPOBDLVHDR', 'INCOTERMS2',
            'FALLBACK', 'Use INCO2_L if filled, else INCO2', 90, 'Yes', '', None,
        ],
        # Missing source for DIRECT
        [
            'MP-010', None, None, None,
            '/SHP_OBDLV_SAVE_REPLICA05/IDOC', 'E1BPOBDLVHDR', 'SHIP_COND',
            'DIRECT', None, 80, 'Yes', '', None,
        ],
    ])

    with pytest.raises(MappingConversionError) as exc_info:
        parse_mapping_excel(content)

    error = exc_info.value
    assert len(error.row_errors) == 3
    assert error.row_errors[0].row == 3
    assert error.row_errors[0].mapping_id == 'MP-001'
    assert error.row_errors[1].row == 4
    assert error.row_errors[1].mapping_id == 'MP-009'
    assert error.row_errors[2].row == 5
    assert error.row_errors[2].mapping_id == 'MP-010'
    assert 'Row 3 (MP-001)' in str(error)
    assert 'Row 4 (MP-009)' in str(error)
    assert 'Row 5 (MP-010)' in str(error)


def test_parse_mapping_excel_missing_target_columns_raises():
    content = workbook_bytes([
        ['Mapping ID', 'Notes'],
        ['MP-001', 'nothing here'],
    ])
    with pytest.raises(MappingConversionError, match='target path columns'):
        parse_mapping_excel(content)


def test_parse_mapping_excel_v7_missing_rule_type_column_raises():
    content = workbook_bytes([
        ['IDENTIFICATION', 'SOURCE', '', '', 'TARGET', '', ''],
        [
            'Mapping ID',
            'Source parent path', 'Source segment name', 'Source field name',
            'Target parent path', 'Target segment name', 'Target field name',
        ],
        ['MP-001', '/A', 'B', 'C', '/D', 'E', 'F'],
    ])
    with pytest.raises(MappingConversionError, match='Proposed rule type'):
        parse_mapping_excel(content)


def test_parse_mapping_excel_v7_all_blank_rules_raises():
    content = v7_workbook_bytes([
        ['MP-001', None, None, None, '/T', 'S', 'F', 'BLANK', None, 50, 'No', '', None],
    ])
    with pytest.raises(MappingConversionError, match='no executable mapping rules'):
        parse_mapping_excel(content)


def test_parse_mapping_excel_v7_composite_many_and_form():
    content = v7_workbook_bytes([
        [
            'MP-100',
            '/DELVRY03/IDOC/E1EDL20', 'E1ADRM1', '1. PARTNER_ID\n2. PARTNER_Q',
            '/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA',
            '1. E1BPADR1\n2. E1BPDLVPARTNER',
            '1. ADDR_NO\n2. PARTNER_NO',
            'MANY', "CONCAT('ID'%'-', FALLBACK($1, $2, 'UNKNOWN')%'_', 'NOURYON')",
            90, 'No', '', None,
        ],
        [
            'MP-101',
            '1. /DELVRY03/IDOC/E1EDL20\n2. /DELVRY03/IDOC/E1EDL20\n3. /DELVRY03/IDOC/E1EDL20/E1EDL24',
            '1. E1EDL24\n2. E1EDL24\n3. E1EDL26',
            '1. NTGEW\n2. BRGEW\n3. UMVKZ',
            '/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA', 'E1BPOBDLVITEM', 'NET_WEIGHT_CALC',
            'FORM', '(FALLBACK($1, $2, 0.0) * $3) + 1.25, F',
            90, 'No', '', None,
        ],
    ])
    package = parse_mapping_excel(content)
    dumped = json.loads(package.model_dump_json())
    assert [m['mapping_type'] for m in dumped['mappings']] == ['COMPOSITE', 'COMPOSITE']
    assert dumped['mappings'][0]['target_paths'] == [
        '/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPADR1/ADDR_NO',
        '/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPDLVPARTNER/PARTNER_NO',
    ]
    assert dumped['mappings'][1]['expression']['formula'] == '(expr1 * v3) + 1.25'


def test_parse_mapping_excel_from_nouryon_proposal():
    if not SAMPLE_PROPOSAL.exists():
        pytest.skip(f'Sample proposal not found at {SAMPLE_PROPOSAL}')

    package = parse_mapping_excel(str(SAMPLE_PROPOSAL))

    assert isinstance(package, MappingPackage)
    assert package.schema_version == '3.0'
    assert len(package.mappings) == 5
    assert package.mappings[0].expression == FieldExpression(path='/DELVRY03/IDOC/E1EDL20/E1EDT13/NTEND')
    assert package.mappings[0].target_path == '/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1BPOBDLVHDR/DELIV_DATE'


def test_parse_mapping_excel_from_bytes_of_nouryon_proposal():
    if not SAMPLE_PROPOSAL.exists():
        pytest.skip(f'Sample proposal not found at {SAMPLE_PROPOSAL}')

    assert len(parse_mapping_excel(SAMPLE_PROPOSAL.read_bytes()).mappings) == 5


def test_parse_mapping_excel_with_legacy_template_layout():
    content = workbook_bytes([
        ['TARGET', '', 'SOURCE', ''],
        ['Target segment path', 'Target field name', 'Source full path', 'Extra Notes'],
        ['/TARGET/HDR', 'DOC_ID', '/SOURCE/HEADER/ID', 'ok'],
        ['/TARGET/ITEM', 'QTY', '', 'no full path'],
        [None, '  ', None, None],
        ['/TARGET/FOOTER', 'CHECKSUM', '/SOURCE/FOOTER/HASH', 'footer'],
    ])

    package = parse_mapping_excel(content)

    assert package.schema_version == '3.0'
    assert package.mappings == [
        MappingEntry(
            mapping_type='1:1',
            target_path='/TARGET/HDR/DOC_ID',
            data_type='S',
            expression=FieldExpression(path='/SOURCE/HEADER/ID'),
        ),
        MappingEntry(
            mapping_type='0:1',
            target_path='/TARGET/ITEM/QTY',
            data_type='S',
            expression=ConstantExpression(value='', data_type='S'),
        ),
        MappingEntry(
            mapping_type='1:1',
            target_path='/TARGET/FOOTER/CHECKSUM',
            data_type='S',
            expression=FieldExpression(path='/SOURCE/FOOTER/HASH'),
        ),
    ]


def test_parse_mapping_excel_with_full_paths_on_another_sheet_name():
    content = workbook_bytes([
        ['Target full path', 'Source full path'],
        ['/ROOT/TARGET_NODE', '/ROOT/SOURCE_NODE'],
    ], title='Custom Mappings')

    package = parse_mapping_excel(io.BytesIO(content))

    assert package.mappings == [
        MappingEntry(
            mapping_type='1:1',
            target_path='/ROOT/TARGET_NODE',
            data_type='S',
            expression=FieldExpression(path='/ROOT/SOURCE_NODE'),
        )
    ]


def test_source_path_is_built_from_segment_and_field():
    content = workbook_bytes([
        ['TARGET', 'SOURCE', ''],
        ['Target full path', 'Source segment path', 'Source field name'],
        ['/T/A', '/S/HDR/', '/NUM'],
    ])

    assert parse_mapping_excel(content).mappings[0].expression == FieldExpression(path='/S/HDR/NUM')


def test_convert_excel_to_json_file(tmp_path):
    excel_file = tmp_path / 'proposal.xlsx'
    excel_file.write_bytes(v7_workbook_bytes([
        [
            'MP-001', '/INVOICE', 'HEADER', 'INV_NUM',
            '/ORDER', 'HEADER', 'ORDER_NUM',
            'DIRECT', None, 95, 'No', '', None,
        ],
    ]))
    output_json = tmp_path / 'out' / 'mappingpackage.json'

    package = convert_excel_to_json_file(excel_file, output_json)

    parsed = json.loads(output_json.read_text(encoding='utf-8'))
    assert parsed['schema_version'] == '3.0'
    assert parsed['mappings'][0]['target_path'] == '/ORDER/HEADER/ORDER_NUM'
    assert parsed['mappings'][0]['expression'] == {'type': 'field', 'path': '/INVOICE/HEADER/INV_NUM'}
    assert len(package.mappings) == 1


def test_unreadable_workbook_raises():
    with pytest.raises(MappingConversionError, match='Failed to parse Excel workbook'):
        parse_mapping_excel(b'not a zip or excel')


def test_non_xlsx_zip_raises_mapping_conversion_error():
    import zipfile

    buf = io.BytesIO()
    with zipfile.ZipFile(buf, 'w') as zf:
        zf.writestr('hello.txt', 'not an excel workbook')

    with pytest.raises(MappingConversionError, match='Failed to parse Excel workbook'):
        parse_mapping_excel(buf.getvalue())


def test_parse_mapping_excel_handles_stale_sheet_dimension():
    import re
    import zipfile

    raw = v7_workbook_bytes([[
        'MP-007', '/DELVRY03/IDOC', 'E1EDL20', 'VBELN',
        '/SHP_OBDLV_SAVE_REPLICA05/IDOC', 'E1BPOBDLVHDR', 'DELIV_NUMB',
        'DIRECT', None, 95, 'No', '', None,
    ]])
    patched = io.BytesIO()
    with zipfile.ZipFile(io.BytesIO(raw), 'r') as zin, zipfile.ZipFile(patched, 'w') as zout:
        for item in zin.infolist():
            data = zin.read(item.filename)
            if item.filename == 'xl/worksheets/sheet1.xml':
                data = re.sub(rb'<dimension ref="[^"]*"', b'<dimension ref="A1:A1"', data)
            zout.writestr(item, data)

    package = parse_mapping_excel(patched.getvalue())
    assert len(package.mappings) == 1
    assert package.mappings[0].target_path == '/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1BPOBDLVHDR/DELIV_NUMB'
