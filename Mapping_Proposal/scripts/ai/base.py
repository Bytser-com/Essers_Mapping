"""Minimal contract for each AI provider implementation."""
from __future__ import annotations

from collections.abc import Mapping
from typing import Protocol

from .response import AIResponse


class AIProvider(Protocol):
    def generate(self, prompt: str, schema: Mapping, model: str) -> AIResponse:
        """Return raw JSON text and normalized token usage for one API call."""
        ...

    def close(self) -> None:
        """Release SDK resources after attempts finish."""
        ...
