"""Parse standardized Excel mapping rules into v3.0 expression ASTs.

Supports all 12 rule types from the v6/v7 Excel template (plus aliases):
DIRECT, LOOP, FIXED, DATE, TIME, DATETIME, MANY, CONCAT, FALLBACK (COND),
FORM (arithmetic + EvalEx syntax), LOOKUP and BLANK (IGNORE / 1:0).

Accepts both the v7 bare argument syntax (e.g. ``1, I`` or ``$1, $2, 'Unknown'``
when the rule type is in the Rule Type column) and the wrapped operator syntax
from the Analyst Guide (e.g. ``FIXED(1, I)`` or ``FALLBACK($1, $2, 'Unknown')``).
"""
from __future__ import annotations

from dataclasses import dataclass

from scripts.mapping_expressions import (
    ConcatExpression,
    ConcatPart,
    ConstantExpression,
    CurrentDateTimeExpression,
    DataType,
    DateExpression,
    DateTimeExpression,
    FallbackCandidate,
    FallbackExpression,
    FieldExpression,
    FormulaExpression,
    LookupExpression,
    MappingExpression,
    TemporalPart,
    TimeExpression,
)

MAX_EXPRESSION_DEPTH = 32

_RULE_ALIASES: dict[str, str] = {
    'DIRECT': 'DIRECT',
    '1:1': 'DIRECT',
    'LOOP': 'LOOP',
    'FIXED': 'FIXED',
    '0:1': 'FIXED',
    'DATE': 'DATE',
    'TIME': 'TIME',
    'DATETIME': 'DATETIME',
    'MANY': 'MANY',
    '1:N': 'MANY',
    'CONCAT': 'CONCAT',
    'FALLBACK': 'FALLBACK',
    'COND': 'FALLBACK',
    'FORM': 'FORM',
    'LOOKUP': 'LOOKUP',
    'BLANK': 'BLANK',
    'IGNORE': 'BLANK',
    '1:0': 'BLANK',
}

_NESTABLE_OPERATORS = frozenset({
    'FIXED', 'DATE', 'TIME', 'DATETIME', 'CONCAT', 'FALLBACK', 'COND', 'FORM', 'LOOKUP',
})
_TEMPORAL_COMPONENTS: dict[str, frozenset[str]] = {
    'DATE': frozenset({'Y', 'm', 'd'}),
    'TIME': frozenset({'H', 'M', 'S'}),
    'DATETIME': frozenset({'Y', 'm', 'd', 'H', 'M', 'S'}),
}
_DATA_TYPES: dict[str, DataType] = {'S': 'S', 'I': 'I', 'F': 'F'}
_TWO_CHAR_OPS = frozenset({'!=', '==', '<=', '>=', '&&', '||'})
_SINGLE_CHAR_OPS = frozenset({'+', '-', '*', '/', '^', '<', '>', '!'})
_BOOLEAN_LITERALS = frozenset({'TRUE', 'FALSE'})
_BINARY_OPS = frozenset({'+', '-', '*', '/', '%', '^', '==', '!=', '<', '>', '<=', '>=', '&&', '||'})
_UNARY_OPS = frozenset({'+', '-', '!'})


@dataclass(frozen=True)
class ParsedRule:
    """Normalized rule produced from one Excel mapping row."""

    mapping_type: str
    data_type: DataType
    expression: MappingExpression


@dataclass(frozen=True)
class _Token:
    kind: str  # IDENT, NUMBER, STRING, SOURCE_REF, CURRENT, LPAREN, RPAREN, COMMA, PERCENT, OP, EOF
    value: str
    pos: int


def normalize_rule_type(raw_rule_type: str | None) -> str:
    """Normalize a rule type name (case-insensitive) and reject unknown values."""
    cleaned = (raw_rule_type or '').strip().upper()
    if not cleaned:
        raise ValueError('Missing required rule type')
    canonical = _RULE_ALIASES.get(cleaned)
    if canonical is None:
        raise ValueError(f"Unsupported rule type '{raw_rule_type.strip()}'")
    return canonical


