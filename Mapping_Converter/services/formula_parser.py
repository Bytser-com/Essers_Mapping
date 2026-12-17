"""Parse and rewrite FORM (arithmetic + EvalEx) mapping expressions into v3.0 AST nodes."""
from __future__ import annotations

from dataclasses import dataclass
from typing import Protocol

from scripts.mapping_expressions import (
    DataType,
    FieldExpression,
    FormulaExpression,
    MappingExpression,
)
from services.rule_tokenizer import (
    Token,
    find_matching_paren,
    split_top_level_args,
    tokenize,
)

_DATA_TYPES: dict[str, DataType] = {'S': 'S', 'I': 'I', 'F': 'F'}
_BOOLEAN_LITERALS = frozenset({'TRUE', 'FALSE'})
_BINARY_OPS = frozenset({'+', '-', '*', '/', '%', '^', '==', '!=', '<', '>', '<=', '>=', '&&', '||'})
_UNARY_OPS = frozenset({'+', '-', '!'})


class FormulaContext(Protocol):
    """Parser callbacks needed while rewriting a FORM expression."""

    max_depth: int

    def resolve_source_ref(self, ref: str) -> str:
        """Resolve a ``$N`` source reference to its normalized XML path."""

    def parse_nested_form_operator(
        self,
        operator_name: str,
        tokens: list[Token],
        *,
        depth: int,
    ) -> MappingExpression | None:
        """Parse a nested mapping operator inside FORM, or return ``None`` for EvalEx functions."""


@dataclass
class _FormulaRewriteState:
    variables: dict[str, MappingExpression]
    expr_counter: int = 0
    has_nested: bool = False


def parse_formula_rule(
    tokens: list[Token],
    context: FormulaContext,
    *,
    depth: int,
) -> tuple[FormulaExpression, DataType, bool]:
    """Parse a FORM rule body into a ``FormulaExpression`` and resolved variable map."""
    args = split_top_level_args(tokens)
    if not args or len(args) > 2:
        raise ValueError('FORM requires a formula expression and optional data type (S, I or F)')

    dtype = _parse_optional_data_type(args[1]) if len(args) == 2 else 'F'

    formula_tokens = args[0]
    real_formula = [tok for tok in formula_tokens if tok.kind != 'EOF']
    if len(real_formula) == 1 and real_formula[0].kind == 'STRING':
        formula_tokens = tokenize(real_formula[0].value)

    variables: dict[str, MappingExpression] = {}
    state = _FormulaRewriteState(variables=variables)
    formula_str = _rewrite_formula_tokens(formula_tokens, context, state, depth=depth + 1)
    if not formula_str.strip():
        raise ValueError('FORM expression must not be empty')

    return (
        FormulaExpression(formula=formula_str, data_type=dtype, variables=variables),
        dtype,
        state.has_nested,
    )


def _parse_optional_data_type(tokens: list[Token]) -> DataType:
    type_tokens = [tok for tok in tokens if tok.kind != 'EOF']
    if len(type_tokens) != 1 or type_tokens[0].kind != 'IDENT':
        raise ValueError('FORM optional second argument must be a data type code: S, I or F')
    parsed_dtype = _DATA_TYPES.get(type_tokens[0].value.upper())
    if parsed_dtype is None:
        raise ValueError(f"Invalid FORM data type '{type_tokens[0].value}' (expected S, I or F)")
    return parsed_dtype


def _rewrite_formula_tokens(
    tokens: list[Token],
    context: FormulaContext,
    state: _FormulaRewriteState,
    *,
    depth: int,
) -> str:
    """Validate formula token structure, rewrite $N and nested operators into variables."""
    if depth > context.max_depth:
        raise ValueError(f'Expression exceeds maximum nesting depth of {context.max_depth}')

    real = [tok for tok in tokens if tok.kind != 'EOF']
    if not real:
        raise ValueError('Empty expression inside FORM')

    pieces: list[str] = []
    expect_operand = True
    idx = 0

    while idx < len(real):
        tok = real[idx]
        if expect_operand:
            piece, next_idx, expect_operand = _consume_formula_operand(real, idx, context, state, depth)
            pieces.append(piece)
            idx = next_idx
        elif tok.kind == 'OP' and tok.value in _BINARY_OPS:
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
    real: list[Token],
    idx: int,
    context: FormulaContext,
    state: _FormulaRewriteState,
    depth: int,
) -> tuple[str, int, bool]:
    tok = real[idx]
    if tok.kind == 'OP' and tok.value in _UNARY_OPS:
        return tok.value, idx + 1, True
    if tok.kind == 'LPAREN':
        close_idx = find_matching_paren(real, idx)
        inner = [*real[idx + 1:close_idx], Token('EOF', '', real[close_idx].pos)]
        rewritten = _rewrite_formula_tokens(inner, context, state, depth=depth + 1)
        return f'({rewritten})', close_idx + 1, False
    if tok.kind == 'SOURCE_REF':
        var_name = f'v{tok.value[1:]}'
        if var_name not in state.variables:
            state.variables[var_name] = FieldExpression(path=context.resolve_source_ref(tok.value))
        return var_name, idx + 1, False
    if tok.kind == 'NUMBER':
        return tok.value, idx + 1, False
    if tok.kind == 'STRING':
        escaped = tok.value.replace('\\', '\\\\').replace("'", "\\'")
        return f"'{escaped}'", idx + 1, False
    if tok.kind == 'IDENT':
        return _consume_formula_ident(real, idx, context, state, depth)
    raise ValueError(f"Unexpected token '{tok.value}' in FORM expression at position {tok.pos}")


def _consume_formula_ident(
    real: list[Token],
    idx: int,
    context: FormulaContext,
    state: _FormulaRewriteState,
    depth: int,
) -> tuple[str, int, bool]:
    tok = real[idx]
    if idx + 1 < len(real) and real[idx + 1].kind == 'LPAREN':
        close_idx = find_matching_paren(real, idx + 1)
        call_inner = [*real[idx + 2:close_idx], Token('EOF', '', real[close_idx].pos)]
        nested_expr = context.parse_nested_form_operator(tok.value, call_inner, depth=depth + 1)
        if nested_expr is not None:
            state.expr_counter += 1
            var_name = f'expr{state.expr_counter}'
            state.variables[var_name] = nested_expr
            state.has_nested = True
            return var_name, close_idx + 1, False

        fn_args = split_top_level_args(call_inner)
        rewritten_args = [_rewrite_formula_tokens(arg, context, state, depth=depth + 1) for arg in fn_args]
        return f"{tok.value}({', '.join(rewritten_args)})", close_idx + 1, False

    if tok.value.upper() in _BOOLEAN_LITERALS:
        return tok.value, idx + 1, False
    raise ValueError(f"Unknown identifier '{tok.value}' in FORM expression (use $1, $2, ... for source fields)")
