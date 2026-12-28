"""Inference-only execution: no agent loop, tools, search, or repair fallback."""
import asyncio
import hashlib
import json

from pydantic import BaseModel, Field
from .agent.model_config import AgentModelConfig
from .config import settings
from . import workspace_text
from .llm import CodexCliTimeout
from .fixed_text_api import TransientInferenceError, complete_api_text


class FixedModelRequest(BaseModel):
    configuration: AgentModelConfig | None = None
    jsonOutput: bool = False
    includeUsage: bool = False
    snapshot: dict = Field(default_factory=dict)
    prompt: str = Field(default="", max_length=50000)
    inputs: dict[str, str] = Field(default_factory=dict)


def fixed_provider(configuration=None):
    """Independent inference provider; never launch an agent or silently fail over."""
    if configuration:
        return "custom"
    selected=settings.fixed_model_provider
    if selected == "auto":
        if settings.llm_provider.strip().lower()=="deepseek" and settings.deepseek_api_key:
            selected="deepseek"
        elif settings.llm_provider.strip().lower()=="codex" and settings.openai_api_key:
            selected="openai"
        elif settings.openai_api_key and not settings.deepseek_api_key:
            selected="openai"
        elif settings.deepseek_api_key and not settings.openai_api_key:
            selected="deepseek"
        else:
            raise ValueError("固定推理需要明确的模型API配置；请选择独立推理服务（FIXED_MODEL_PROVIDER），不会启动Agent CLI")
    if selected=="openai":
        if not settings.openai_api_key:raise ValueError("固定推理的OpenAI API凭证未配置")
        return "codex"
    if selected=="deepseek":
        if not settings.deepseek_api_key:raise ValueError("固定推理的DeepSeek API凭证未配置")
        return "deepseek"
    raise ValueError("固定推理服务配置无效")


_CURRENT_THINKING = object()


def model_snapshot(configuration=None, *, thinking=_CURRENT_THINKING):
    if workspace_text.selected():
        if configuration is not None:
            raise ValueError("工作台模型不接受个人配置")
        return workspace_text.resolve().snapshot()
    return _legacy_snapshot(configuration, thinking=thinking)


def _legacy_snapshot(configuration, *, thinking):
    provider=fixed_provider(configuration)
    if provider=="custom":
        value={"provider":provider,"model":configuration.model,"baseUrl":configuration.base_url}
    elif provider=="deepseek":
        value={"provider":provider,"model":settings.deepseek_chat_model,"baseUrl":settings.deepseek_base_url}
        mode=settings.fixed_model_thinking if thinking is _CURRENT_THINKING else thinking
        if mode is not None:
            if mode not in {"disabled","low","high"}:
                raise ValueError("固定推理思考策略不合法")
            value["thinking"]=mode
    else:
        value={"provider":provider,"model":settings.openai_model,"baseUrl":settings.openai_base_url,
               "reasoning":settings.openai_reasoning_effort}
    value.update(executorVersion=2, executor="direct-api-v2", tools=[],maxOutputTokens=settings.fixed_model_max_output_tokens)
    value["hash"]=hashlib.sha256(json.dumps(value,sort_keys=True).encode()).hexdigest()
    return value


def execution_budget():
    # Defensive caps also protect installations with the old 420/1200-second settings.
    total=min(settings.fixed_model_total_seconds,300)
    idle=min(settings.fixed_model_idle_seconds,90,total)
    first=min(settings.fixed_model_first_token_seconds,60,total,idle)
    return first,idle,total


async def complete_fixed_text(prompt: str, user: str, on_progress=lambda event: None, configuration=None, *, thinking=None, json_output=False):
    """Direct API, bounded first-token/idle/total deadlines, no retry of stalled inference."""
    first,idle,total=execution_budget()
    provider=fixed_provider(configuration)
    loop=asyncio.get_running_loop()
    started=loop.time()
    for attempt in (1,2):
        remaining=total-(loop.time()-started)
        if remaining<=0:raise CodexCliTimeout("固定工序模型生成达到总时限，未保存成果；可继续执行",kind="total")
        inference_started=False
        def progress(event):
            nonlocal inference_started
            if event.get("phase") in {"reasoning","generating","finishing"}:
                inference_started=True
            on_progress({**event,"attempt":attempt,"elapsedSeconds":round(loop.time()-started,1)})
        progress({"type":"progress","phase":"starting"})
        try:
            return await complete_api_text(provider,configuration,prompt,user,
                    first_token_seconds=min(first,remaining),idle_seconds=min(idle,remaining),
                    total_seconds=remaining,on_progress=progress,thinking=thinking,json_output=json_output)
        except TransientInferenceError:
            # Only a fast connection failure before model output merits one retry.
            # A stalled or partially generated request is never restarted automatically.
            if inference_started or attempt==2 or loop.time()-started>10 or remaining<=first+2:raise
            progress({"type":"progress","phase":"retrying"})
            await asyncio.sleep(min(1,max(0,total-(loop.time()-started))))


async def execute_model(request: FixedModelRequest, on_progress=lambda event: None):
    if request.snapshot.get("provider")=="codex-cli":
        raise ValueError("旧版固定工序使用Agent CLI，必须发布新的独立API推理版本；未启动旧执行")
    # Existing direct-API definitions lacking this policy keep their exact
    # original snapshot. New versions pin the explicit thinking mode.
    profile = None
    if request.snapshot.get("executor") == "workspace-text-v1":
        if request.configuration is not None:
            raise ValueError("工作台模型不接受个人配置")
        profile = workspace_text.resolve()
        current = profile.snapshot()
    else:
        # Existing immutable API definitions explicitly select the old transport, never a fallback.
        current = _legacy_snapshot(request.configuration, thinking=request.snapshot.get("thinking"))
    if current != request.snapshot:
        raise ValueError("模型配置已变化，请通过 Agent 发布新的实现版本")
    if not request.prompt.strip():
        raise ValueError("固定提示词不能为空")
    if sum(len(v) for v in request.inputs.values()) > 500000:
        raise ValueError("输入文本超过固定模型工序上限，不会自动截断")
    user = json.dumps({"inputs": request.inputs}, ensure_ascii=False)
    receipts = []

    def progress(event):
        if request.includeUsage and event.get("type") == "usage":
            # Never forward call IDs, provider payloads, or generated text as usage.
            from .model_usage import count
            receipts.append({key: count(event.get(key)) for key in
                             ("inputTokens", "outputTokens", "cachedInputTokens")})
        on_progress(event)

    on_progress({"type": "progress", "phase": "starting", "attempt": 1, "elapsedSeconds": 0})
    try:
        # Also bound providers that do not use the CLI transport.
        async with asyncio.timeout(execution_budget()[2] + 5):
            if profile:
                text = await workspace_text.infer(profile, request.prompt, user, progress=progress, json_output=request.jsonOutput)
            else:
                text = await complete_fixed_text(request.prompt, user, progress, request.configuration, thinking=request.snapshot.get("thinking"),
                                                 json_output=request.jsonOutput)
    except TimeoutError as exc:
        raise CodexCliTimeout("固定工序模型生成达到总时限，未保存成果；可继续执行", kind="total") from exc
    if not isinstance(text, str) or not text.strip():
        raise ValueError("模型未返回文本，不生成空产物")
    result = {"content": text, "modelSnapshot": request.snapshot}
    if request.includeUsage:
        # Preserve unknowns on missing receipts or partial counts across retries.
        result["usage"] = {
            key: sum(row[key] for row in receipts) if receipts and all(row[key] is not None for row in receipts) else None
            for key in ("inputTokens", "outputTokens", "cachedInputTokens")
        }
    return result