def parse_mapping_rule(
    rule_type: str | None,
    transformation_logic: str | None,
    source_paths: list[str],
    target_paths: list[str],
) -> ParsedRule | None:
    """Parse one Excel row into a ``ParsedRule``, or return ``None`` for BLANK/IGNORE rows."""
    canonical = normalize_rule_type(rule_type)
    logic = _normalize_quotes((transformation_logic or '').strip())

    if canonical == 'BLANK':
        _validate_blank_logic(logic)
        return None

    if canonical == 'MANY':
        return _parse_many_rule(logic, source_paths, target_paths)

    if not target_paths:
        raise ValueError(f'{canonical} requires a target path')
    if len(target_paths) > 1:
        raise ValueError(f'{canonical} accepts only one target path (got {len(target_paths)}; use MANY for multiple targets)')

    if canonical in ('DIRECT', 'LOOP'):
        return _parse_direct_or_loop(canonical, logic, source_paths)

    if not logic:
        raise ValueError(f'{canonical} requires transformation logic')

    tokens = _tokenize(logic)
    inner_tokens = _unwrap_outer_operator(canonical, tokens)
    parser = _ExpressionParser(source_paths)
    expr, data_type, is_nested = parser.parse_rule_body(canonical, inner_tokens, depth=0)

    mapping_type = _resolve_mapping_type(canonical, is_nested)
    return ParsedRule(mapping_type=mapping_type, data_type=data_type, expression=expr)


def _normalize_quotes(text: str) -> str:
    return text.replace('\u2018', "'").replace('\u2019', "'")


def _validate_blank_logic(logic: str) -> None:
    if not logic:
        return
    tokens = _tokenize(logic)
    if (
        len(tokens) == 4
        and tokens[0].kind == 'IDENT'
        and tokens[0].value.upper() in ('BLANK', 'IGNORE')
        and tokens[1].kind == 'LPAREN'
        and tokens[2].kind == 'RPAREN'
    ):
        return
    raise ValueError(f"BLANK/IGNORE rule must not have transformation logic: '{logic}'")


def _parse_direct_or_loop(canonical: str, logic: str, source_paths: list[str]) -> ParsedRule:
    if not source_paths:
        raise ValueError(f'{canonical} requires a source path')
    if len(source_paths) > 1:
        raise ValueError(f'{canonical} accepts only one source path (got {len(source_paths)})')

    if logic:
        tokens = _tokenize(logic)
        inner = _unwrap_outer_operator(canonical, tokens)
        non_eof = [tok for tok in inner if tok.kind != 'EOF']
        if non_eof and not (len(non_eof) == 1 and non_eof[0].kind == 'SOURCE_REF' and non_eof[0].value == '$1'):
            raise ValueError(f"Unexpected transformation logic for {canonical}: '{logic}'")

    mapping_type = '1:1' if canonical == 'DIRECT' else 'LOOP'
    return ParsedRule(
        mapping_type=mapping_type,
        data_type='S',
        expression=FieldExpression(path=source_paths[0]),
    )


def _parse_many_rule(logic: str, source_paths: list[str], target_paths: list[str]) -> ParsedRule:
    if len(target_paths) < 2:
        raise ValueError(f'MANY requires at least 2 target paths (got {len(target_paths)})')

    if not logic:
        if len(source_paths) != 1:
            raise ValueError(f'MANY without transformation logic requires exactly 1 source path (got {len(source_paths)})')
        return ParsedRule(mapping_type='1:N', data_type='S', expression=FieldExpression(path=source_paths[0]))

    tokens = _tokenize(logic)
    inner = _unwrap_outer_operator('MANY', tokens, allow_any_nested=True)
    parser = _ExpressionParser(source_paths)
    expr, data_type = parser.parse_single_value(inner, depth=0)

    mapping_type = '1:N' if isinstance(expr, FieldExpression) else 'COMPOSITE'
    return ParsedRule(mapping_type=mapping_type, data_type=data_type, expression=expr)


