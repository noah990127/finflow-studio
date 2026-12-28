"""Strict, tool-free SSE inference for fixed reports across API providers."""
import asyncio
import json
import logging

import httpx

from .model_usage import call_start, receipt
from .config import settings
from .llm import CodexCliTimeout, extract_response_text


class FixedInferenceError(RuntimeError):
    def __init__(self, category, message):
        self.category=category
        super().__init__(message)


def fixed_failure(exc):
    """Never describe direct inference as an Agent CLI failure or leak details."""
    if isinstance(exc,FixedInferenceError):
        return exc.category,str(exc)
    if isinstance(exc,CodexCliTimeout):
        return exc.kind,str(exc)
    if isinstance(exc,TransientInferenceError):
        return "connection",str(exc)+"；未保存本步成果，可继续执行"
    if isinstance(exc,ValueError):
        return "validation",str(exc)
    # Fallback for older provider adapters; log only the exception class.
    import re
    status=re.search(r'(?<!\d)(401|402|403|429)(?!\d)',str(exc))
    if status:
        code=status.group(1)
        return "provider_http",f"独立模型 API 请求失败（HTTP {code}），请检查凭证、权限或额度；未保存成果"
    return "provider","独立模型 API 未能返回完整成果；已记录诊断，未保存成果，不会自动重跑"


class TransientInferenceError(RuntimeError):
    """Safe to repeat: no tools, side effects or completed artifact."""


