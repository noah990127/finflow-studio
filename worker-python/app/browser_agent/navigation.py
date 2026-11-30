"""Bounded recovery for entry navigation, before any workflow action is dispatched."""
import asyncio
import logging
import re
from urllib.parse import urlsplit

from .interaction import BrowserTaskFailure

# Only transient transport failures are retried. Certificate, policy, DNS and
# unknown errors stop immediately; never bypass browser security checks.
_RETRYABLE = {
    'ERR_CONNECTION_CLOSED', 'ERR_CONNECTION_RESET', 'ERR_TIMED_OUT',
    'ERR_CONNECTION_TIMED_OUT', 'ERR_NETWORK_CHANGED',
}
_REASONS = {
    'ERR_CONNECTION_CLOSED': '连接被关闭',
    'ERR_CONNECTION_RESET': '连接被重置',
    'ERR_TIMED_OUT': '连接超时',
    'ERR_CONNECTION_TIMED_OUT': '连接超时',
    'ERR_NETWORK_CHANGED': '网络连接发生变化',
    'ERR_NAME_NOT_RESOLVED': '网站域名解析失败',
    'ERR_INTERNET_DISCONNECTED': '网络已断开',
    'ERR_CONNECTION_REFUSED': '连接被拒绝',
    'ERR_ADDRESS_UNREACHABLE': '网站地址不可达',
    'ERR_PROXY_CONNECTION_FAILED': '代理连接失败',
    'ERR_TUNNEL_CONNECTION_FAILED': '代理隧道连接失败',
    'ERR_BLOCKED_BY_CLIENT': '请求被浏览器拦截',
    'ERR_BLOCKED_BY_ADMINISTRATOR': '请求被访问策略拦截',
    'ERR_CERT_AUTHORITY_INVALID': '网站证书不受信任',
    'ERR_CERT_DATE_INVALID': '网站证书已过期或尚未生效',
    'ERR_CERT_COMMON_NAME_INVALID': '网站证书与域名不匹配',
    'ERR_SSL_PROTOCOL_ERROR': '安全连接建立失败',
}
_RETRY_DELAYS = (1, 2)


async def navigate_entry(browser, url, progress):
    """Use only at runtime startup, never around replay, actions or finalization.

    Each attempt creates a new native navigation event. Do not re-await a failed
    event or retry the whole run: a later failure may follow an external write.
    """
    from browser_use.browser.events import NavigateToUrlEvent

    host = urlsplit(url).hostname or '目标网站'
    attempts = len(_RETRY_DELAYS) + 1
    for attempt in range(1, attempts + 1):
        try:
            event = browser.event_bus.dispatch(NavigateToUrlEvent(url=url))
            await event
            await event.event_result(raise_if_any=True, raise_if_none=False)
            return
        except BrowserTaskFailure:
            raise
        except Exception as exc:
            # Never return raw exception text, URL queries, page text or credentials.
            match = re.search(r'\bnet::(ERR_[A-Z0-9_]+)\b', str(exc))
            code = match.group(1) if match else None
            reason = _REASONS.get(code, '网页连接失败')
            if code in _RETRYABLE and attempt < attempts:
                logging.getLogger(__name__).warning(
                    'Entry navigation host=%s code=%s attempt=%s/%s; retrying entry only',
                    host, code, attempt, attempts,
                )
                await progress(f'打开网站 {host} 时{reason}，正在进行第 {attempt}/2 次重试；尚未执行后续流程。')
                await asyncio.sleep(_RETRY_DELAYS[attempt - 1])
                continue
            detail = f'（{code}）' if code in _REASONS else ''
            count = f'已尝试 {attempt} 次' if attempt > 1 else '已停止'
            message = (f'无法打开网站 {host}：{reason}{detail}，{count}。'
                       '本轮尚未执行后续流程或发送操作；此前任务的结果不受影响。'
                       '请检查网站或网络连接；系统不会自动重新提交整个任务。')
            logging.getLogger(__name__).warning(
                'Entry navigation stopped host=%s code=%s attempt=%s/%s',
                host, code if code in _REASONS else type(exc).__name__, attempt, attempts,
            )
            raise BrowserTaskFailure('INITIAL_NAVIGATION_FAILED', message) from exc