def _resolve_mapping_type(canonical: str, is_nested: bool) -> str:
    if is_nested:
        return 'COMPOSITE'
    return {
        'FIXED': '0:1',
        'FALLBACK': 'COND',
        'CONCAT': 'CONCAT',
        'FORM': 'FORM',
        'DATE': 'DATE',
        'TIME': 'TIME',
        'DATETIME': 'DATETIME',
        'LOOKUP': 'LOOKUP',
    }[canonical]


def _unwrap_outer_operator(
    canonical: str,
    tokens: list[_Token],
    *,
    allow_any_nested: bool = False,
) -> list[_Token]:
    """Unwrap an outer ``OP(...)`` call if it spans the entire expression."""
    if len(tokens) < 4 or tokens[0].kind != 'IDENT' or tokens[1].kind != 'LPAREN':
        return tokens

    close_idx = _find_matching_paren(tokens, 1)
    if close_idx != len(tokens) - 2:  # last real token before EOF
        return tokens

    outer_name = tokens[0].value.upper()
    outer_canonical = _RULE_ALIASES.get(outer_name)

    if outer_canonical == canonical:
        return [*tokens[2:close_idx], _Token('EOF', '', tokens[close_idx].pos)]

    if allow_any_nested and outer_name in _NESTABLE_OPERATORS:
        return tokens

    if canonical == 'FORM' and outer_name not in _RULE_ALIASES:
        # EvalEx function spanning the entire formula, e.g. IF($2 != '', $1 + $2, $1)
        return tokens

    if outer_canonical is not None and outer_canonical != canonical:
        raise ValueError(
            f"Transformation logic operator '{tokens[0].value}' does not match rule type '{canonical}'"
        )
    return tokens


def _find_matching_paren(tokens: list[_Token], open_idx: int) -> int:
    depth = 0
    for idx in range(open_idx, len(tokens)):
        if tokens[idx].kind == 'LPAREN':
            depth += 1
        elif tokens[idx].kind == 'RPAREN':
            depth -= 1
            if depth == 0:
                return idx
    raise ValueError(f'Unclosed parenthesis at position {tokens[open_idx].pos}')


def _tokenize(text: str) -> list[_Token]:
    tokens: list[_Token] = []
    pos = 0
    length = len(text)

    while pos < length:
        ch = text[pos]
        if ch.isspace():
            pos += 1
            continue
        if ch == "'":
            token, pos = _read_string(text, pos)
            tokens.append(token)
            continue
        if ch == '$':
            token, pos = _read_dollar_token(text, pos)
            tokens.append(token)
            continue
        if ch.isdigit():
            token, pos = _read_number(text, pos)
            tokens.append(token)
            continue
        if ch.isalpha() or ch == '_':
            token, pos = _read_ident(text, pos)
            tokens.append(token)
            continue
        token, pos = _read_symbol(text, pos)
        tokens.append(token)

    tokens.append(_Token('EOF', '', length))
    return tokens


def _read_string(text: str, start: int) -> tuple[_Token, int]:
    pos = start + 1
    chars: list[str] = []
    while pos < len(text):
        ch = text[pos]
        if ch == '\\' and pos + 1 < len(text) and text[pos + 1] in ("'", '\\'):
            chars.append(text[pos + 1])
            pos += 2
            continue
        if ch == "'":
            return _Token('STRING', ''.join(chars), start), pos + 1
        chars.append(ch)
        pos += 1
    raise ValueError(f'Unterminated string literal at position {start}')


def _read_dollar_token(text: str, start: int) -> tuple[_Token, int]:
    pos = start + 1
    if text[pos:pos + 3].lower() == 'cur' and (pos + 3 == len(text) or not text[pos + 3].isalnum()):
        return _Token('CURRENT', '$Cur', start), pos + 3
    digits_start = pos
    while pos < len(text) and text[pos].isdigit():
        pos += 1
    if pos == digits_start:
        raise ValueError(f"Invalid '$' reference at position {start}")
    num = int(text[digits_start:pos])
    if num < 1:
        raise ValueError(f'Source references must start at $1 (got ${num})')
    return _Token('SOURCE_REF', f'${num}', start), pos


