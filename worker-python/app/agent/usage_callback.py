"""Collect LangChain model calls using only provider-reported numeric fields."""
from langchain_core.callbacks import AsyncCallbackHandler
from ..model_usage import receipt


class UsageCallback(AsyncCallbackHandler):
    def __init__(self, queue):
        self.queue = queue
        self.repairing = False

    async def on_chat_model_start(self, serialized, messages, *, run_id, metadata=None, **kwargs):
        self.queue.put_nowait({"type": "model_start", "callId": str(run_id),
                               "model": (metadata or {}).get("ls_model_name") or "Agent 模型",
                               "retry": self.repairing})

    async def on_llm_end(self, response, *, run_id, **kwargs):
        # One chat request yields one generation group; never sum repeated candidates.
        group = response.generations[0] if response.generations else []
        message = getattr(group[0], "message", None) if group else None
        usage = getattr(message, "usage_metadata", None) or {}
        cached = (usage.get("input_token_details") or {}).get("cache_read")
        self.queue.put_nowait(receipt({"callId": str(run_id)}, usage.get("input_tokens"),
                                      usage.get("output_tokens"), cached))

    async def on_llm_error(self, error, *, run_id, **kwargs):
        self.queue.put_nowait(receipt({"callId": str(run_id)}))
