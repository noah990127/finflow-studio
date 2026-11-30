"""Separate native dispatch from a verified business outcome."""
import json


async def form_rejection(browser):
    """Read native validation state; never submit or call checkValidity()."""
    if not hasattr(browser, 'get_current_page'):
        return None
    page = await browser.get_current_page()
    if page is None:
        raise ValueError('当前页面已关闭，尚未提交')
    raw = await page.evaluate('''() => {
        const form = document.activeElement?.closest('form');
        if (!form) return {invalid: false};
        return {invalid: Array.from(form.elements).some(el =>
            el.getClientRects().length > 0 && !el.disabled &&
            ((el.willValidate && el.validity && !el.validity.valid) || el.getAttribute('aria-invalid') === 'true'))};
    }''')
    value = json.loads(raw) if isinstance(raw, str) else raw
    if isinstance(value, dict) and value.get('invalid') is True:
        return '页面表单包含未通过校验的字段，请修正后再提交；本次没有点击发送或提交'
    return None


def dispatch_receipt(result):
    result.metadata = {**(getattr(result, 'metadata', None) or {}), 'submissionOutcome': {
        'state': 'unknown', 'verified': False,
        'evidence': '仅记录原生操作派发，尚无业务成功回执',
    }}
    return result
