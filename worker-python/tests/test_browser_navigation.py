import asyncio
from types import SimpleNamespace
from unittest.mock import AsyncMock
import pytest
from app.browser_agent import navigation
from app.browser_agent.interaction import BrowserTaskFailure

class Event:
    def __init__(self, error):
        self.error, self.checked = error, False
    def __await__(self):
        async def completed(): return self
        return completed().__await__()
    async def event_result(self, *, raise_if_any, raise_if_none):
        assert raise_if_any and not raise_if_none
        assert not self.checked, 'failed events must not be reused'
        self.checked = True
        if self.error: raise self.error

class Bus:
    def __init__(self, errors):
        self.errors, self.dispatched = iter(errors), []
    def dispatch(self, event):
        self.dispatched.append(event)
        return Event(next(self.errors))

def browser(errors):
    return SimpleNamespace(event_bus=Bus(errors))

@pytest.fixture
def pause(monkeypatch):
    mock = AsyncMock()
    monkeypatch.setattr(navigation.asyncio, 'sleep', mock)
    return mock

@pytest.mark.asyncio
async def test_transient_recovery_uses_fresh_events(pause):
    page = browser([RuntimeError('Navigation failed: net::ERR_CONNECTION_CLOSED'), None])
    progress = AsyncMock()
    await navigation.navigate_entry(page, 'https://example.com/read?token=private', progress)
    assert len(page.event_bus.dispatched) == 2
    assert page.event_bus.dispatched[0] is not page.event_bus.dispatched[1]
    pause.assert_awaited_once_with(1)
    assert 'example.com' in progress.call_args.args[0]
    assert 'private' not in progress.call_args.args[0]

@pytest.mark.asyncio
async def test_exhaustion_is_bounded_and_redacted(pause):
    page = browser([RuntimeError('net::ERR_CONNECTION_CLOSED token=secret')] * 3)
    with pytest.raises(BrowserTaskFailure) as result:
        await navigation.navigate_entry(page, 'https://example.com/private?token=secret#private', AsyncMock())
    assert result.value.code == 'INITIAL_NAVIGATION_FAILED'
    text = str(result.value)
    assert '连接被关闭' in text and '已尝试 3 次' in text
    assert '尚未执行后续流程或发送操作' in text
    assert 'secret' not in text and '/private' not in text
    assert len(page.event_bus.dispatched) == 3
    assert [call.args[0] for call in pause.await_args_list] == [1, 2]

@pytest.mark.asyncio
@pytest.mark.parametrize('code', ['ERR_CONNECTION_RESET', 'ERR_TIMED_OUT', 'ERR_CONNECTION_TIMED_OUT', 'ERR_NETWORK_CHANGED'])
async def test_transient_allowlist(code, pause):
    page = browser([RuntimeError('net::' + code), None])
    await navigation.navigate_entry(page, 'https://example.com', AsyncMock())
    assert len(page.event_bus.dispatched) == 2

@pytest.mark.asyncio
@pytest.mark.parametrize('error,reason', [
    ('net::ERR_CERT_AUTHORITY_INVALID', '证书不受信任'),
    ('net::ERR_NAME_NOT_RESOLVED', '域名解析失败'),
    ('net::ERR_PROXY_CONNECTION_FAILED', '代理连接失败'),
    ('net::ERR_BLOCKED_BY_CLIENT', '浏览器拦截'),
    ('net::ERR_UNKNOWN_SECRET secret', '网页连接失败'),
    ('unknown internal secret', '网页连接失败'),
])
async def test_non_transient_errors_stop(error, reason, pause):
    page = browser([RuntimeError(error)])
    with pytest.raises(BrowserTaskFailure) as result:
        await navigation.navigate_entry(page, 'https://example.com', AsyncMock())
    assert reason in str(result.value)
    assert 'secret' not in str(result.value).lower()
    assert len(page.event_bus.dispatched) == 1
    pause.assert_not_awaited()

@pytest.mark.asyncio
async def test_cancel_during_navigation(pause):
    page = browser([asyncio.CancelledError()])
    with pytest.raises(asyncio.CancelledError):
        await navigation.navigate_entry(page, 'https://example.com', AsyncMock())
    pause.assert_not_awaited()
    assert len(page.event_bus.dispatched) == 1

@pytest.mark.asyncio
async def test_cancel_during_backoff(pause):
    pause.side_effect = asyncio.CancelledError()
    page = browser([RuntimeError('net::ERR_CONNECTION_CLOSED')])
    with pytest.raises(asyncio.CancelledError):
        await navigation.navigate_entry(page, 'https://example.com', AsyncMock())
    assert len(page.event_bus.dispatched) == 1

@pytest.mark.asyncio
async def test_typed_policy_error_preserved(pause):
    failure = BrowserTaskFailure('DOMAIN_NOT_AUTHORIZED', 'domain blocked')
    with pytest.raises(BrowserTaskFailure) as result:
        await navigation.navigate_entry(browser([failure]), 'https://example.com', AsyncMock())
    assert result.value is failure
    pause.assert_not_awaited()

@pytest.mark.asyncio
async def test_success_has_no_retry(pause):
    page, progress = browser([None]), AsyncMock()
    await navigation.navigate_entry(page, 'https://example.com', progress)
    assert len(page.event_bus.dispatched) == 1
    pause.assert_not_awaited()
    progress.assert_not_awaited()
