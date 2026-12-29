"""Bounded, synthetic inference and admission probe for a dedicated loopback llama.cpp server."""
import argparse
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from http.client import HTTPConnection, HTTPException
import json
from math import ceil
from threading import Barrier, Lock
from time import perf_counter, sleep


def call(port, path, payload=None):
    # Direct TCP to a loopback literal. No redirects, environment proxies, credentials or ambient model URLs.
    connection = HTTPConnection("127.0.0.1", port, timeout=30 if payload else 2)
    try:
        connection.request("POST" if payload else "GET", path, json.dumps(payload) if payload else None,
                           {"Content-Type": "application/json"})
        reply = connection.getresponse()
        body = reply.read(2_000_000)
        return reply.status, json.loads(body) if reply.status == 200 else None
    finally:
        connection.close()


def run(port, model, concurrency, slots):
    gate = Barrier(concurrency + 1, timeout=10)
    lock = Lock()
    pending = peak = 0

    def generate(index):
        nonlocal pending, peak
        expected = str(2350 + concurrency * 10 + index)
        body = {"model": model, "max_tokens": 10, "temperature": 0, "stream": False,
                "messages": [{"role": "user", "content": "仅输出这一行中的四位数字，不要解释：" + expected}]}
        gate.wait()
        start = perf_counter()
        with lock:
            pending += 1
            peak = max(peak, pending)
        tokens = 0
        try:
            status, data = call(port, "/v1/chat/completions", body)
            result = "http_" + str(status)
            if status == 200:
                tokens = int(data["usage"]["completion_tokens"])
                item = data["choices"][0]
                result = "ok" if (item["finish_reason"] == "stop" and 0 < tokens <= 10 and
                                  item["message"]["content"].strip() == expected) else "wrong_output"
        except (OSError, HTTPException, KeyError, ValueError, TypeError, IndexError) as exc:
            result = type(exc).__name__
        finally:
            with lock:
                pending -= 1
        return result, tokens, (perf_counter() - start) * 1000

    admission = Counter()
    busy = 0
    with ThreadPoolExecutor(max_workers=concurrency) as pool:
        requests = [pool.submit(generate, index) for index in range(concurrency)]
        gate.wait()
        while not all(f.done() for f in requests):
            try:
                code, _ = call(port, "/slots?fail_on_no_slot=1")
                admission[str(code)] += 1
                if code == 503:
                    busy = slots
                elif code == 200:
                    _, current = call(port, "/slots")
                    busy = max(busy, sum(bool(slot["is_processing"]) for slot in current))
            except (OSError, HTTPException, KeyError, ValueError, TypeError) as exc:
                admission[type(exc).__name__] += 1
            sleep(0.1)
        results = [f.result() for f in requests]
    outcomes = Counter(row[0] for row in results)
    latency = sorted(row[2] for row in results)
    # The burst is released by one barrier. Use longest client latency as its duration.
    elapsed = max(latency) / 1000
    return {"model": model.replace("\\", "/").split("/")[-1], "requests": concurrency, "peak_inflight": peak, "configured_slots": slots,
            "sampled_busy_slots": busy, "slot_probe_status": admission, "outcomes": outcomes,
            "error_rate": round(1 - outcomes["ok"] / concurrency, 4),
            "latency_ms": {"p" + str(p): round(latency[ceil(concurrency * p / 100) - 1], 1) for p in (50, 95, 99)},
            "elapsed_s": round(elapsed, 3), "ok_per_second": round(outcomes["ok"] / elapsed, 2),
            "generated_tokens": sum(row[1] for row in results)}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, default=18593)
    parser.add_argument("--isolated", required=True, action="store_true", help="confirm this local model is dedicated to testing")
    args = parser.parse_args()
    try:
        _, config = call(args.port, "/props")
        _, catalog = call(args.port, "/v1/models")
        slots = config["total_slots"]
        model = catalog["data"][0]["id"]
        if not config["endpoint_slots"] or not 1 <= slots <= 8 or not model:
            raise ValueError()
        code, current = call(args.port, "/slots")
        if code != 200 or len(current) != slots or any(slot["is_processing"] for slot in current):
            raise ValueError()
    except (OSError, HTTPException, ValueError, TypeError, KeyError, IndexError):
        parser.error("Need an idle local llama.cpp with 1 to 8 visible slots and a loaded model")
    for count in (4, 8):
        result = run(args.port, model, count, slots)
        print(json.dumps(result, ensure_ascii=False), flush=True)
        if result["error_rate"] or set(result["slot_probe_status"]) - {"200", "503"}:
            return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
