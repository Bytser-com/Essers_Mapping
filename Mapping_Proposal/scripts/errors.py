"""User-facing errors shared by Mapping Proposal and all AI providers."""
from __future__ import annotations


class MappingError(Exception):
    """Base class for expected pipeline errors."""


class ConfigError(MappingError):
    """Invalid settings or missing credentials."""


class InputDataError(MappingError):
    """Invalid or missing input files."""


class StorageError(MappingError):
    """Shared storage is unreachable or failed."""

class StorageAccessError(StorageError):
    """No permission for a file or folder on the shared storage."""


class StorageConnectionError(StorageError):
    """The connection to the shared storage failed or was lost."""

class UploadTakenOver(MappingError):
    """Another worker took over the upload; this worker stops without changing it (story IT2627T06-288)."""


class AIProviderError(MappingError):
    """Normalized provider error; the pipeline never receives SDK exceptions."""

    def __init__(self, message: str, code: int | str | None = None,
                 retryable: bool | None = None, retry_after: float | None = None):
        super().__init__(message)
        self.code = code
        self.retryable = retryable
        self.retry_after = retry_after


class QuotaExceededError(AIProviderError):
    """An API rate-limit or quota error (per-minute and per-day differ)."""


# Backward-compatible import for existing callers/tests; new code uses AIProviderError.
GeminiError = AIProviderError
