import asyncio

from app.config import settings
from app.fixed_work import FixedModelRequest, execute_model, model_snapshot


def test_fixed_usage_is_opt_in_numeric_only_and_unknown_stays_unknown(monkeypatch):
    monkeypatch.setattr(settings, 'fixed_model_provider', 'deepseek')
    monkeypatch.setattr(settings, 'deepseek_api_key', 'fixture')

    async def complete(provider, configuration, system, user, **kwargs):
        for tokens in [4, 3]:
            kwargs['on_progress']({'type': 'usage', 'inputTokens': tokens, 'outputTokens': 1,
                                   'cachedInputTokens': -1, 'callId': 'private', 'extra': 'private'})
        return 'result'

    monkeypatch.setattr('app.fixed_work.complete_api_text', complete)
    request = FixedModelRequest(snapshot=model_snapshot(), prompt='fixed')
    assert 'usage' not in asyncio.run(execute_model(request))
    request.includeUsage = True
    assert asyncio.run(execute_model(request))['usage'] == {
        'inputTokens': 7, 'outputTokens': 2, 'cachedInputTokens': None,
    }
