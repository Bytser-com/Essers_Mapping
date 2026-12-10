"""Common retry and event policy for transient errors from any AI provider."""
from __future__ import annotations

import logging
import math
import random
import time
from collections.abc import Callable, Mapping

from scripts.errors import AIProviderError

from .base import AIProvider
from .response import AIResponse

logger = logging.getLogger(__name__)
MAX_INLINE_RETRY_SECONDS = 120.0


def _emit(callback: Callable[[dict], None] | None, event: dict) -> None:
    if callback:
        callback(event)


def should_retry(error: AIProviderError) -> bool:
    if error.retryable is not None:
        return error.retryable
    # Keep compatibility with existing direct error constructions in tests.
    if error.code == 429:
        return 'minute quota' in str(error).lower()
    return error.code in (408, 500, 502, 503, 504, 529, 'timeout', 'connection')



def generate_with_retries(
    provider: AIProvider,
    prompt: str,
    schema: Mapping,
    model: str,
    attempts: int,
    on_event: Callable[[dict], None] | None = None,
) -> AIResponse:
    for attempt in range(1, attempts + 1):
        _emit(on_event, {"type": "attempt"})

        try:
            return provider.generate(prompt, schema, model)

        except AIProviderError as error:
            _emit(on_event, {"type": "api_error", "code": error.code})

            if attempt == attempts or not should_retry(error):
                raise

            if error.retry_after is not None:
                if not math.isfinite(error.retry_after) or error.retry_after < 0:
                    raise AIProviderError(
                        'AI provider returned an invalid Retry-After value.',
                        code=error.code,
                        retryable=False,
                    ) from error
                if error.retry_after > MAX_INLINE_RETRY_SECONDS:
                    logger.warning(
                        'Provider requests %.1fs before retry; defer instead of blocking worker.',
                        error.retry_after,
                    )
                    raise
                delay = error.retry_after
            elif error.code == 429:
                delay = 65.0
            else:
                delay = min(
                    2 ** (attempt - 1) + random.uniform(0, 1),
                    30,
                )

            logger.warning(
                "Transient AI request error (%s); retrying in %.1fs (%d/%d).",
                error.code,
                delay,
                attempt,
                attempts,
            )

            _emit(on_event, {"type": "retry"})
            time.sleep(delay)

    raise AssertionError("Retry loop unexpectedly exhausted")

