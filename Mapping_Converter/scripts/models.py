"""Data models for the Mapping Converter: the v3.0 JSON mapping package and API responses."""
from __future__ import annotations

from typing import Any

from pydantic import BaseModel, Field, model_serializer, model_validator

from scripts.mapping_expressions import DataType, MappingExpression


class MappingEntry(BaseModel):
    """Single normalized mapping rule compatible with the Java Runtime schema v3.0."""

    mapping_type: str = Field(
        default='1:1',
        description='Rule category: 1:1, LOOP, 0:1, 1:N, CONCAT, COND, FORM, DATE, TIME, DATETIME, LOOKUP or COMPOSITE',
    )
    target_path: str | None = Field(
        default=None,
        description='Single full target XML path in the H.Essers standardized schema',
    )
    target_paths: list[str] | None = Field(
        default=None,
        description='Multiple target XML paths for 1:N / MANY or multi-target COMPOSITE rules',
    )
    data_type: DataType | None = Field(
        default='S',
        description='Target data type code: S, I or F',
    )
    expression: MappingExpression = Field(
        ...,
        description='Recursive mapping expression AST',
    )

    @model_validator(mode='after')
    def _validate_targets(self) -> MappingEntry:
        if self.target_path is not None and self.target_paths is not None:
            raise ValueError("MappingEntry must not specify both 'target_path' and 'target_paths'")
        if self.target_path is not None and not self.target_path.strip():
            raise ValueError("MappingEntry 'target_path' must not be blank")
        if self.mapping_type != '1:0' and self.target_path is None and not self.target_paths:
            raise ValueError("MappingEntry must specify either 'target_path' or non-empty 'target_paths'")
        return self

    @model_serializer(mode='plain')
    def _serialize(self) -> dict[str, Any]:
        payload: dict[str, Any] = {'mapping_type': self.mapping_type}
        if self.target_paths is not None:
            payload['target_paths'] = list(self.target_paths)
        else:
            payload['target_path'] = self.target_path
        payload['data_type'] = self.data_type
        payload['expression'] = self.expression.model_dump()
        return payload


class PackageMeta(BaseModel):
    """Metadata header for the mapping package."""

    client_name: str = Field(..., description='Customer / client name')
    package_version: str = Field(..., description='Package version, e.g. 1.0.0')
    package_type: str = Field(..., description='Proposal / package type, e.g. inbound or outbound')
    date_created: str = Field(..., description='ISO 8601 creation timestamp')
    user_created: str = Field(default='analist_a', description='Author or analyst identifier')
    description: str | None = Field(default=None, description='Change description given when the proposal was approved')


class MappingPackage(BaseModel):
    """Collection of mapping rules constituting a v3.0 JSON mapping package."""

    schema_version: str = Field(default='3.0', description='Schema version of the package')
    meta: PackageMeta | None = Field(default=None, description='Package metadata header')
    mappings: list[MappingEntry] = Field(
        default_factory=list,
        description='List of normalized mapping rules',
    )


class SavePackageResponse(BaseModel):
    """Response returned when an Excel proposal is converted and stored as a mapping package."""

    status: str = Field(default='success', description='Status of the operation')
    sftp_path: str = Field(..., description='Full path on the SFTP server where MPackage.json is stored')
    sftp_server: str = Field(..., description='The SFTP server where the file was stored, or local-filesystem')
    company: str = Field(..., description='Normalized company name')
    version: str = Field(..., description='Version tag, e.g. v3 or v4')
    proposal_type: str = Field(..., description='Proposal type, e.g. inbound or outbound')
    filename: str = Field(default='MPackage.json', description='Filename on the SFTP server')
    mapping_count: int = Field(..., description='Total count of mapped fields')
    package: MappingPackage = Field(..., description='The parsed JSON mapping package with metadata')
