"""Provider-independent entry point that the mapping pipeline calls."""
from __future__ import annotations

import json
import logging
from collections.abc import Callable

from scripts.config import ROOT, ai_max_attempts, load_settings
from scripts.errors import ConfigError
from scripts.prompt_builder import build_mapping_contents

from .base import AIProvider
from .factory import create_provider
from .response import AIResponse, parse_mappings
from .retry_policy import generate_with_retries

logger = logging.getLogger(__name__)
RULE_SCHEMA = json.loads((ROOT / 'mapping_schema.json').read_text(encoding='utf-8'))


def _record_token_usage(
    response: AIResponse,
    on_event: Callable[[dict], None] | None,
) -> None:
    """Log token usage and notify the experiment tracker."""
    if response.input_tokens is None and response.output_tokens is None:
        return

    input_count = response.input_tokens or 0
    output_count = response.output_tokens or 0
    total = (
        response.total_tokens
        if response.total_tokens is not None
        else input_count + output_count
    )

    logger.info(
        "AI tokens: input=%d output=%d total=%d",
        input_count,
        output_count,
        total,
    )

    if on_event:
        on_event({
            "type": "usage",
            "input_tokens": input_count,
            "output_tokens": output_count,
            "total_tokens": total,
        })


def run_ai(
    source_fields: list[dict],
    target_fields: list[dict],
    reference_examples=None,
    *,
    all_target_fields: list[dict] | None = None,
    source_documents: list[dict] | None = None,
    compact_source: dict | None = None,
    historical_pairs: list[dict] | None = None,
    provider: str | None = None,
    model: str | None = None,
    on_event: Callable[[dict], None] | None = None,
    adapter: AIProvider | None = None,
) -> list[dict]:
    """Build the same prompt and return mappings for any AI provider."""
    settings = load_settings()
    chosen = (provider or settings.ai_provider).lower()
    chosen_model = model or settings.model_for(chosen)

    if not chosen_model:
        raise ConfigError(
            f"No model configured for {chosen}. "
            "Set AI_MODEL or provider-specific model setting."
        )

    prompt = build_mapping_contents(
        source_fields,
        target_fields,
        all_target_fields or target_fields,
        source_documents or [],
        historical_pairs or [],
        reference_examples,
        compact_source=compact_source,
    )

    logger.info(
        "AI request provider=%s model=%s; prompt size=%s characters; "
        "sources=%d; historical pairs=%d",
        chosen,
        chosen_model,
        f"{len(prompt):,}",
        1 if compact_source is not None else len(source_documents or []),
        len(historical_pairs or []),
    )

    owns_adapter = adapter is None
    active_adapter = adapter if adapter is not None else create_provider(chosen, settings)

    try:
        response = generate_with_retries(
            active_adapter,
            prompt,
            RULE_SCHEMA,
            chosen_model,
            attempts=ai_max_attempts(chosen),
            on_event=on_event,
        )

        _record_token_usage(response, on_event)

        return parse_mappings(response)

    finally:
        if owns_adapter:
            active_adapter.close()
