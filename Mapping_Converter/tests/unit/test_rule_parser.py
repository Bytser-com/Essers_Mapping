"""Unit tests for services/rule_parser.py: all 12 mapping rule types and invalid input."""
import pytest

from services.rule_parser import parse_mapping_rule

SRC1 = '/DELVRY03/IDOC/E1EDL20/VBELN'
SRC2 = '/DELVRY03/IDOC/E1EDL20/E1EDL24/POSNR'
SRC3 = '/DELVRY03/IDOC/E1EDL20/E1ADRM1/CITY1'
TGT1 = '/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPOBDLVHDR/DELIV_NUMB'
TGT2 = '/SHP_OBDLV_SAVE_REPLICA05/IDOC/E1SHP_OBDLV_SAVE_REPLICA/E1BPOBDLVITEM/DELIV_NUMB'


def test_direct_and_loop_rules():
    direct = parse_mapping_rule('DIRECT', None, [SRC1], [TGT1])
    assert direct is not None
    assert direct.mapping_type == '1:1'
    assert direct.data_type == 'S'
    assert direct.expression.model_dump() == {'type': 'field', 'path': SRC1}

    direct_wrapped = parse_mapping_rule('DIRECT', 'DIRECT()', [SRC1], [TGT1])
    assert direct_wrapped == direct

    loop = parse_mapping_rule('LOOP', '', [SRC1], [TGT1])
    assert loop is not None
    assert loop.mapping_type == 'LOOP'
    assert loop.expression.model_dump() == {'type': 'field', 'path': SRC1}


@pytest.mark.parametrize(
    ('logic', 'expected_value', 'expected_type'),
    [
        ("'SHP_OBDLV_SAVE_REPLICA05', S", 'SHP_OBDLV_SAVE_REPLICA05', 'S'),
        ("FIXED('BE', S)", 'BE', 'S'),
        ('1, I', 1, 'I'),
        ('FIXED(-10, I)', -10, 'I'),
        ('15.5, F', 15.5, 'F'),
        ('FIXED(7.5, F)', 7.5, 'F'),
        ('‘Curly’, S', 'Curly', 'S'),
    ],
)
def test_fixed_rule_variants(logic, expected_value, expected_type):
    parsed = parse_mapping_rule('FIXED', logic, [], [TGT1])
    assert parsed is not None
    assert parsed.mapping_type == '0:1'
    assert parsed.data_type == expected_type
    assert parsed.expression.model_dump() == {
        'type': 'constant',
        'value': expected_value,
        'data_type': expected_type,
    }


def test_blank_and_ignore_return_none():
    assert parse_mapping_rule('BLANK', '', [], [TGT1]) is None
    assert parse_mapping_rule('BLANK', 'BLANK()', [SRC1], [TGT1]) is None
    assert parse_mapping_rule('IGNORE', None, [SRC1], []) is None
    assert parse_mapping_rule('1:0', '', [SRC1], []) is None


def test_many_rule_simple_and_composite():
    simple = parse_mapping_rule('MANY', '', [SRC1], [TGT1, TGT2])
    assert simple is not None
    assert simple.mapping_type == '1:N'
    assert simple.expression.model_dump() == {'type': 'field', 'path': SRC1}

    wrapped = parse_mapping_rule('MANY', 'MANY($1)', [SRC1], [TGT1, TGT2])
    assert wrapped == simple

    composite = parse_mapping_rule('MANY', "CONCAT('ID'%'-', FALLBACK($1, $2, 'UNKNOWN'))", [SRC1, SRC2], [TGT1, TGT2])
    assert composite is not None
    assert composite.mapping_type == 'COMPOSITE'
    assert composite.expression.model_dump()['type'] == 'concat'


def test_concat_rule_v7_and_separators():
    # v7 row 38: $2, $1 without separators
    bare = parse_mapping_rule('CONCAT', '$2, $1', [SRC1, SRC2], [TGT1])
    assert bare is not None
    assert bare.mapping_type == 'CONCAT'
    assert bare.data_type == 'S'
    assert bare.expression.model_dump() == {
        'type': 'concat',
        'parts': [
            {'position': 1, 'separator': '', 'source': {'type': 'field', 'path': SRC2}},
            {'position': 2, 'separator': '', 'source': {'type': 'field', 'path': SRC1}},
        ],
    }

    # Analyst guide with separators and curly quotes
    with_sep = parse_mapping_rule('CONCAT', "CONCAT($2%' ', ‘string’%' - ', $3)", [SRC1, SRC2, SRC3], [TGT1])
    assert with_sep is not None
    assert with_sep.mapping_type == 'CONCAT'
    assert with_sep.expression.model_dump() == {
        'type': 'concat',
        'parts': [
            {'position': 1, 'separator': ' ', 'source': {'type': 'field', 'path': SRC2}},
            {'position': 2, 'separator': ' - ', 'source': {'type': 'constant', 'value': 'string', 'data_type': 'S'}},
            {'position': 3, 'separator': '', 'source': {'type': 'field', 'path': SRC3}},
        ],
    }


