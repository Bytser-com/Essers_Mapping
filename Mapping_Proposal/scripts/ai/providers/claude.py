"""Anthropic Claude Messages API adapter with structured JSON output."""
from __future__ import annotations

from collections.abc import Mapping
from copy import deepcopy

from scripts.errors import AIProviderError, ConfigError, QuotaExceededError

from ..response import AIResponse


def _strict_objects(schema: Mapping) -> dict:
    """Claude requires additionalProperties=false on every object in JSON schemas."""
    result = deepcopy(dict(schema))

    def visit(node):
        if isinstance(node, dict):
            if node.get('type') == 'object':
                node['additionalProperties'] = False
            for child in node.values():
                visit(child)
        elif isinstance(node, list):
            for child in node:
                visit(child)

    visit(result)
    return result


def _retry_delay(error: Exception) -> float | None:
    headers = getattr(getattr(error, 'response', None), 'headers', None)
    if headers:
        raw = headers.get('retry-after')
        if raw:
            try:
                return max(0.0, float(raw))
            except ValueError:
                pass
    return None


class ClaudeProvider:
    def __init__(self, api_key: str, timeout_ms: int, max_output_tokens: int = 8192):
        if not api_key:
            raise ConfigError('ANTHROPIC_API_KEY is missing.')
        try:
            import anthropic
        except ImportError as error:
            raise ConfigError('anthropic SDK is not installed (pip install -r requirements.txt).') from error
        self.sdk = anthropic
        self.client = anthropic.Anthropic(api_key=api_key, timeout=timeout_ms / 1000, max_retries=0)
        self.max_output_tokens = max_output_tokens

    def generate(self, prompt: str, schema: Mapping, model: str) -> AIResponse:
        try:
            result = self.client.messages.create(
                model=model,
                max_tokens=self.max_output_tokens,
                messages=[{'role': 'user', 'content': prompt}],
                output_config={'format': {'type': 'json_schema', 'schema': _strict_objects(schema)}},
            )
        except self.sdk.RateLimitError as error:
            message = str(error).splitlines()[0][:300]
            # A spend limit is not a transient request-rate limit.
            retryable = not any(word in message.lower() for word in ('spend limit', 'spending',
                                                                       'monthly limit', 'billing'))
            raise QuotaExceededError(f'Claude rate limit: {message}', code=429,
                                     retryable=retryable, retry_after=_retry_delay(error)) from error
        except self.sdk.APIStatusError as error:
            code = error.status_code
            message = str(error).splitlines()[0][:300]
            if code in (400, 401, 403, 404):
                raise ConfigError(f'Claude request configuration rejected ({code}): {message}') from error
            raise AIProviderError(f'Claude API error ({code}): {message}', code=code,
                                  retryable=code in (408, 500, 502, 503, 504, 529)) from error
        except self.sdk.APITimeoutError as error:
            raise AIProviderError('Claude request timed out.', code='timeout', retryable=True) from error
        except self.sdk.APIConnectionError as error:
            raise AIProviderError('Claude connection failed.', code='connection', retryable=True) from error

        text = '\n'.join(block.text for block in result.content if getattr(block, 'type', None) == 'text')
        usage = result.usage
        # Cache creation/reading counts as input consumed, if prompt caching is used later.
        input_tokens = sum(int(getattr(usage, field, 0) or 0) for field in
                           ('input_tokens', 'cache_creation_input_tokens', 'cache_read_input_tokens'))
        output_tokens = getattr(usage, 'output_tokens', None)
        return AIResponse(text=text, input_tokens=input_tokens, output_tokens=output_tokens,
                          total_tokens=input_tokens + output_tokens if output_tokens is not None else None,
                          truncated=getattr(result, 'stop_reason', None) == 'max_tokens')

    def close(self) -> None:
        self.client.close()