async def complete_api_text(provider, configuration, prompt, user, *, idle_seconds, total_seconds, on_progress, first_token_seconds=None, thinking=None, json_output=False, on_chunk=None):
    if configuration:
        provider = "workspace" if provider == "workspace" else "custom"
        base, key, model = configuration.base_url, configuration.api_key.get_secret_value(), configuration.model
    elif provider == "deepseek":
        base, key, model = settings.deepseek_base_url, settings.deepseek_api_key, settings.deepseek_chat_model
    else:
        base, key, model = settings.openai_base_url, settings.openai_api_key, settings.openai_model
    if not key:
        raise RuntimeError("模型登录凭证不可用 (401)")
    responses = provider == "codex" and configuration is None
    if responses:
        path = "/responses"
        payload = {"model": model, "instructions": prompt, "input": user, "stream": True, "store": False,
                   "reasoning": {"effort": settings.openai_reasoning_effort}, "max_output_tokens": settings.fixed_model_max_output_tokens}
    else:
        path = "/chat/completions"
        payload = {"model": model, "stream": True, "max_tokens":settings.fixed_model_max_output_tokens, "messages": [
            {"role": "system", "content": prompt}, {"role": "user", "content": user}]}
    if provider in {"deepseek", "workspace"}:
        payload["stream_options"] = {"include_usage": True}
    # Workspace requests explicitly opt in to JSON mode. Retain legacy endpoint behavior.
    if json_output and (provider == "workspace" or
                        (provider == "deepseek" and thinking == "disabled" and "json" in prompt.lower())):
        payload["response_format"] = {"type": "json_object"}
    if provider == "deepseek" and thinking is not None:
        payload["thinking"]={"type":"disabled" if thinking=="disabled" else "enabled"}
        if thinking!="disabled":
            payload["reasoning_effort"]=thinking
    first_token_seconds=min(idle_seconds,total_seconds) if first_token_seconds is None else min(first_token_seconds,idle_seconds,total_seconds)
    loop = asyncio.get_running_loop()
    start = last = loop.time()
    phase = "waiting"
    parts = []
    completed = False
    final_text = None
    started_inference = False
    reasoning_chars = 0
    visible_chars = 0
    terminal_reason = "none"

    def incomplete(reason):
        if reason in {"length","max_output_tokens","max_tokens"}:
            return FixedInferenceError("output_limit",
                f"模型输出达到 {settings.fixed_model_max_output_tokens} token 上限"
                + ("，推理耗尽预算，尚未生成正文" if reasoning_chars and not visible_chars else "，正文未完整结束")
                + "；未保存不完整成果")
        if reason in {"insufficient_system_resource","aborted"}:
            return FixedInferenceError("provider_interrupted","模型服务中途停止生成（资源不足或请求中断）；未保存不完整成果")
        if reason=="content_filter":
            return FixedInferenceError("content_filter","模型服务未能返回完整内容；未保存不完整成果")
        return FixedInferenceError("incomplete","独立模型 API 返回未完成状态；未保存不完整成果")

    def progress(kind):
        nonlocal last, phase, started_inference
        if kind in {"reasoning","generating"}:started_inference=True
        last = loop.time()
        phase = kind
        on_progress({"type": "progress", "phase": kind, "elapsedSeconds": round(last-start, 1)})

    def timeout_error():
        if loop.time() - start >= total_seconds:
            return CodexCliTimeout("固定工序模型生成达到总时限，未保存成果；可继续执行", kind="total")
        if not started_inference:
            return CodexCliTimeout(f"模型首个有效输出超时（{first_token_seconds:g} 秒），未保存成果；不会自动重试",kind="first_token")
        return CodexCliTimeout(f"模型生成中断：连续 {idle_seconds:g} 秒无有效进展，未保存成果；不会自动重试",kind="idle")

    logger = logging.getLogger(__name__)
    logger.info("API inference started provider=%s model=%s input_chars=%d", provider, model, len(prompt)+len(user))
    on_progress({"type": "progress", "phase": "waiting", "elapsedSeconds": 0})
    call = call_start(model)
    on_progress({**call, "phase": "model_start"})
    usage = {}
    try:
        async with asyncio.timeout(total_seconds):
            async with httpx.AsyncClient(base_url=base, timeout=httpx.Timeout(idle_seconds, connect=min(30, idle_seconds))) as client:
                request=client.build_request("POST",path,json=payload,headers={"Authorization":"Bearer "+key})
                response=await asyncio.wait_for(client.send(request,stream=True),first_token_seconds)
                try:
                    response.raise_for_status()
                    lines = response.aiter_lines()
                    # DeepSeek may send the usage-only chunk after finish_reason.
                    while not completed or (provider in {"deepseek", "workspace"} and not usage):
                        budget = min(total_seconds - (loop.time()-start), (idle_seconds - (loop.time()-last)) if started_inference else (first_token_seconds - (loop.time()-start)))
                        if completed:
                            budget = min(1.0, budget)
                        if budget <= 0 and completed:
                            break
                        if budget <= 0:
                            raise timeout_error()
                        try:
                            line = await asyncio.wait_for(anext(lines), budget)
                        except StopAsyncIteration:
                            break
                        except (TimeoutError, httpx.TransportError) as exc:
                            if completed:
                                break
                            if isinstance(exc, httpx.TransportError):
                                raise
                            raise timeout_error() from exc
                        if not line.startswith("data:"):
                            continue
                        data = line[5:].strip()
                        if not data:
                            continue
                        if data == "[DONE]":
                            break
                        try:
                            event = json.loads(data)
                        except json.JSONDecodeError:
                            raise FixedInferenceError("protocol","独立模型 API 返回无效流式事件；未保存成果") from None
                        if not isinstance(event,dict):
                            raise FixedInferenceError("protocol","独立模型 API 返回无效事件类型；未保存成果")
                        source = (event.get("response") or {}) if responses else event
                        if isinstance(source.get("usage"), dict):
                            usage = source["usage"]
                        if completed:
                            continue
                        if event.get("error"):
                            raise FixedInferenceError("provider_response","独立模型 API 返回服务错误；未保存成果")
                        if responses:
                            kind = event.get("type")
                            if kind == "response.output_text.delta" and event.get("delta"):
                                parts.append(event["delta"])
                                visible_chars+=len(event["delta"])
                                progress("generating")
                            elif kind in {"response.reasoning_summary_text.delta", "response.reasoning_text.delta"} and event.get("delta"):
                                reasoning_chars+=len(str(event["delta"]))
                                progress("reasoning")
                            elif kind == "response.completed":
                                final_text = extract_response_text(event.get("response") or {})
                                terminal_reason="completed"
                                completed = True
                            elif kind in {"response.incomplete", "response.failed", "error"}:
                                reason=((event.get("response") or {}).get("incomplete_details") or {}).get("reason")
                                terminal_reason=reason if reason in {"max_output_tokens","content_filter"} else kind
                                raise incomplete(terminal_reason)
                        else:
                            choices = event.get("choices") or []
                            if not choices:
                                continue
                            choice = choices[0]
                            delta = choice.get("delta") or {}
                            if delta.get("tool_calls") or delta.get("function_call"):
                                raise ValueError("固定模型工序不允许工具调用")
                            if delta.get("reasoning_content"):
                                reasoning_chars+=len(str(delta["reasoning_content"]))
                                progress("reasoning")
                            if isinstance(delta.get("content"), str) and delta["content"]:
                                parts.append(delta["content"])
                                if on_chunk is not None:
                                    on_chunk(delta["content"])
                                visible_chars+=len(delta["content"])
                                progress("generating")
                            reason = choice.get("finish_reason")
                            if reason:
                                terminal_reason=reason if reason in {"stop","length","content_filter","insufficient_system_resource","aborted","tool_calls","function_call"} else "other"
                                if reason != "stop":
                                    raise incomplete(terminal_reason)
                                completed = True
                finally:
                    await response.aclose()
    except httpx.HTTPStatusError as exc:
        code = exc.response.status_code
        if code in {408, 500, 502, 503, 504}:
            raise TransientInferenceError(f"模型服务暂时不可用 ({code})") from exc
        raise FixedInferenceError("provider_http",f"独立模型 API 请求失败（HTTP {code}）；未保存成果") from exc
    except httpx.ReadTimeout as exc:
        raise timeout_error() from exc
    except (httpx.TransportError, httpx.RemoteProtocolError) as exc:
        raise TransientInferenceError("模型服务连接中断") from exc
    except TimeoutError as exc:
        raise timeout_error() from exc
    finally:
        if responses:
            used = receipt(call, usage.get("input_tokens"), usage.get("output_tokens"),
                           (usage.get("input_tokens_details") or {}).get("cached_tokens"))
        else:
            used = receipt(call, usage.get("prompt_tokens"), usage.get("completion_tokens"),
                           usage.get("prompt_cache_hit_tokens", (usage.get("prompt_tokens_details") or {}).get("cached_tokens")))
        on_progress({**used, "phase": "model_usage"})
        log=logger.info if completed else logger.warning
        log("API inference ended provider=%s model=%s elapsed=%.1fs last_phase=%s complete=%s terminal=%s reasoning_chars=%d visible_chars=%d",
            provider, model, loop.time()-start, phase, completed, terminal_reason, reasoning_chars, visible_chars)
    text = (final_text or "".join(parts)).strip()
    if not completed:
        raise TransientInferenceError("模型服务连接中断，未返回完整成果")
    if not text:
        raise ValueError("模型未返回文本，不生成空产物")
    progress("finishing")
    return text