def test_fallback_and_cond_rules():
    # v7 row 9: $1, $2, ‘Unknown’
    parsed = parse_mapping_rule('FALLBACK', '$1, $2, ‘Unknown’', [SRC1, SRC2], [TGT1])
    assert parsed is not None
    assert parsed.mapping_type == 'COND'
    assert parsed.data_type == 'S'
    assert parsed.expression.model_dump() == {
        'type': 'fallback',
        'candidates': [
            {'priority': 1, 'source': {'type': 'field', 'path': SRC1}},
            {'priority': 2, 'source': {'type': 'field', 'path': SRC2}},
            {'priority': 3, 'source': {'type': 'constant', 'value': 'Unknown', 'data_type': 'S'}},
        ],
    }

    # COND alias + numeric literal
    cond = parse_mapping_rule('COND', 'FALLBACK($1, 10, $2)', [SRC1, SRC2], [TGT1])
    assert cond is not None
    assert cond.mapping_type == 'COND'
    assert cond.expression.model_dump()['candidates'][1] == {
        'priority': 2,
        'source': {'type': 'constant', 'value': 10, 'data_type': 'I'},
    }


def test_form_rule_arithmetic_evalex_and_nested():
    # Simple arithmetic with explicit integer type
    arith = parse_mapping_rule('FORM', '$1 - $2 + $3, I', [SRC1, SRC2, SRC3], [TGT1])
    assert arith is not None
    assert arith.mapping_type == 'FORM'
    assert arith.data_type == 'I'
    assert arith.expression.model_dump() == {
        'type': 'formula',
        'formula': 'v1 - v2 + v3',
        'data_type': 'I',
        'variables': {
            'v1': {'type': 'field', 'path': SRC1},
            'v2': {'type': 'field', 'path': SRC2},
            'v3': {'type': 'field', 'path': SRC3},
        },
    }

    # v7 row 20 EvalEx IF with empty string literal
    evalex = parse_mapping_rule('FORM', "IF($2 != '', $1 + $2, $1)", [SRC1, SRC2], [TGT1])
    assert evalex is not None
    assert evalex.mapping_type == 'FORM'
    assert evalex.expression.model_dump() == {
        'type': 'formula',
        'formula': "IF(v2 != '', v1 + v2, v1)",
        'data_type': 'F',
        'variables': {
            'v2': {'type': 'field', 'path': SRC2},
            'v1': {'type': 'field', 'path': SRC1},
        },
    }

    # Wrapped + quoted EvalEx syntax from Rule Types guide
    wrapped = parse_mapping_rule('FORM', "FORM('IF($1 > 10, $2 * 1.2, $1)')", [SRC1, SRC2], [TGT1])
    assert wrapped is not None
    assert wrapped.expression.model_dump()['formula'] == 'IF(v1 > 10, v2 * 1.2, v1)'

    # Nested FALLBACK inside FORM -> COMPOSITE (matching conversion-v3.json)
    nested = parse_mapping_rule('FORM', '(FALLBACK($1, $2, 0.0) * $3) + 1.25', [SRC1, SRC2, SRC3], [TGT1])
    assert nested is not None
    assert nested.mapping_type == 'COMPOSITE'
    dumped = nested.expression.model_dump()
    assert dumped['formula'] == '(expr1 * v3) + 1.25'
    assert dumped['variables']['expr1']['type'] == 'fallback'
    assert dumped['variables']['v3'] == {'type': 'field', 'path': SRC3}


def test_date_time_and_datetime_rules():
    date_rule = parse_mapping_rule('DATE', 'DATE($Cur%Y, $2%m, $1%d)', [SRC1, SRC2], [TGT1])
    assert date_rule is not None
    assert date_rule.mapping_type == 'DATE'
    assert date_rule.expression.model_dump() == {
        'type': 'date',
        'parts': [
            {'component': 'Y', 'source': {'type': 'current'}},
            {'component': 'm', 'source': {'type': 'field', 'path': SRC2}},
            {'component': 'd', 'source': {'type': 'field', 'path': SRC1}},
        ],
    }

    time_rule = parse_mapping_rule('TIME', '$Cur%H, $2%S, $1%M', [SRC1, SRC2], [TGT1])
    assert time_rule is not None
    assert time_rule.mapping_type == 'TIME'
    assert [p['component'] for p in time_rule.expression.model_dump()['parts']] == ['H', 'S', 'M']

    # v7 rows 53-58
    dt_rule = parse_mapping_rule('DATETIME', '$1%Y, $1%m, $1%d, $2%H, $2%M, $2%S', [SRC1, SRC2], [TGT1])
    assert dt_rule is not None
    assert dt_rule.mapping_type == 'DATETIME'
    assert len(dt_rule.expression.model_dump()['parts']) == 6