def _read_number(text: str, start: int) -> tuple[_Token, int]:
    pos = start
    while pos < len(text) and text[pos].isdigit():
        pos += 1
    if pos < len(text) and text[pos] == '.':
        pos += 1
        frac_start = pos
        while pos < len(text) and text[pos].isdigit():
            pos += 1
        if pos == frac_start:
            raise ValueError(f'Invalid decimal number at position {start}')
    return _Token('NUMBER', text[start:pos], start), pos


def _read_ident(text: str, start: int) -> tuple[_Token, int]:
    pos = start
    while pos < len(text) and (text[pos].isalnum() or text[pos] == '_'):
        pos += 1
    return _Token('IDENT', text[start:pos], start), pos


def _read_symbol(text: str, pos: int) -> tuple[_Token, int]:
    single_map = {'(': 'LPAREN', ')': 'RPAREN', ',': 'COMMA', '%': 'PERCENT'}
    ch = text[pos]
    if ch in single_map:
        return _Token(single_map[ch], ch, pos), pos + 1
    two = text[pos:pos + 2]
    if two in _TWO_CHAR_OPS:
        return _Token('OP', two, pos), pos + 2
    if ch in _SINGLE_CHAR_OPS:
        return _Token('OP', ch, pos), pos + 1
    raise ValueError(f"Unexpected character '{ch}' at position {pos}")


def _split_top_level_args(tokens: list[_Token]) -> list[list[_Token]]:
    """Split a token list (ending in EOF) on top-level commas, respecting parentheses."""
    real = [tok for tok in tokens if tok.kind != 'EOF']
    if not real:
        return []

    args: list[list[_Token]] = []
    current: list[_Token] = []
    depth = 0

    for tok in real:
        if tok.kind == 'LPAREN':
            depth += 1
            current.append(tok)
        elif tok.kind == 'RPAREN':
            depth -= 1
            if depth < 0:
                raise ValueError(f'Unexpected closing parenthesis at position {tok.pos}')
            current.append(tok)
        elif tok.kind == 'COMMA' and depth == 0:
            if not current:
                raise ValueError(f'Empty argument before comma at position {tok.pos}')
            args.append([*current, _Token('EOF', '', tok.pos)])
            current = []
        else:
            current.append(tok)

    if depth != 0:
        raise ValueError('Unclosed parenthesis in transformation logic')
    if not current:
        raise ValueError('Trailing comma in transformation logic')
    args.append([*current, _Token('EOF', '', real[-1].pos + len(real[-1].value))])
    return args


