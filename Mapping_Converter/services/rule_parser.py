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
    DataType,
    FieldExpression,
    MappingExpression,
)
from services.expression_parser import (
    MAX_EXPRESSION_DEPTH,
    NESTABLE_OPERATORS,
    RULE_ALIASES,
    ExpressionParser,
)
from services.rule_tokenizer import (
    Token,
    find_matching_paren,
    normalize_quotes,
    tokenize,
)

__all__ = ['MAX_EXPRESSION_DEPTH', 'ParsedRule', 'normalize_rule_type', 'parse_mapping_rule']


@dataclass(frozen=True)
class ParsedRule:
    """Normalized rule produced from one Excel mapping row."""

    mapping_type: str
    data_type: DataType
    expression: MappingExpression


def normalize_rule_type(raw_rule_type: str | None) -> str:
    """Normalize a rule type name (case-insensitive) and reject unknown values."""
    cleaned = (raw_rule_type or '').strip().upper()
    if not cleaned:
        raise ValueError('Missing required rule type')
    canonical = RULE_ALIASES.get(cleaned)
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
    logic = normalize_quotes((transformation_logic or '').strip())

    if canonical == 'BLANK':
        _validate_blank_logic(logic)
        return None

    if canonical == 'MANY':
        return _parse_many_rule(logic, source_paths, target_paths)

    if not target_paths:
        raise ValueError(f'{canonical} requires a target path')
    if len(target_paths) > 1:
        raise ValueError(
            f'{canonical} accepts only one target path (got {len(target_paths)}; use MANY for multiple targets)'
        )

    if canonical in ('DIRECT', 'LOOP'):
        return _parse_direct_or_loop(canonical, logic, source_paths)

    if not logic:
        raise ValueError(f'{canonical} requires transformation logic')

    tokens = tokenize(logic)
    inner_tokens = _unwrap_outer_operator(canonical, tokens)
    parser = ExpressionParser(source_paths)
    expr, data_type, is_nested = parser.parse_rule_body(canonical, inner_tokens, depth=0)

    return ParsedRule(
        mapping_type=_resolve_mapping_type(canonical, is_nested),
        data_type=data_type,
        expression=expr,
    )


def _validate_blank_logic(logic: str) -> None:
    if not logic:
        return
    tokens = tokenize(logic)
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
        tokens = tokenize(logic)
        inner = _unwrap_outer_operator(canonical, tokens)
        non_eof = [tok for tok in inner if tok.kind != 'EOF']
        if non_eof and not (len(non_eof) == 1 and non_eof[0].kind == 'SOURCE_REF' and non_eof[0].value == '$1'):
            raise ValueError(f"Unexpected transformation logic for {canonical}: '{logic}'")

    return ParsedRule(
        mapping_type='1:1' if canonical == 'DIRECT' else 'LOOP',
        data_type='S',
        expression=FieldExpression(path=source_paths[0]),
    )


def _parse_many_rule(logic: str, source_paths: list[str], target_paths: list[str]) -> ParsedRule:
    if len(target_paths) < 2:
        raise ValueError(f'MANY requires at least 2 target paths (got {len(target_paths)})')

    if not logic:
        if len(source_paths) != 1:
            raise ValueError(
                f'MANY without transformation logic requires exactly 1 source path (got {len(source_paths)})'
            )
        return ParsedRule(mapping_type='1:N', data_type='S', expression=FieldExpression(path=source_paths[0]))

    tokens = tokenize(logic)
    inner = _unwrap_outer_operator('MANY', tokens, allow_any_nested=True)
    if not any(tok.kind != 'EOF' for tok in inner):
        if len(source_paths) != 1:
            raise ValueError(
                f'MANY() requires exactly 1 source path (got {len(source_paths)})'
            )
        return ParsedRule(mapping_type='1:N', data_type='S', expression=FieldExpression(path=source_paths[0]))

    parser = ExpressionParser(source_paths)
    expr, data_type = parser.parse_single_value(inner, depth=0)

    return ParsedRule(
        mapping_type='1:N' if isinstance(expr, FieldExpression) else 'COMPOSITE',
        data_type=data_type,
        expression=expr,
    )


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
    tokens: list[Token],
    *,
    allow_any_nested: bool = False,
) -> list[Token]:
    """Unwrap an outer ``OP(...)`` call if it spans the entire expression."""
    if len(tokens) < 4 or tokens[0].kind != 'IDENT' or tokens[1].kind != 'LPAREN':
        return tokens

    close_idx = find_matching_paren(tokens, 1)
    if close_idx != len(tokens) - 2:
        return tokens

    outer_name = tokens[0].value.upper()
    outer_canonical = RULE_ALIASES.get(outer_name)

    if outer_canonical == canonical:
        return [*tokens[2:close_idx], Token('EOF', '', tokens[close_idx].pos)]
    if allow_any_nested and outer_name in NESTABLE_OPERATORS:
        return tokens
    if canonical == 'FORM' and outer_name not in RULE_ALIASES:
        return tokens
    if outer_canonical is not None and outer_canonical != canonical:
        raise ValueError(
            f"Transformation logic operator '{tokens[0].value}' does not match rule type '{canonical}'"
        )
    return tokens