def test_lookup_rule_with_and_without_default():
    # v7 row 5 with empty string default ''
    with_empty_default = parse_mapping_rule('LOOKUP', "$1, 'E1BPEXT_FIELD_MAP', ''", [SRC1], [TGT1])
    assert with_empty_default is not None
    assert with_empty_default.mapping_type == 'LOOKUP'
    assert with_empty_default.expression.model_dump() == {
        'type': 'lookup',
        'source': {'type': 'field', 'path': SRC1},
        'table': 'E1BPEXT_FIELD_MAP',
        'default': '',
    }

    no_default = parse_mapping_rule('LOOKUP', "LOOKUP($1, 'COUNTRY_MAP')", [SRC1], [TGT1])
    assert no_default is not None
    assert no_default.expression.model_dump() == {
        'type': 'lookup',
        'source': {'type': 'field', 'path': SRC1},
        'table': 'COUNTRY_MAP',
    }


@pytest.mark.parametrize(
    ('rule_type', 'logic', 'sources', 'targets', 'expected_error'),
    [
        ('', '', [SRC1], [TGT1], 'Missing required rule type'),
        ('UNKNOWN_OP', '', [SRC1], [TGT1], 'Unsupported rule type'),
        ('DIRECT', '', [], [TGT1], 'requires a source path'),
        ('DIRECT', '', [SRC1, SRC2], [TGT1], 'only one source path'),
        ('DIRECT', 'Use INCO1', [SRC1], [TGT1], 'Unexpected transformation logic'),
        ('DIRECT', '', [SRC1], [], 'requires a target path'),
        ('DIRECT', '', [SRC1], [TGT1, TGT2], 'use MANY'),
        ('FIXED', '', [], [TGT1], 'requires transformation logic'),
        ('FIXED', '15.5', [], [TGT1], 'FIXED requires exactly 2 arguments'),
        ('FIXED', "'abc', I", [], [TGT1], 'requires a numeric literal'),
        ('FIXED', '1.5, I', [], [TGT1], 'requires an integer'),
        ('FIXED', '10, S', [], [TGT1], 'single-quoted string'),
        ('FIXED', "'BE', X", [], [TGT1], 'Invalid FIXED data type'),
        ('MANY', '', [SRC1], [TGT1], 'at least 2 target paths'),
        ('CONCAT', "FIXED('a', S)", [SRC1], [TGT1], 'does not match rule type'),
        ('CONCAT', '$3, $1', [SRC1, SRC2], [TGT1], 'out of range'),
        ('CONCAT', '$1%123', [SRC1], [TGT1], 'single-quoted string'),
        ('FALLBACK', '$1', [SRC1], [TGT1], 'at least 2 candidates'),
        ('FALLBACK', 'Use INCO2_L if filled, else INCO2', [SRC1], [TGT1], 'Invalid expression syntax'),
        ('FORM', 'Header PARAM=VBELN; item PARAM', [SRC1], [TGT1], 'Unexpected character'),
        ('FORM', 'Use LGMNG if > 0', [SRC1], [TGT1], 'Unknown identifier'),
        ('FORM', 'IF($1 > 10, $2', [SRC1, SRC2], [TGT1], 'Unclosed parenthesis'),
        ('DATE', '$1%H', [SRC1], [TGT1], 'Invalid component'),
        ('DATE', '$1%Y, $2%Y', [SRC1, SRC2], [TGT1], 'Duplicate component'),
        ('DATE', '$1', [SRC1], [TGT1], 'must specify a component'),
        ('LOOKUP', "$1, ''", [SRC1], [TGT1], 'non-empty single-quoted string'),
        ('LOOKUP', '$1', [SRC1], [TGT1], '2 or 3 arguments'),
        ('BLANK', 'some text', [SRC1], [TGT1], 'must not have transformation logic'),
    ],
)
def test_invalid_rules_raise_clear_errors(rule_type, logic, sources, targets, expected_error):
    with pytest.raises(ValueError, match=expected_error):
        parse_mapping_rule(rule_type, logic, sources, targets)


def test_many_empty_parens_and_nested_current_in_date():
    many_empty = parse_mapping_rule('MANY', 'MANY()', [SRC1], [TGT1, TGT2])
    assert many_empty is not None
    assert many_empty.mapping_type == '1:N'
    assert many_empty.expression.model_dump() == {'type': 'field', 'path': SRC1}

    nested_cur = parse_mapping_rule('DATE', 'FALLBACK($1, $Cur)%Y, $1%m, $1%d', [SRC1], [TGT1])
    assert nested_cur is not None
    assert nested_cur.mapping_type == 'COMPOSITE'
    assert nested_cur.expression.model_dump()['parts'][0]['source']['candidates'][1] == {
        'priority': 2,
        'source': {'type': 'current'},
    }


def test_form_enforces_maximum_nesting_depth():
    deeply_nested = '(' * 40 + '$1' + ')' * 40
    with pytest.raises(ValueError, match='maximum nesting depth'):
        parse_mapping_rule('FORM', deeply_nested, [SRC1], [TGT1])


@pytest.mark.parametrize('expr', ['DIRECT($1) + 1', 'LOOP($1) + 1', 'MANY($1) + 1', 'BLANK() + 1'])
def test_form_rejects_non_nestable_mapping_operators(expr):
    with pytest.raises(ValueError, match='Unsupported nested operator'):
        parse_mapping_rule('FORM', expr, [SRC1], [TGT1])
