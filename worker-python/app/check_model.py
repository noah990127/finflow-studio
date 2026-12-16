"""Check the fixed inference configuration locally. Only --probe makes a request."""
import argparse
import asyncio
import json
import logging


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--expected-base-url", help="Exact base URL approved by the operator")
    parser.add_argument("--probe", action="store_true", help="Send a fixed, non-business text prompt (may incur charges)")
    args = parser.parse_args()
    if args.probe and not args.expected_base_url:
        parser.error("--probe requires --expected-base-url")

    # Import settings inside the diagnostic boundary. Never include provider messages,
    # configuration values, secret paths, user inputs or response text in the result.
    logging.disable(logging.CRITICAL)
    result = {"ok": False, "stage": "configuration"}
    try:
        from .config import valid_model_gateway
        from .fixed_work import FixedModelRequest, execute_model, model_snapshot

        snapshot = model_snapshot()
        result["provider"] = "openai" if snapshot["provider"] == "codex" else "deepseek"
        if not snapshot["model"].strip() or not valid_model_gateway(snapshot["baseUrl"]) or snapshot["tools"]:
            return 1
        if args.expected_base_url is not None and snapshot["baseUrl"] != args.expected_base_url:
            result["stage"] = "base_url_mismatch"
            return 1
        if args.probe:
            result["stage"] = "inference"
            request = FixedModelRequest(snapshot=snapshot, prompt="Reply with the input word in uppercase only.",
                                        inputs={"word": "harmony"})
            reply = asyncio.run(execute_model(request))
            if reply["content"].strip() != "HARMONY":
                result["stage"] = "unexpected_answer"
                return 1
        result["ok"] = True
        return 0
    except Exception:
        return 1
    finally:
        print(json.dumps(result))


if __name__ == "__main__":
    raise SystemExit(main())
