"""The shared site model in inference-only mode. No session credentials or MCP access."""
import asyncio
from contextlib import aclosing
from dataclasses import dataclass, field
import hashlib
import json
from pathlib import Path
import re
import shutil

from .config import settings, valid_model_gateway


def selected():
    # A worker with only legacy API credentials must never use an incidentally installed CLI.
    return settings.agent_enabled and (
        settings.agent_runtime == "opencode" or settings.agent_runtime == "codex-cli" and (
            settings.explicit_runtime or bool(settings.codex_cli_path or settings.codex_cli_model)))


@dataclass(frozen=True)
class SiteText:
    runtime: str
    model: str
    base_url: str = ""
    api: object = field(default=None, repr=False)
    providers: dict | None = field(default=None, repr=False)
    resolved_model: str = ""

    def snapshot(self):
        value = dict(provider="workspace", runtime=self.runtime, model=self.model, baseUrl=self.base_url,
                     transport="chat-completions" if self.api else "isolated-cli",
                     tools=[], executorVersion=1, executor="workspace-text-v1")
        if self.runtime == "codex-cli":
            value.update(reasoning=settings.codex_cli_reasoning_effort, forceHttp=settings.codex_cli_force_http)
        if self.resolved_model:
            value["resolvedModel"] = self.resolved_model
        if self.api:
            value["maxOutputTokens"] = settings.fixed_model_max_output_tokens
        value["hash"] = hashlib.sha256(json.dumps(value, sort_keys=True).encode()).hexdigest()
        return value


_SECRET = re.compile(r"(?:^|/)(?:sk-|gh[pousr]_|github_pat_)[a-zA-Z0-9_-]{10,}", re.I)


def _identifier(value):
    if not re.fullmatch(r"[a-zA-Z0-9_./:-]{1,160}", value) or "://" in value or _SECRET.search(value):
        raise ValueError("Invalid site model")
    return value


def resolve():
    """Load exactly one approved transport. No calls to the CLI or provider here."""
    from .llm import llm
    if not selected():
        raise ValueError("工作台模型未启用")
    try:
        if settings.agent_runtime == "codex-cli":
            if not llm._codex_cli_path():
                raise ValueError("Missing CLI")
            return SiteText("codex-cli", _identifier(llm._codex_cli_model() or "codex-cli-default"))
        from .agent.opencode_runtime import configured_providers
        from .agent.model_text import _opencode_api
        name = _identifier(settings.opencode_model)
        provider_id, sep, model_id = name.partition("/")
        if not sep or not model_id or not provider_id:
            raise ValueError("Expected provider/model")
        providers = configured_providers(json.loads(Path(settings.opencode_provider_config).read_text(encoding="utf-8")))
        provider = providers[provider_id]
        model = provider.get("models", {}).get(model_id, {})
        resolved = _identifier(model.get("id", model_id))
        base = provider.get("options", {}).get("baseURL", "")
        if provider.get("api") or "baseURL" in model.get("options", {}) or model.get("provider", {}).get("api"):
            # A model-specific endpoint would make the public endpoint pin misleading.
            raise ValueError("Ambiguous endpoint")
        if not isinstance(base, str) or base and (not valid_model_gateway(base) or _SECRET.search(base)):
            raise ValueError("Invalid endpoint")
        api = _opencode_api(provider, model_id)
        if not api and not shutil.which(settings.opencode_cli_path):
            raise ValueError("Missing CLI")
        return SiteText("opencode", name, base, api, {provider_id: provider}, resolved if resolved != model_id else "")
    except (OSError, TypeError, KeyError, ValueError, AttributeError, RuntimeError):
        # Neither provider paths and contents nor Pydantic validation errors can go to callers.
        raise ValueError("工作台模型配置无效，请检查站点运行时、模型和授权配置") from None


def available():
    try:
        return resolve()
    except ValueError:
        return None


def _json_object(text, requested):
    """Allow just one fenced object. Never recover partial JSON from prose or failed runs."""
    if not requested or not isinstance(text, str):
        return text
    fenced = re.fullmatch(r"```(?:json)?[ \t]*\r?\n(.*?)\r?\n```", text.strip(), re.S | re.I)
    if not fenced:
        return text
    candidate = fenced.group(1).strip()

    def reject_nonfinite(_):
        raise ValueError

    try:
        value = json.loads(candidate, parse_constant=reject_nonfinite)
    except (ValueError, RecursionError):
        return text
    return candidate if isinstance(value, dict) else text


async def infer(profile, system, user, *, progress=lambda e: None, json_output=False, chunk=None):
    """Bounded text invocation. The validated profile is reused even if config files rotate."""
    from .llm import llm, CodexCliTimeout
    from .fixed_text_api import complete_api_text, FixedInferenceError
    from .fixed_work import execution_budget
    first, idle, total = execution_budget()
    if json_output:
        system += "\n只输出合法 JSON 对象，禁止 Markdown 代码围栏。"
    if profile.api:
        return await complete_api_text("workspace", profile.api, system, user,
                                       first_token_seconds=first, idle_seconds=idle, total_seconds=total,
                                       on_progress=progress, json_output=json_output, on_chunk=chunk)
    try:
        async with asyncio.timeout(total):
            if profile.runtime == "codex-cli":
                text = await llm._complete_codex_cli(system, user, idle_seconds=idle, total_seconds=total,
                                                    on_progress=progress, pinned_model=profile.model)
                return _json_object(text, json_output)
            from .agent.opencode_runtime import TextInference, run_opencode_stream
            request = TextInference(llm._codex_cli_prompt(system, user), timeout_seconds=total,
                                    idle_timeout_seconds=idle, providers=profile.providers)
            async with aclosing(run_opencode_stream(request)) as events:
                async for event in events:
                    if event["type"] in ("model_start", "usage"):
                        progress(event)
                    elif event["type"] == "completed":
                        return _json_object(event["content"], json_output)
    except CodexCliTimeout:
        raise
    except TimeoutError:
        raise CodexCliTimeout("工作台文本生成达到总时限，未保存成果", kind="total") from None
    except (OSError, ValueError, RuntimeError):
        raise FixedInferenceError("workspace", "工作台模型未返回完整结果，请检查运行时和授权") from None
    raise FixedInferenceError("incomplete", "工作台模型未返回完整结果")


async def stream(profile, system, user):
    if profile.runtime == "codex-cli":
        from .llm import llm
        try:
            async for text in llm._stream_codex_cli(system, user, pinned_model=profile.model):
                yield text
        except (OSError, ValueError, RuntimeError):
            raise RuntimeError("工作台模型未返回完整结果，请检查运行时和授权") from None
    elif not profile.api:
        yield await infer(profile, system, user)
    else:
        chunks = asyncio.Queue()

        async def producer():
            try:
                await infer(profile, system, user, chunk=chunks.put_nowait)
            finally:
                chunks.put_nowait(None)

        task = asyncio.create_task(producer())
        try:
            while (text := await chunks.get()) is not None:
                yield text
            await task
        finally:
            if not task.done():
                task.cancel()
            await asyncio.gather(task, return_exceptions=True)
