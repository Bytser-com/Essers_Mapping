"""Backward-compatible entry point; new pipeline uses scripts.ai and prompt_builder.

Keeping this lightweight wrapper avoids breaking external callers of run_gemini().
New provider-specific transports live in scripts/ai/providers/.
"""
from __future__ import annotations

from .ai.service import run_ai
from .prompt_builder import build_mapping_contents


def run_gemini(source_fields, target_fields, reference_examples=None, **kwargs):
    """Legacy compatibility alias that explicitly selects Gemini."""
    return run_ai(source_fields, target_fields, reference_examples,
                  provider='gemini', **kwargs)
