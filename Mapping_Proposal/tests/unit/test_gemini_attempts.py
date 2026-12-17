"""The provider-independent retry loop preserves the original 20 Gemini attempts."""

from scripts.ai import service
from scripts.ai.response import AIResponse
from scripts.errors import AIProviderError, QuotaExceededError
from services.proposal_runner import is_retryable_ai_error


class FakeProvider:
    def __init__(self):
        self.attempts = 0
        self.closed = False

    def generate(self, prompt, schema, model):
        self.attempts += 1
        if self.attempts < 20:
            raise AIProviderError('Overloaded', code=503, retryable=True)
        return AIResponse(text='{"mappings": []}')

    def close(self):
        self.closed = True


def test_twenty_attempts_with_one_success(monkeypatch):
    provider = FakeProvider()
    monkeypatch.setenv('AI_PROVIDER', 'gemini')
    monkeypatch.setenv('GEMINI_API_KEY', 'test')
    monkeypatch.setenv('GEMINI_MAX_ATTEMPTS', '20')
    monkeypatch.delenv('AI_MAX_ATTEMPTS', raising=False)
    monkeypatch.setattr(service, 'create_provider', lambda name, settings: provider)
    monkeypatch.setattr('scripts.ai.retry_policy.time.sleep', lambda secs: None)
    monkeypatch.setattr('scripts.ai.retry_policy.random.uniform', lambda a, b: 0)
    events = []
    assert service.run_ai([], [], compact_source={'paths': [], 'tree': {}}, model='test-model', on_event=events.append) == []
    assert provider.attempts == 20
    assert provider.closed
    assert sum(e['type'] == 'attempt' for e in events) == 20
    assert sum(e['type'] == 'retry' for e in events) == 19


def test_no_retry_on_daily_quota():
    assert not is_retryable_ai_error(QuotaExceededError('daily quota exceeded', code=429))
