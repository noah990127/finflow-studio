"""Typed human receipts and bounded, safe diagnostics for the platform adapter."""
from datetime import datetime
from typing import Literal
from zoneinfo import ZoneInfo

InteractionKind = Literal["LOGIN", "INPUT", "APPROVAL", "VERIFICATION"]
KINDS = {"LOGIN", "INPUT", "APPROVAL", "VERIFICATION", "CHECKPOINT", "PREPARE", "RESULT_CHECK"} # platform-only: CHECKPOINT read-only, PREPARE explicit return


def current_time(timezone: str = "Asia/Shanghai") -> dict:
    return {"time": datetime.now(ZoneInfo(timezone)).isoformat(timespec="seconds"),
            "timezone": timezone, "source": "platform_system_clock"}


class BrowserTaskFailure(RuntimeError):
    def __init__(self, code, message):
        super().__init__(message)
        self.code = code


def provider_failure(error):
    """Classify provider failures without returning raw requests or credentials."""
    text = str(error or '').lower()
    if any(s in text for s in ('error code: 402', 'insufficient balance', 'insufficient_quota', 'credit balance')):
        return BrowserTaskFailure('MODEL_QUOTA_EXHAUSTED', '浏览器模型服务余额或额度不足，任务已停止；请补充额度后核对已有执行记录，再决定是否继续。')
    if any(s in text for s in ('error code: 401', 'invalid_api_key', 'incorrect api key')):
        return BrowserTaskFailure('MODEL_AUTH_FAILED', '浏览器模型服务认证失败，任务已停止；请检查模型密钥配置。')
    if any(s in text for s in ('error code: 429', 'rate_limit_exceeded', 'rate limit reached')):
        return BrowserTaskFailure('MODEL_RATE_LIMITED', '浏览器模型服务请求受限，任务已停止；请稍后检查已有执行记录，不会自动重复提交。')
    return None


def unsuccessful_result(errors, *, terminal_done=False):
    # Do not expose raw model/page output, which may contain secrets or page instructions.
    # A terminal done(success=false) is an outcome failure, not a recovered
    # parser failure from an earlier step. Otherwise inspect only the last step.
    text = str(errors[-1] or "") if errors and not terminal_done else ""
    failure = provider_failure(text)
    if failure:
        return failure
    if "blocked by security policy" in text or "non-allowed" in text:
        return BrowserTaskFailure("DOMAIN_NOT_AUTHORIZED", "访问的网站不在本次授权范围，任务未完成；请核对任务范围，不要重复提交。")
    if any(s in text for s in ("validation error", "Expecting", "ModelProviderError")):
        return BrowserTaskFailure("MODEL_OUTPUT_INVALID", "模型返回的操作格式不合法，任务已停止；已执行的操作不会自动重试。")
    return BrowserTaskFailure("OUTCOME_NOT_VERIFIED", "浏览器未能核验任务成功；请核对实际结果，不要重复提交。")