class _ExpressionParser:
    """Recursive-descent translator from token slices into v3.0 expression AST nodes."""

    def __init__(self, source_paths: list[str]):
        self._source_paths = source_paths

    def parse_rule_body(
        self,
        canonical: str,
        tokens: list[_Token],
        *,
        depth: int,
    ) -> tuple[MappingExpression, DataType, bool]:
        if depth > MAX_EXPRESSION_DEPTH:
            raise ValueError(f'Expression exceeds maximum nesting depth of {MAX_EXPRESSION_DEPTH}')

        if canonical == 'FIXED':
            expr, dtype = self._parse_fixed(tokens)
            return expr, dtype, False
        if canonical == 'CONCAT':
            return self._parse_concat(tokens, depth)
        if canonical == 'FALLBACK':
            return self._parse_fallback(tokens, depth)
        if canonical in _TEMPORAL_COMPONENTS:
            return self._parse_temporal(canonical, tokens, depth)
        if canonical == 'LOOKUP':
            return self._parse_lookup(tokens, depth)
        if canonical == 'FORM':
            return self._parse_form(tokens, depth)
        raise ValueError(f"Unsupported rule operator '{canonical}'")

    def parse_single_value(
        self,
        tokens: list[_Token],
        *,
        depth: int,
        allow_current: bool = False,
    ) -> tuple[MappingExpression, DataType]:
        """Parse one standalone value: $N, $Cur, literal, or nested operator call."""
        if depth > MAX_EXPRESSION_DEPTH:
            raise ValueError(f'Expression exceeds maximum nesting depth of {MAX_EXPRESSION_DEPTH}')

        real = [tok for tok in tokens if tok.kind != 'EOF']
        if not real:
            raise ValueError('Expected an expression argument')

        if len(real) == 1:
            return self._parse_atom(real[0], allow_current=allow_current)

        if len(real) == 2 and real[0].kind == 'OP' and real[0].value in ('+', '-') and real[1].kind == 'NUMBER':
            return self._parse_signed_number(real[0].value, real[1].value)

        if real[0].kind == 'IDENT' and real[1].kind == 'LPAREN':
            close_idx = _find_matching_paren(tokens, 1)
            if close_idx != len(real) - 1:
                raise ValueError(f"Unexpected token '{real[close_idx + 1].value}' after operator call")
            op_name = real[0].value.upper()
            if op_name not in _NESTABLE_OPERATORS:
                raise ValueError(f"Unsupported nested operator '{real[0].value}'")
            canonical = _RULE_ALIASES[op_name]
            inner = [*tokens[2:close_idx], _Token('EOF', '', tokens[close_idx].pos)]
            expr, dtype, _ = self.parse_rule_body(canonical, inner, depth=depth + 1)
            return expr, dtype

        raise ValueError(f"Invalid expression syntax near '{real[0].value}'")

    def _parse_atom(self, token: _Token, *, allow_current: bool) -> tuple[MappingExpression, DataType]:
        if token.kind == 'SOURCE_REF':
            return FieldExpression(path=self._resolve_source_ref(token.value)), 'S'
        if token.kind == 'CURRENT':
            if not allow_current:
                raise ValueError('$Cur is only supported inside DATE, TIME and DATETIME rules')
            return CurrentDateTimeExpression(), 'S'
        if token.kind == 'STRING':
            return ConstantExpression(value=token.value, data_type='S'), 'S'
        if token.kind == 'NUMBER':
            return self._parse_signed_number('', token.value)
        raise ValueError(f"Unexpected token '{token.value}' at position {token.pos}")

    def _parse_signed_number(self, sign: str, raw: str) -> tuple[ConstantExpression, DataType]:
        combined = f'{sign}{raw}'
        if '.' in raw:
            return ConstantExpression(value=float(combined), data_type='F'), 'F'
        return ConstantExpression(value=int(combined), data_type='I'), 'I'

    def _resolve_source_ref(self, ref: str) -> str:
        index = int(ref[1:])
        if index < 1 or index > len(self._source_paths):
            raise ValueError(
                f'Source reference {ref} out of range (row defines {len(self._source_paths)} source path(s))'
            )
        return self._source_paths[index - 1]

    def _parse_fixed(self, tokens: list[_Token]) -> tuple[ConstantExpression, DataType]:
        args = _split_top_level_args(tokens)
        if len(args) != 2:
            raise ValueError('FIXED requires exactly 2 arguments: <value>, <S|I|F>')

        type_tokens = [tok for tok in args[1] if tok.kind != 'EOF']
        if len(type_tokens) != 1 or type_tokens[0].kind != 'IDENT':
            raise ValueError('FIXED second argument must be a data type code: S, I or F')
        dtype = _DATA_TYPES.get(type_tokens[0].value.upper())
        if dtype is None:
            raise ValueError(f"Invalid FIXED data type '{type_tokens[0].value}' (expected S, I or F)")

        val_tokens = [tok for tok in args[0] if tok.kind != 'EOF']
        value = self._coerce_fixed_value(val_tokens, dtype)
        return ConstantExpression(value=value, data_type=dtype), dtype

    def _coerce_fixed_value(self, val_tokens: list[_Token], dtype: DataType) -> str | int | float:
        if dtype == 'S':
            if len(val_tokens) == 1 and val_tokens[0].kind == 'STRING':
                return val_tokens[0].value
            raise ValueError("FIXED with type 'S' requires a single-quoted string value")

        sign = ''
        if len(val_tokens) == 2 and val_tokens[0].kind == 'OP' and val_tokens[0].value in ('+', '-'):
            sign = val_tokens[0].value
            num_tok = val_tokens[1]
        elif len(val_tokens) == 1:
            num_tok = val_tokens[0]
        else:
            raise ValueError(f"FIXED with type '{dtype}' requires a numeric literal")

        if num_tok.kind != 'NUMBER':
            raise ValueError(f"FIXED with type '{dtype}' requires a numeric literal (got '{num_tok.value}')")
        if dtype == 'I':
            if '.' in num_tok.value:
                raise ValueError(f"FIXED with type 'I' requires an integer (got '{sign}{num_tok.value}')")
            return int(f'{sign}{num_tok.value}')
        return float(f'{sign}{num_tok.value}')

    def _parse_concat(self, tokens: list[_Token], depth: int) -> tuple[ConcatExpression, DataType, bool]:
        args = _split_top_level_args(tokens)
        if not args:
            raise ValueError('CONCAT requires at least 1 argument')

        parts: list[ConcatPart] = []
        has_nested = False
        for position, arg_tokens in enumerate(args, start=1):
            value_tokens, separator = _split_percent_suffix(arg_tokens, expect_string=True)
            source_expr, _ = self.parse_single_value(value_tokens, depth=depth + 1)
            if not _is_leaf_expression(source_expr):
                has_nested = True
            parts.append(ConcatPart(position=position, separator=separator, source=source_expr))

        return ConcatExpression(parts=parts), 'S', has_nested

    def _parse_fallback(self, tokens: list[_Token], depth: int) -> tuple[FallbackExpression, DataType, bool]:
        args = _split_top_level_args(tokens)
        if len(args) < 2:
            raise ValueError('FALLBACK requires at least 2 candidates')

        candidates: list[FallbackCandidate] = []
        has_nested = False
        dtypes: set[DataType] = set()
        for priority, arg_tokens in enumerate(args, start=1):
            source_expr, dtype = self.parse_single_value(arg_tokens, depth=depth + 1)
            if not _is_leaf_expression(source_expr):
                has_nested = True
            dtypes.add(dtype)
            candidates.append(FallbackCandidate(priority=priority, source=source_expr))

        inferred_type: DataType = next(iter(dtypes)) if len(dtypes) == 1 else 'S'
        return FallbackExpression(candidates=candidates), inferred_type, has_nested

    def _parse_temporal(
        self,
        canonical: str,
        tokens: list[_Token],
        depth: int,
    ) -> tuple[DateExpression | TimeExpression | DateTimeExpression, DataType, bool]:
        args = _split_top_level_args(tokens)
        if not args:
            raise ValueError(f'{canonical} requires at least 1 component argument')

        allowed = _TEMPORAL_COMPONENTS[canonical]
        seen: set[str] = set()
        parts: list[TemporalPart] = []
        has_nested = False

        for arg_tokens in args:
            value_tokens, component = _split_percent_suffix(arg_tokens, expect_string=False)
            if not component:
                raise ValueError(f'{canonical} argument must specify a component using % (e.g. $1%Y)')
            if component not in allowed:
                raise ValueError(
                    f"Invalid component '%{component}' for {canonical} (expected one of {sorted(allowed)})"
                )
            if component in seen:
                raise ValueError(f"Duplicate component '%{component}' in {canonical}")
            seen.add(component)

            source_expr, _ = self.parse_single_value(value_tokens, depth=depth + 1, allow_current=True)
            if not _is_leaf_expression(source_expr):
                has_nested = True
            parts.append(TemporalPart(component=component, source=source_expr))

        expr_cls = {'DATE': DateExpression, 'TIME': TimeExpression, 'DATETIME': DateTimeExpression}[canonical]
        return expr_cls(parts=parts), 'S', has_nested

    def _parse_lookup(self, tokens: list[_Token], depth: int) -> tuple[LookupExpression, DataType, bool]:
        args = _split_top_level_args(tokens)
        if len(args) not in (2, 3):
            raise ValueError("LOOKUP requires 2 or 3 arguments: <source>, '<table_name>'[, '<default>']")

        source_expr, _ = self.parse_single_value(args[0], depth=depth + 1)
        has_nested = not _is_leaf_expression(source_expr)

        table_tokens = [tok for tok in args[1] if tok.kind != 'EOF']
        if len(table_tokens) != 1 or table_tokens[0].kind != 'STRING' or not table_tokens[0].value.strip():
            raise ValueError('LOOKUP table name must be a non-empty single-quoted string')
        table_name = table_tokens[0].value

        default_val: str | None = None
        if len(args) == 3:
            default_tokens = [tok for tok in args[2] if tok.kind != 'EOF']
            if len(default_tokens) != 1 or default_tokens[0].kind != 'STRING':
                raise ValueError('LOOKUP default value must be a single-quoted string')
            default_val = default_tokens[0].value

        return LookupExpression(source=source_expr, table=table_name, default=default_val), 'S', has_nested

    def _parse_form(self, tokens: list[_Token], depth: int) -> tuple[FormulaExpression, DataType, bool]:
        args = _split_top_level_args(tokens)
        if not args or len(args) > 2:
            raise ValueError('FORM requires a formula expression and optional data type (S, I or F)')

        dtype: DataType = 'F'
        if len(args) == 2:
            type_tokens = [tok for tok in args[1] if tok.kind != 'EOF']
            if len(type_tokens) != 1 or type_tokens[0].kind != 'IDENT':
                raise ValueError('FORM optional second argument must be a data type code: S, I or F')
            parsed_dtype = _DATA_TYPES.get(type_tokens[0].value.upper())
            if parsed_dtype is None:
                raise ValueError(f"Invalid FORM data type '{type_tokens[0].value}' (expected S, I or F)")
            dtype = parsed_dtype

        formula_tokens = args[0]
        real_formula = [tok for tok in formula_tokens if tok.kind != 'EOF']
        if len(real_formula) == 1 and real_formula[0].kind == 'STRING':
            # Rule Types row 22 allows FORM('expression')
            formula_tokens = _tokenize(real_formula[0].value)

        variables: dict[str, MappingExpression] = {}
        state = _FormulaRewriteState(variables=variables)
        formula_str = self._rewrite_formula_tokens(formula_tokens, state, depth=depth + 1)
        if not formula_str.strip():
            raise ValueError('FORM expression must not be empty')

        return (
            FormulaExpression(formula=formula_str, data_type=dtype, variables=variables),
            dtype,
            state.has_nested,
        )

    def _rewrite_formula_tokens(
        self,
        tokens: list[_Token],
        state: _FormulaRewriteState,
        *,
        depth: int,
    ) -> str:
        """Validate formula token structure, rewrite $N and nested operators into variables."""
        real = [tok for tok in tokens if tok.kind != 'EOF']
        if not real:
            raise ValueError('Empty expression inside FORM')

        pieces: list[str] = []
        expect_operand = True
        idx = 0

        while idx < len(real):
            tok = real[idx]
            if expect_operand:
                piece, next_idx, expect_operand = self._consume_formula_operand(real, idx, state, depth)
                pieces.append(piece)
                idx = next_idx
            else:
                if tok.kind == 'OP' and tok.value in _BINARY_OPS:
                    pieces.append(f' {tok.value} ')
                    expect_operand = True
                    idx += 1
                elif tok.kind == 'PERCENT':
                    pieces.append(' % ')
                    expect_operand = True
                    idx += 1
                else:
                    raise ValueError(f"Unexpected token '{tok.value}' in FORM expression at position {tok.pos}")

        if expect_operand:
            raise ValueError('Incomplete FORM expression (expected operand at end)')
        return ''.join(pieces)

    def _consume_formula_operand(
        self,
        real: list[_Token],
        idx: int,
        state: _FormulaRewriteState,
        depth: int,
    ) -> tuple[str, int, bool]:
        tok = real[idx]
        if tok.kind == 'OP' and tok.value in _UNARY_OPS:
            return tok.value, idx + 1, True

        if tok.kind == 'LPAREN':
            close_idx = _find_matching_paren(real, idx)
            inner = [*real[idx + 1:close_idx], _Token('EOF', '', real[close_idx].pos)]
            rewritten = self._rewrite_formula_tokens(inner, state, depth=depth + 1)
            return f'({rewritten})', close_idx + 1, False

        if tok.kind == 'SOURCE_REF':
            var_name = f'v{tok.value[1:]}'
            if var_name not in state.variables:
                state.variables[var_name] = FieldExpression(path=self._resolve_source_ref(tok.value))
            return var_name, idx + 1, False

        if tok.kind == 'NUMBER':
            return tok.value, idx + 1, False

        if tok.kind == 'STRING':
            escaped = tok.value.replace('\\', '\\\\').replace("'", "\\'")
            return f"'{escaped}'", idx + 1, False

        if tok.kind == 'IDENT':
            return self._consume_formula_ident(real, idx, state, depth)

        raise ValueError(f"Unexpected token '{tok.value}' in FORM expression at position {tok.pos}")

    def _consume_formula_ident(
        self,
        real: list[_Token],
        idx: int,
        state: _FormulaRewriteState,
        depth: int,
    ) -> tuple[str, int, bool]:
        tok = real[idx]
        upper = tok.value.upper()
        if idx + 1 < len(real) and real[idx + 1].kind == 'LPAREN':
            close_idx = _find_matching_paren(real, idx + 1)
            call_inner = [*real[idx + 2:close_idx], _Token('EOF', '', real[close_idx].pos)]
            if upper in _NESTABLE_OPERATORS:
                canonical = _RULE_ALIASES[upper]
                nested_expr, _, _ = self.parse_rule_body(canonical, call_inner, depth=depth + 1)
                state.expr_counter += 1
                var_name = f'expr{state.expr_counter}'
                state.variables[var_name] = nested_expr
                state.has_nested = True
                return var_name, close_idx + 1, False

            # EvalEx function call such as IF(...), ROUND(...), ABS(...), MIN(...), MAX(...)
            fn_args = _split_top_level_args(call_inner)
            rewritten_args = [self._rewrite_formula_tokens(arg, state, depth=depth + 1) for arg in fn_args]
            return f"{tok.value}({', '.join(rewritten_args)})", close_idx + 1, False

        if upper in _BOOLEAN_LITERALS:
            return tok.value, idx + 1, False

        raise ValueError(f"Unknown identifier '{tok.value}' in FORM expression (use $1, $2, ... for source fields)")


