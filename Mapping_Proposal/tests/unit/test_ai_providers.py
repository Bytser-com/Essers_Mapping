"""Mock SDK tests: no external AI requests or API keys required."""
from __future__ import annotations

import json
import sys
from types import SimpleNamespace

import pytest

from scripts.ai import retry_policy, service
from scripts.ai.factory import create_provider
from scripts.ai.providers.claude import ClaudeProvider, _strict_objects
from scripts.ai.response import AIResponse, parse_mappings
from scripts.errors import AIProviderError, ConfigError
from scripts.pipeline import job_signature


class StubAI:
    def __init__(self, response: AIResponse):
        self.response = response
        self.calls = []
        self.closed = False

    def generate(self, prompt, schema, model):
        self.calls.append((prompt, schema, model))
        return self.response

    def close(self):
        self.closed = True


def test_selected_provider_and_usage_are_normalized(monkeypatch):
    """TC-277-01: the provider and model from the configuration are used."""
    stub = StubAI(AIResponse('{"mappings": []}', 120, 21, 141))
    monkeypatch.setenv('AI_PROVIDER', 'claude')
    monkeypatch.setenv('ANTHROPIC_MODEL', 'fake-test-model')
    monkeypatch.setenv('AI_MODEL', '')
    monkeypatch.setattr(service, 'create_provider', lambda name, settings: stub if name == 'claude' else None)
    events = []
    assert service.run_ai([], [], compact_source={'paths': [], 'tree': {}}, on_event=events.append) == []
    assert stub.calls[0][2] == 'fake-test-model'
    assert stub.closed
    assert [event for event in events if event['type'] == 'usage'] == [
        {'type': 'usage', 'input_tokens': 120, 'output_tokens': 21, 'total_tokens': 141},
    ]


def test_usage_is_counted_even_if_output_is_invalid(monkeypatch):
    """TC-277-04: invalid JSON gives a clear error and usage is still logged."""
    monkeypatch.setenv('AI_PROVIDER', 'gemini')
    stub = StubAI(AIResponse('NOT JSON', 31, 8, 39))
    monkeypatch.setattr(service, 'create_provider', lambda name, settings: stub)
    events = []
    with pytest.raises(AIProviderError, match='invalid JSON'):
        service.run_ai([], [], compact_source={'paths': [], 'tree': {}}, model='mock', on_event=events.append)
    assert events[-1]['total_tokens'] == 39
    assert stub.closed


def test_truncated_result_rejected():
    """TC-277-04: a response cut off by the token limit is rejected."""
    with pytest.raises(AIProviderError, match='token limit'):
        parse_mappings(AIResponse(text='{"mappings": []}', truncated=True))


def test_unimplemented_provider_rejected():
    """TC-277-01: an unknown provider gives a configuration error."""
    with pytest.raises(ConfigError, match='Unknown AI_PROVIDER'):
        create_provider('copilot', SimpleNamespace())


def test_claude_schema_preserves_original_and_disallows_extra_keys():
    """TC-277-02: the Claude schema allows no extra keys and keeps the original."""
    original = {'type': 'object', 'properties': {
        'items': {'type': 'array', 'items': {'type': 'object', 'properties': {'code': {'type': 'string'}},
                                          'required': ['code']}}}, 'required': ['items']}
    strict = _strict_objects(original)
    assert original.get('additionalProperties') is None
    assert strict['additionalProperties'] is False
    assert strict['properties']['items']['items']['additionalProperties'] is False


def test_claude_adapter_maps_schema_and_token_usage(monkeypatch):
    """TC-277-02: the Claude adapter returns the shared schema and counts tokens."""
    class APIStatusError(Exception):
        status_code = 429
    class APIConnectionError(Exception):
        pass
    class APITimeoutError(APIConnectionError):
        pass
    class RateLimitError(APIStatusError):
        pass

    class FakeClient:
        def __init__(self):
            self.kwargs = None
            self.closed = False
            self.messages = SimpleNamespace(create=self.create)

        def create(self, **kwargs):
            self.kwargs = kwargs
            return SimpleNamespace(
                content=[SimpleNamespace(type='text', text='{"mappings": []}')],
                usage=SimpleNamespace(input_tokens=42, output_tokens=7,
                                      cache_creation_input_tokens=8, cache_read_input_tokens=10),
                stop_reason='end_turn',
            )

        def close(self):
            self.closed = True

    client = FakeClient()
    fake_sdk = SimpleNamespace(Anthropic=lambda **kwargs: client, RateLimitError=RateLimitError,
                               APIStatusError=APIStatusError, APITimeoutError=APITimeoutError,
                               APIConnectionError=APIConnectionError)
    monkeypatch.setitem(sys.modules, 'anthropic', fake_sdk)
    provider = ClaudeProvider('fake-key', 15000)
    result = provider.generate('prompt', {'type': 'object', 'properties': {}, 'required': []}, 'test-model')
    assert json.loads(result.text) == {'mappings': []}
    assert result.input_tokens == 60
    assert result.output_tokens == 7
    assert result.total_tokens == 67
    assert client.kwargs['output_config']['format']['schema']['additionalProperties'] is False
    assert client.kwargs['messages'][0]['content'] == 'prompt'
    assert client.kwargs['model'] == 'test-model'
    assert client.kwargs['max_tokens'] == 8192
    provider.close()
    assert client.closed


