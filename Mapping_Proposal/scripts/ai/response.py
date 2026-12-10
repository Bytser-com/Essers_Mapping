"""Common response parsing, independent from Google's or Anthropic's SDK."""
from __future__ import annotations

import json
from dataclasses import dataclass

from scripts.errors import AIProviderError


@dataclass(frozen=True)
class AIResponse:
    text: str
    input_tokens: int | None = None
    output_tokens: int | None = None
    total_tokens: int | None = None
    truncated: bool = False


def parse_mappings(response: AIResponse) -> list[dict]:
    """Parse the shared envelope; mapping_validator enforces business rules later."""
    if response.truncated:
        raise AIProviderError('AI output reached the model token limit. Reduce batch size or increase '
                              'the configured output-token limit.', code='max_tokens')
    if not response.text:
        raise AIProviderError('AI provider returned no text.')
    try:
        payload = json.loads(response.text)
    except json.JSONDecodeError as error:
        raise AIProviderError(f'AI provider returned invalid JSON: {error}') from error
    mappings = payload.get('mappings') if isinstance(payload, dict) else None
    if not isinstance(mappings, list) or not all(isinstance(item, dict) for item in mappings):
        raise AIProviderError('AI response must contain a mappings list of objects.')
    return mappings