@dataclass
class _FormulaRewriteState:
    variables: dict[str, MappingExpression]
    expr_counter: int = 0
    has_nested: bool = False


def _split_percent_suffix(tokens: list[_Token], *, expect_string: bool) -> tuple[list[_Token], str]:
    """Split a top-level ``<expr>%<suffix>`` token slice into ``(expr_tokens, suffix)``."""
    real = [tok for tok in tokens if tok.kind != 'EOF']
    depth = 0
    percent_idx: int | None = None

    for idx, tok in enumerate(real):
        if tok.kind == 'LPAREN':
            depth += 1
        elif tok.kind == 'RPAREN':
            depth -= 1
        elif tok.kind == 'PERCENT' and depth == 0:
            if percent_idx is not None:
                raise ValueError(f"Multiple '%' separators in single argument at position {tok.pos}")
            percent_idx = idx

    if percent_idx is None:
        return tokens, ''

    left = [*real[:percent_idx], _Token('EOF', '', real[percent_idx].pos)]
    right = real[percent_idx + 1:]
    if len(right) != 1:
        raise ValueError("Expected single value after '%' operator")

    suffix_tok = right[0]
    if expect_string:
        if suffix_tok.kind != 'STRING':
            raise ValueError(f"CONCAT separator after '%' must be a single-quoted string (got '{suffix_tok.value}')")
        return left, suffix_tok.value

    if suffix_tok.kind != 'IDENT':
        raise ValueError(f"Date/time component after '%' must be a component code (got '{suffix_tok.value}')")
    return left, suffix_tok.value


def _is_leaf_expression(expr: MappingExpression) -> bool:
    return isinstance(expr, (FieldExpression, ConstantExpression, CurrentDateTimeExpression))
