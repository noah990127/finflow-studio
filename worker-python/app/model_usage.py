"""Numeric usage receipts only. Missing provider counts remain unknown."""
from uuid import uuid4


def count(value):
    return value if type(value) is int and 0 <= value <= 2**63 - 1 else None


def call_start(model):
    return {"type": "model_start", "callId": str(uuid4()), "model": model or "unknown"}


def receipt(call, input_tokens=None, output_tokens=None, cached=None):
    return {**call, "type": "usage", "inputTokens": count(input_tokens),
            "outputTokens": count(output_tokens), "cachedInputTokens": count(cached)}
