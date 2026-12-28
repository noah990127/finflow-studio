"""Bounded text-only requests outside the tool loop."""
from ..llm import llm
from .. import workspace_text
from .model_config import AgentModelConfig, custom_model


def _opencode_api(provider, model):
    """Only use direct HTTP if doing so exactly preserves the approved transport and model."""
    if provider.get("npm") not in {"@ai-sdk/openai-compatible", "@ai-sdk/deepseek"}:
        return None
    options = provider.get("options", {})
    selected = provider.get("models", {}).get(model, {})
    if (set(options) - {"baseURL", "apiKey"} or selected.get("options") or selected.get("headers")
            or selected.get("provider") or selected.get("id", model) != model):
        return None
    api_key, url = options.get("apiKey"), options.get("baseURL")
    if not isinstance(api_key, str) or not api_key or api_key.startswith("{") or not url:
        return None
    return AgentModelConfig(base_url=url, api_key=api_key, model=model)


async def _chat(config, system, user):
    reply = await custom_model(config, timeout=20).ainvoke([("system", system), ("human", user)])
    return reply.content


async def complete_text(system: str, user: str, override: AgentModelConfig | None = None):
    if override:
        if workspace_text.selected():
            raise ValueError("工作台模型不接受个人配置")
        return await _chat(override, system, user)
    if workspace_text.selected():
        profile = workspace_text.resolve()
        if profile.api:
            return await _chat(profile.api, system, user)
        return await workspace_text.infer(profile, system, user)
    if llm.configured:
        return await llm.complete(system, user)
    return None
