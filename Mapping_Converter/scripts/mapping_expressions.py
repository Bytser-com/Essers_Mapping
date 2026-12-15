"""Pydantic AST models for v3.0 mapping expressions compatible with Java Runtime."""
from __future__ import annotations

from typing import Annotated, Any, Literal

from pydantic import BaseModel, Field, model_serializer

DataType = Literal['S', 'I', 'F']
DateTimeComponent = Literal['Y', 'm', 'd', 'H', 'M', 'S']


class FieldExpression(BaseModel):
    """Reference to a source XML field path."""

    type: Literal['field'] = 'field'
    path: str = Field(..., description='Normalized source XML path')


class ConstantExpression(BaseModel):
    """Constant scalar value with explicit data type."""

    type: Literal['constant'] = 'constant'
    value: str | int | float = Field(..., description='Constant literal value')
    data_type: DataType = Field(default='S', description='Data type code: S, I or F')


class CurrentDateTimeExpression(BaseModel):
    """Reference to the current runtime date/time ($Cur)."""

    type: Literal['current'] = 'current'


class ConcatPart(BaseModel):
    """Ordered segment inside a CONCAT expression."""

    position: int = Field(..., ge=1, description='1-based part order')
    separator: str = Field(default='', description='Literal separator emitted after this part')
    source: MappingExpression


class ConcatExpression(BaseModel):
    """Concatenation of ordered expressions and separators."""

    type: Literal['concat'] = 'concat'
    parts: list[ConcatPart] = Field(..., min_length=1)


class FallbackCandidate(BaseModel):
    """Prioritized candidate inside a FALLBACK/COND expression."""

    priority: int = Field(..., ge=1, description='1-based evaluation priority')
    source: MappingExpression


class FallbackExpression(BaseModel):
    """First non-empty value chosen from prioritized candidates."""

    type: Literal['fallback'] = 'fallback'
    candidates: list[FallbackCandidate] = Field(..., min_length=1)


class FormulaExpression(BaseModel):
    """Arithmetic or EvalEx formula with resolved variable expressions."""

    type: Literal['formula'] = 'formula'
    formula: str = Field(..., min_length=1, description='Formula string referencing variables')
    data_type: DataType = Field(default='F', description='Result data type code: S, I or F')
    variables: dict[str, MappingExpression] = Field(default_factory=dict)


class TemporalPart(BaseModel):
    """Single date/time component extracted from a source or $Cur."""

    component: DateTimeComponent = Field(..., description='Component code: Y, m, d, H, M or S')
    source: MappingExpression


class DateExpression(BaseModel):
    """ISO date constructed from date components (Y, m, d)."""

    type: Literal['date'] = 'date'
    parts: list[TemporalPart] = Field(..., min_length=1)


class TimeExpression(BaseModel):
    """ISO time constructed from time components (H, M, S)."""

    type: Literal['time'] = 'time'
    parts: list[TemporalPart] = Field(..., min_length=1)


class DateTimeExpression(BaseModel):
    """ISO datetime constructed from date and time components."""

    type: Literal['datetime'] = 'datetime'
    parts: list[TemporalPart] = Field(..., min_length=1)


class LookupExpression(BaseModel):
    """Lookup table translation of a source value with optional fallback default."""

    type: Literal['lookup'] = 'lookup'
    source: MappingExpression
    table: str = Field(..., min_length=1, description='Name of the lookup table')
    default: str | None = Field(default=None, description='Optional fallback value when key is missing')

    @model_serializer(mode='plain')
    def _serialize(self) -> dict[str, Any]:
        payload: dict[str, Any] = {
            'type': self.type,
            'source': self.source.model_dump(),
            'table': self.table,
        }
        if self.default is not None:
            payload['default'] = self.default
        return payload


MappingExpression = Annotated[
    FieldExpression
    | ConstantExpression
    | CurrentDateTimeExpression
    | ConcatExpression
    | FallbackExpression
    | FormulaExpression
    | DateExpression
    | TimeExpression
    | DateTimeExpression
    | LookupExpression,
    Field(discriminator='type'),
]

for _model in (
    ConcatPart,
    ConcatExpression,
    FallbackCandidate,
    FallbackExpression,
    FormulaExpression,
    TemporalPart,
    DateExpression,
    TimeExpression,
    DateTimeExpression,
    LookupExpression,
):
    _model.model_rebuild()
