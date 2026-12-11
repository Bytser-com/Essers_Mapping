"""Exceptions for the mapping tool.

The pipeline raises these instead of calling ``SystemExit``, so the same code can be
used from the command line and (later) from an API without stopping the process.
"""
from __future__ import annotations

from dataclasses import dataclass

# Hierarchy:
#   MappingError               -> catch this one to handle every expected tool error
#   ├── ConfigError            -> fix .env or the command-line options
#   ├── InputDataError         -> fix the files in data/
#   ├── MappingConversionError -> invalid mapping rules or paths in an Excel proposal
#   ├── StorageError           -> SFTP server unreachable or a file could not be stored
#   └── GeminiError            -> problem on Gemini's side
#       └── QuotaExceededError -> wait and rerun the same command (resumes)


class MappingError(Exception):
    """Base class for every expected, user-facing error of the mapping tool."""


class ConfigError(MappingError):
    """Missing or invalid configuration, for example no Gemini API key."""


class InputDataError(MappingError):
    """Problems with the XML input folders or files."""


class StorageError(MappingError):
    """The shared storage (SFTP server) could not be reached or a file could not be stored."""


class GeminiError(MappingError):
    """Gemini could not produce a response. ``code`` holds the HTTP status if known."""

    def __init__(self, message: str, code: int | str | None = None):
        super().__init__(message)
        self.code = code


class QuotaExceededError(GeminiError):
    """Gemini rate limit (429) or overload (503). Completed batches are kept."""

class ProposalNotFoundError(MappingError):
    """The proposal (customer, version or proposal type folder) does not exist."""


class ProposalConflictError(MappingError):
    """The proposal is not in a state that allows this action (e.g. AI review running)."""


@dataclass(frozen=True)
class RowValidationError:
    """Single validation failure discovered while converting an Excel mapping row."""

    row: int
    message: str
    mapping_id: str | None = None

    def format(self) -> str:
        prefix = f'Row {self.row}'
        if self.mapping_id:
            prefix = f'{prefix} ({self.mapping_id})'
        return f'{prefix}: {self.message}'


class MappingConversionError(MappingError, ValueError):
    """Raised when an Excel mapping proposal contains invalid rules or missing required data."""

    def __init__(self, message: str, row_errors: list[RowValidationError] | None = None):
        self.row_errors: list[RowValidationError] = list(row_errors or [])
        if self.row_errors:
            details = '; '.join(err.format() for err in self.row_errors)
            full_message = f'{message}: {details}'
        else:
            full_message = message
        super().__init__(full_message)