def test_provider_is_included_in_checkpoint_signature():
    """TC-277-01: results of one provider are not reused for another."""
    a = job_signature({'provider': 'gemini', 'model': 'same'}, 'data', 'prompt', 'code')
    b = job_signature({'provider': 'claude', 'model': 'same'}, 'data', 'prompt', 'code')
    assert a != b


def test_gemini_adapter_keeps_structured_output_and_reports_usage(monkeypatch):
    """TC-277-03: Gemini keeps structured output and reports usage (mocked SDK, no API client needed)."""
    from types import ModuleType

    import google

    from scripts.ai.providers.gemini import GeminiProvider

    class FakeClient:
        def __init__(self):
            self.kwargs = None
            self.closed = False
            self.models = SimpleNamespace(generate_content=self.generate_content)

        def generate_content(self, **kwargs):
            self.kwargs = kwargs
            return SimpleNamespace(text='{"mappings": []}', usage_metadata=SimpleNamespace(
                prompt_token_count=81, candidates_token_count=10, total_token_count=95,
            ))

        def close(self):
            self.closed = True

    fake = FakeClient()
    sdk = ModuleType('google.genai')
    sdk.Client = lambda **kwargs: fake
    sdk.errors = SimpleNamespace(ClientError=type('ClientError', (Exception,), {}),
                                 ServerError=type('ServerError', (Exception,), {}))
    sdk.types = SimpleNamespace(HttpOptions=lambda **kwargs: None,
                                HttpRetryOptions=lambda **kwargs: None,
                                GenerateContentConfig=lambda **kwargs: SimpleNamespace(**kwargs))
    monkeypatch.setitem(sys.modules, 'google.genai', sdk)
    monkeypatch.setattr(google, 'genai', sdk, raising=False)
    adapter = GeminiProvider('test', 120000)
    result = adapter.generate('prompt', {'type': 'object', 'properties': {}}, 'model-1')
    assert result.input_tokens == 81 and result.output_tokens == 10 and result.total_tokens == 95
    assert fake.kwargs['model'] == 'model-1'
    assert fake.kwargs['contents'] == 'prompt'
    assert fake.kwargs['config'].response_mime_type == 'application/json'
    adapter.close()
    assert fake.closed

def test_external_adapter_is_reused_without_service_closing_it(monkeypatch):
    """The mapping job, not each batch, owns its shared provider client."""
    stub = StubAI(AIResponse('{"mappings": []}', 10, 2, 12))
    monkeypatch.setenv('AI_PROVIDER', 'gemini')
    monkeypatch.setattr(service, 'create_provider', lambda *args: pytest.fail('Unexpected client creation'))
    for _ in range(2):
        assert service.run_ai([], [], compact_source={'paths': [], 'tree': {}}, model='mock', adapter=stub) == []
    assert len(stub.calls) == 2
    assert not stub.closed
    stub.close()
    assert stub.closed


def test_large_retry_after_defers_without_sleep(monkeypatch):
    """Do not block an upload worker on an excessive provider retry delay."""
    class RateLimited:
        def __init__(self):
            self.calls = 0

        def generate(self, prompt, schema, model):
            self.calls += 1
            raise AIProviderError('Rate limited', code=429, retryable=True, retry_after=3600.0)

    provider = RateLimited()
    monkeypatch.setattr(retry_policy.time, 'sleep',
                        lambda seconds: pytest.fail('Unexpected blocking sleep'))
    with pytest.raises(AIProviderError, match='Rate limited') as exc_info:
        retry_policy.generate_with_retries(provider, 'prompt', {}, 'model', 5)
    assert exc_info.value.retry_after == 3600.0
    assert provider.calls == 1


@pytest.mark.parametrize('bad_delay', [float('nan'), float('inf'), -1.0])
def test_invalid_retry_after_is_rejected(monkeypatch, bad_delay):
    class BadRetryAfter:
        def generate(self, prompt, schema, model):
            raise AIProviderError('Rate limited', code=429, retryable=True,
                                  retry_after=bad_delay)

    monkeypatch.setattr(retry_policy.time, 'sleep',
                        lambda seconds: pytest.fail('Unexpected blocking sleep'))
    with pytest.raises(AIProviderError, match='invalid Retry-After') as exc_info:
        retry_policy.generate_with_retries(BadRetryAfter(), 'prompt', {}, 'model', 5)
    assert exc_info.value.retryable is False


def test_short_retry_after_is_honored(monkeypatch):
    class OnceLimited:
        def __init__(self):
            self.calls = 0

        def generate(self, prompt, schema, model):
            self.calls += 1
            if self.calls == 1:
                raise AIProviderError('Rate limited', code=429, retryable=True, retry_after=70.0)
            return AIResponse('{"mappings": []}')

    delays = []
    monkeypatch.setattr(retry_policy.time, 'sleep', delays.append)
    provider = OnceLimited()
    assert retry_policy.generate_with_retries(provider, 'prompt', {}, 'model', 3).text
    assert delays == [70.0]
    assert provider.calls == 2
