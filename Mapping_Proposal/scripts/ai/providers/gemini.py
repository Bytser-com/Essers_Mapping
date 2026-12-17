"""Google Gemini SDK adapter; no other pipeline module imports google-genai."""
from __future__ import annotations

import logging
import re
from collections.abc import Mapping

from scripts.errors import AIProviderError, ConfigError, QuotaExceededError

from ..response import AIResponse

logger = logging.getLogger(__name__)


def _quota_type(error: Exception) -> str:
    description = str(error).lower()
    if any(term in description for term in ('perday', 'per_day', 'per-day', 'requests per day',
                                              'daily quota', 'rpd')):
        return 'daily'
    if any(term in description for term in ('perminute', 'per_minute', 'per-minute',
                                              'per minute', 'tpm', 'rpm')):
        return 'minute'
    return 'unknown'


def _retry_after_seconds(error: Exception) -> float | None:
    for pattern in (r'Please retry in\s+([0-9]+(?:\.[0-9]+)?)s',
                    r'[\'"]retryDelay[\'"]\s*:\s*[\'"]([0-9]+(?:\.[0-9]+)?)s'):
        match = re.search(pattern, str(error), re.IGNORECASE)
        if match:
            return float(match.group(1))
    return None


class GeminiProvider:
    def __init__(self, api_key: str, timeout_ms: int):
        if not api_key:
            raise ConfigError('GEMINI_API_KEY is missing.')
        try:
            from google import genai
            from google.genai import errors, types
        except ImportError as error:
            raise ConfigError('google-genai is not installed.') from error
        self.errors = errors
        self.types = types
        self.client = genai.Client(
            api_key=api_key,
            http_options=types.HttpOptions(
                timeout=timeout_ms,
                retry_options=types.HttpRetryOptions(attempts=1),
            ),
        )

    def generate(self, prompt: str, schema: Mapping, model: str) -> AIResponse:
        try:
            response = self.client.models.generate_content(
                model=model, contents=prompt,
                config=self.types.GenerateContentConfig(
                    response_mime_type='application/json',
                    response_json_schema=dict(schema), temperature=0.1,
                ),
            )
        except self.errors.ClientError as error:
            code = getattr(error, 'code', None)
            message = str(error).splitlines()[0][:300]
            if code == 429:
                kind = _quota_type(error)
                raise QuotaExceededError(f'Gemini rate limit reached ({kind} quota): {message}',
                                         code=429, retryable=(kind == 'minute'),
                                         retry_after=_retry_after_seconds(error)) from error
            if code in (401, 403, 404) or 'API_KEY_INVALID' in str(error):
                raise ConfigError(f'Gemini credentials or model rejected ({code}): {message}') from error
            raise AIProviderError(f'Gemini request failed ({code}): {message}', code=code) from error
        except self.errors.ServerError as error:
            code = getattr(error, 'code', None)
            raise AIProviderError(f'Gemini server unavailable ({code}): {str(error)[:200]}',
                                  code=code, retryable=code in (500, 502, 503, 504)) from error
        except Exception as error:
            # Gemini SDK requests may raise an HTTPX timeout directly.
            import httpx
            if isinstance(error, httpx.TimeoutException):
                raise AIProviderError('Gemini request timed out.', code='timeout', retryable=True) from error
            raise
        usage = getattr(response, 'usage_metadata', None)
        return AIResponse(
            text=response.text or '',
            input_tokens=getattr(usage, 'prompt_token_count', None),
            output_tokens=getattr(usage, 'candidates_token_count', None),
            total_tokens=getattr(usage, 'total_token_count', None),
        )

    def close(self) -> None:
        self.client.close()
