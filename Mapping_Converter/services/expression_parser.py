"""Recursive-descent expression AST parser for standardized Excel mapping rules."""
from __future__ import annotations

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
    LookupExpression,
    MappingExpression,
    TemporalPart,
    TimeExpression,
)
from services.formula_parser import parse_formula_rule
from services.rule_tokenizer import (
    Token,
    find_matching_paren,
    split_percent_suffix,
    split_top_level_args,
)

MAX_EXPRESSION_DEPTH = 32

RULE_ALIASES: dict[str, str] = {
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

NESTABLE_OPERATORS = frozenset({
    'FIXED', 'DATE', 'TIME', 'DATETIME', 'CONCAT', 'FALLBACK', 'COND', 'FORM', 'LOOKUP',
})

_TEMPORAL_COMPONENTS: dict[str, frozenset[str]] = {
    'DATE': frozenset({'Y', 'm', 'd'}),
    'TIME': frozenset({'H', 'M', 'S'}),
    'DATETIME': frozenset({'Y', 'm', 'd', 'H', 'M', 'S'}),
}
_DATA_TYPES: dict[str, DataType] = {'S': 'S', 'I': 'I', 'F': 'F'}


class ExpressionParser:
    """Recursive-descent translator from token slices into v3.0 expression AST nodes."""

    max_depth: int = MAX_EXPRESSION_DEPTH

    def __init__(self, source_paths: list[str]):
        self._source_paths = source_paths

    def parse_rule_body(
        self,
        canonical: str,
        tokens: list[Token],
        *,
        depth: int,
        allow_current: bool = False,
    ) -> tuple[MappingExpression, DataType, bool]:
        if depth > MAX_EXPRESSION_DEPTH:
            raise ValueError(f'Expression exceeds maximum nesting depth of {MAX_EXPRESSION_DEPTH}')

        if canonical == 'FIXED':
            expr, dtype = self._parse_fixed(tokens)
            return expr, dtype, False
        if canonical == 'CONCAT':
            return self._parse_concat(tokens, depth, allow_current=allow_current)
        if canonical == 'FALLBACK':
            return self._parse_fallback(tokens, depth, allow_current=allow_current)
        if canonical in _TEMPORAL_COMPONENTS:
            return self._parse_temporal(canonical, tokens, depth)
        if canonical == 'LOOKUP':
            return self._parse_lookup(tokens, depth, allow_current=allow_current)
        if canonical == 'FORM':
            return parse_formula_rule(tokens, self, depth=depth)
        raise ValueError(f"Unsupported rule operator '{canonical}'")

    def parse_single_value(
        self,
        tokens: list[Token],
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
            close_idx = find_matching_paren(tokens, 1)
            if close_idx != len(real) - 1:
                raise ValueError(f"Unexpected token '{real[close_idx + 1].value}' after operator call")
            op_name = real[0].value.upper()
            if op_name not in NESTABLE_OPERATORS:
                raise ValueError(f"Unsupported nested operator '{real[0].value}'")
            canonical = RULE_ALIASES[op_name]
            inner = [*tokens[2:close_idx], Token('EOF', '', tokens[close_idx].pos)]
            expr, dtype, _ = self.parse_rule_body(
                canonical, inner, depth=depth + 1, allow_current=allow_current
            )
            return expr, dtype

        raise ValueError(f"Invalid expression syntax near '{real[0].value}'")

    def _parse_atom(self, token: Token, *, allow_current: bool) -> tuple[MappingExpression, DataType]:
        if token.kind == 'SOURCE_REF':
            return FieldExpression(path=self.resolve_source_ref(token.value)), 'S'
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

    def resolve_source_ref(self, ref: str) -> str:
        index = int(ref[1:])
        if index < 1 or index > len(self._source_paths):
            raise ValueError(
                f'Source reference {ref} out of range (row defines {len(self._source_paths)} source path(s))'
            )
        return self._source_paths[index - 1]

    def parse_nested_form_operator(
        self,
        operator_name: str,
        tokens: list[Token],
        *,
        depth: int,
    ) -> MappingExpression | None:
        upper = operator_name.upper()
        if upper in NESTABLE_OPERATORS:
            nested_expr, _, _ = self.parse_rule_body(RULE_ALIASES[upper], tokens, depth=depth)
            return nested_expr
        if upper in RULE_ALIASES:
            raise ValueError(f"Unsupported nested operator '{operator_name}' in FORM expression")
        return None

    def _parse_fixed(self, tokens: list[Token]) -> tuple[ConstantExpression, DataType]:
        args = split_top_level_args(tokens)
        if len(args) != 2:
            raise ValueError('FIXED requires exactly 2 arguments: <value>, <S|I|F>')

        type_tokens = [tok for tok in args[1] if tok.kind != 'EOF']
        if len(type_tokens) != 1 or type_tokens[0].kind != 'IDENT':
            raise ValueError('FIXED second argument must be a data type code: S, I or F')
        dtype = _DATA_TYPES.get(type_tokens[0].value.upper())
        if dtype is None:
            raise ValueError(f"Invalid FIXED data type '{type_tokens[0].value}' (expected S, I or F)")

        val_tokens = [tok for tok in args[0] if tok.kind != 'EOF']
        return ConstantExpression(value=self._coerce_fixed_value(val_tokens, dtype), data_type=dtype), dtype

    def _coerce_fixed_value(self, val_tokens: list[Token], dtype: DataType) -> str | int | float:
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

    def _parse_concat(
        self,
        tokens: list[Token],
        depth: int,
        *,
        allow_current: bool = False,
    ) -> tuple[ConcatExpression, DataType, bool]:
        args = split_top_level_args(tokens)
        if not args:
            raise ValueError('CONCAT requires at least 1 argument')

        parts: list[ConcatPart] = []
        has_nested = False
        for position, arg_tokens in enumerate(args, start=1):
            value_tokens, separator = split_percent_suffix(arg_tokens, expect_string=True)
            source_expr, _ = self.parse_single_value(value_tokens, depth=depth + 1, allow_current=allow_current)
            if not _is_leaf_expression(source_expr):
                has_nested = True
            parts.append(ConcatPart(position=position, separator=separator, source=source_expr))

        return ConcatExpression(parts=parts), 'S', has_nested

    def _parse_fallback(
        self,
        tokens: list[Token],
        depth: int,
        *,
        allow_current: bool = False,
    ) -> tuple[FallbackExpression, DataType, bool]:
        args = split_top_level_args(tokens)
        if len(args) < 2:
            raise ValueError('FALLBACK requires at least 2 candidates')

        candidates: list[FallbackCandidate] = []
        has_nested = False
        dtypes: set[DataType] = set()
        for priority, arg_tokens in enumerate(args, start=1):
            source_expr, dtype = self.parse_single_value(arg_tokens, depth=depth + 1, allow_current=allow_current)
            if not _is_leaf_expression(source_expr):
                has_nested = True
            dtypes.add(dtype)
            candidates.append(FallbackCandidate(priority=priority, source=source_expr))

        inferred_type: DataType = next(iter(dtypes)) if len(dtypes) == 1 else 'S'
        return FallbackExpression(candidates=candidates), inferred_type, has_nested

    def _parse_temporal(
        self,
        canonical: str,
        tokens: list[Token],
        depth: int,
    ) -> tuple[DateExpression | TimeExpression | DateTimeExpression, DataType, bool]:
        args = split_top_level_args(tokens)
        if not args:
            raise ValueError(f'{canonical} requires at least 1 component argument')

        allowed = _TEMPORAL_COMPONENTS[canonical]
        seen: set[str] = set()
        parts: list[TemporalPart] = []
        has_nested = False

        for arg_tokens in args:
            value_tokens, component = split_percent_suffix(arg_tokens, expect_string=False)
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

    def _parse_lookup(
        self,
        tokens: list[Token],
        depth: int,
        *,
        allow_current: bool = False,
    ) -> tuple[LookupExpression, DataType, bool]:
        args = split_top_level_args(tokens)
        if len(args) not in (2, 3):
            raise ValueError("LOOKUP requires 2 or 3 arguments: <source>, '<table_name>'[, '<default>']")

        source_expr, _ = self.parse_single_value(args[0], depth=depth + 1, allow_current=allow_current)
        has_nested = not _is_leaf_expression(source_expr)

        table_tokens = [tok for tok in args[1] if tok.kind != 'EOF']
        if len(table_tokens) != 1 or table_tokens[0].kind != 'STRING' or not table_tokens[0].value.strip():
            raise ValueError('LOOKUP table name must be a non-empty single-quoted string')

        default_val: str | None = None
        if len(args) == 3:
            default_tokens = [tok for tok in args[2] if tok.kind != 'EOF']
            if len(default_tokens) != 1 or default_tokens[0].kind != 'STRING':
                raise ValueError('LOOKUP default value must be a single-quoted string')
            default_val = default_tokens[0].value

        return LookupExpression(source=source_expr, table=table_tokens[0].value, default=default_val), 'S', has_nested


def _is_leaf_expression(expr: MappingExpression) -> bool:
    return isinstance(expr, (FieldExpression, ConstantExpression, CurrentDateTimeExpression))
