"""Deterministic tokenizer and token-stream helpers for Excel mapping rules."""
from __future__ import annotations

from dataclasses import dataclass

_TWO_CHAR_OPS = frozenset({'!=', '==', '<=', '>=', '&&', '||'})
_SINGLE_CHAR_OPS = frozenset({'+', '-', '*', '/', '^', '<', '>', '!'})


@dataclass(frozen=True)
class Token:
    """Single lexical token emitted by ``tokenize()``."""

    kind: str  # IDENT, NUMBER, STRING, SOURCE_REF, CURRENT, LPAREN, RPAREN, COMMA, PERCENT, OP, EOF
    value: str
    pos: int


def normalize_quotes(text: str) -> str:
    """Normalize typographic single quotes from Excel/Word to ASCII single quotes."""
    return text.replace('\u2018', "'").replace('\u2019', "'")


def tokenize(text: str) -> list[Token]:
    """Tokenize a standardized transformation logic string without using eval()."""
    tokens: list[Token] = []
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

    tokens.append(Token('EOF', '', length))
    return tokens


def find_matching_paren(tokens: list[Token], open_idx: int) -> int:
    """Return the index of the closing parenthesis matching ``tokens[open_idx]``."""
    depth = 0
    for idx in range(open_idx, len(tokens)):
        if tokens[idx].kind == 'LPAREN':
            depth += 1
        elif tokens[idx].kind == 'RPAREN':
            depth -= 1
            if depth == 0:
                return idx
    raise ValueError(f'Unclosed parenthesis at position {tokens[open_idx].pos}')


def split_top_level_args(tokens: list[Token]) -> list[list[Token]]:
    """Split a token list (ending in EOF) on top-level commas, respecting parentheses."""
    real = [tok for tok in tokens if tok.kind != 'EOF']
    if not real:
        return []

    args: list[list[Token]] = []
    current: list[Token] = []
    depth = 0

    for tok in real:
        if tok.kind == 'COMMA' and depth == 0:
            if not current:
                raise ValueError(f'Empty argument before comma at position {tok.pos}')
            args.append([*current, Token('EOF', '', tok.pos)])
            current = []
            continue
        depth = _update_paren_depth(depth, tok)
        current.append(tok)

    if depth != 0:
        raise ValueError('Unclosed parenthesis in transformation logic')
    if not current:
        raise ValueError('Trailing comma in transformation logic')
    args.append([*current, Token('EOF', '', real[-1].pos + len(real[-1].value))])
    return args


def _update_paren_depth(depth: int, tok: Token) -> int:
    if tok.kind == 'LPAREN':
        return depth + 1
    if tok.kind == 'RPAREN':
        if depth <= 0:
            raise ValueError(f'Unexpected closing parenthesis at position {tok.pos}')
        return depth - 1
    return depth


def split_percent_suffix(tokens: list[Token], *, expect_string: bool) -> tuple[list[Token], str]:
    """Split a top-level ``<expr>%<suffix>`` token slice into ``(expr_tokens, suffix)``."""
    real = [tok for tok in tokens if tok.kind != 'EOF']
    percent_idx = _find_top_level_percent(real)
    if percent_idx is None:
        return tokens, ''

    left = [*real[:percent_idx], Token('EOF', '', real[percent_idx].pos)]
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


def _find_top_level_percent(real: list[Token]) -> int | None:
    depth = 0
    percent_idx: int | None = None
    for idx, tok in enumerate(real):
        depth = _update_paren_depth(depth, tok)
        if tok.kind == 'PERCENT' and depth == 0:
            if percent_idx is not None:
                raise ValueError(f"Multiple '%' separators in single argument at position {tok.pos}")
            percent_idx = idx
    return percent_idx


def _read_string(text: str, start: int) -> tuple[Token, int]:
    pos = start + 1
    chars: list[str] = []
    while pos < len(text):
        ch = text[pos]
        if ch == '\\' and pos + 1 < len(text) and text[pos + 1] in ("'", '\\'):
            chars.append(text[pos + 1])
            pos += 2
            continue
        if ch == "'":
            return Token('STRING', ''.join(chars), start), pos + 1
        chars.append(ch)
        pos += 1
    raise ValueError(f'Unterminated string literal at position {start}')


def _read_dollar_token(text: str, start: int) -> tuple[Token, int]:
    pos = start + 1
    if text[pos:pos + 3].lower() == 'cur' and (pos + 3 == len(text) or not text[pos + 3].isalnum()):
        return Token('CURRENT', '$Cur', start), pos + 3
    digits_start = pos
    while pos < len(text) and text[pos].isdigit():
        pos += 1
    if pos == digits_start:
        raise ValueError(f"Invalid '$' reference at position {start}")
    num = int(text[digits_start:pos])
    if num < 1:
        raise ValueError(f'Source references must start at $1 (got ${num})')
    return Token('SOURCE_REF', f'${num}', start), pos


def _read_number(text: str, start: int) -> tuple[Token, int]:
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
    return Token('NUMBER', text[start:pos], start), pos


def _read_ident(text: str, start: int) -> tuple[Token, int]:
    pos = start
    while pos < len(text) and (text[pos].isalnum() or text[pos] == '_'):
        pos += 1
    return Token('IDENT', text[start:pos], start), pos


def _read_symbol(text: str, pos: int) -> tuple[Token, int]:
    single_map = {'(': 'LPAREN', ')': 'RPAREN', ',': 'COMMA', '%': 'PERCENT'}
    ch = text[pos]
    if ch in single_map:
        return Token(single_map[ch], ch, pos), pos + 1
    two = text[pos:pos + 2]
    if two in _TWO_CHAR_OPS:
        return Token('OP', two, pos), pos + 2
    if ch in _SINGLE_CHAR_OPS:
        return Token('OP', ch, pos), pos + 1
    raise ValueError(f"Unexpected character '{ch}' at position {pos}")
