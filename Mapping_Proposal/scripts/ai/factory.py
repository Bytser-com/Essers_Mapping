"""Select an already implemented provider; no SDK is imported unless chosen."""
from __future__ import annotations

from scripts.errors import ConfigError

from .base import AIProvider


def create_provider(provider: str, settings) -> AIProvider:
    key = provider.strip().lower()
    if key == 'gemini':
        from .providers.gemini import GeminiProvider
        return GeminiProvider(settings.gemini_api_key, settings.ai_timeout_ms)
    if key in ('claude', 'anthropic'):
        from .providers.claude import ClaudeProvider
        return ClaudeProvider(settings.anthropic_api_key, settings.ai_timeout_ms,
                              settings.anthropic_max_output_tokens)
    raise ConfigError(f'Unknown AI_PROVIDER {provider!r}. Supported: gemini, claude.')
