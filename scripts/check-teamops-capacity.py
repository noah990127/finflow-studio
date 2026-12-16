"""Check the actual 1000-writer regression for a particular build, with operator-specified budgets."""
import argparse
import hashlib
import json
import math
from pathlib import Path


def require(ok, message):
    if not ok:
        raise ValueError(message)


def check(rows, args):
    stages = {}
    for row in rows:
        stage = row["stage"]
        if stage == "hot_summary":
            stage = "hot_" + row["endpoint"]
        if "requests" in row:
            require(row["failures"] == 0 and row["requests"] == row["http_sends"], f"{stage} failed or resent")
        require(stage not in stages, "duplicate measurement " + stage)
        stages[stage] = row
    require(rows[-1]["stage"] == "regression_pass", "missing completed run")
    require(rows[-1]["nodes"] == args.nodes, "inconsistent node count")
    require(rows[-1]["accounts"] == 1027 and rows[-1]["writers"] == 1000, "need 1000 workers and 27 managers")
    require(stages["identity"]["requests"] == 1027 and stages["denied"]["requests"] == 1025, "incomplete access checks")
    require(rows[0]["counts_only"] and rows[0]["readers"] == 1000, "include --counts-only and 1000 readers")
    rounds = rows[0]["rounds"]
    require(rounds >= 1, "missing warm reads")
    mixed = rows[0].get("mixed_rounds", 0)
    require(0 <= args.mixed_rounds <= mixed <= 20, "insufficient mixed read/write rounds")
    suffixes = ["first", "paced", "burst"] + [f"hot_{i+1}" for i in range(rounds)]
    if mixed:
        size = rows[0]["writers"]
        require(1 <= size <= 80, "invalid mixed write concurrency")
        for i in range(1, mixed + 1):
            name = f"mixed_{i}"
            suffixes.append(name)
            require(stages[name]["requests"] == 2000 + math.ceil(1000 / size), f"incomplete {name}")
    for name, count in (("revision", 1000), ("inbox", 1000), ("badges", 1000), ("managers", 27)):
        for suffix in suffixes:
            require(stages[name + "_" + suffix]["requests"] == count, "incomplete reads for " + name)
        require(stages["hot_" + name]["samples"] == count * rounds, "unexpected warm sample count")
    for name in ("claim","write_paced","write_burst"):
        require(stages[name]["requests"] == 1000, "incomplete writes for " + name)
    for name in ("inbox_first","write_burst"):
        require(stages[name]["peak_inflight"] == 1000, "missing thousand-request burst in " + name)
    if args.watch or rows[0].get("watch"):
        for name in ("initial", "idle", "delta", "settled", "open", "write"):
            expected = 1 if name in ("open", "write") else 1000
            require(stages["watch_" + name]["requests"] == expected, "incomplete watch " + name)
        w = stages["watch_pass"]
        require((w["initial_204"],w["unchanged_204"],w["changed_200"],w["settled_204"]) == (1000,999,1,1000),
                "unexpected conditional refresh counts")
    for name, limit in (("hot_inbox",args.inbox), ("hot_managers",args.managers), ("write_burst",args.write)):
        value = stages[name]["p95_ms"]
        require(math.isfinite(limit) and 0 <= value <= limit, f"{name} P95 {value} ms exceeds {limit} ms")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("log", type=Path, help="JSONL from verify-teamops-capacity.py --regression --counts-only")
    parser.add_argument("--jar", type=Path, required=True)
    parser.add_argument("--nodes", type=int, choices=(1,2), required=True)
    parser.add_argument("--watch", action="store_true")
    parser.add_argument("--mixed-rounds", type=int, default=0, help="minimum mixed rounds required")
    for key in ("inbox", "managers", "write"):
        parser.add_argument("--" + key + "-p95-ms", type=float, required=True, dest=key)
    args = parser.parse_args()
    with args.jar.open("rb") as stream:
        digest = hashlib.file_digest(stream, "sha256").hexdigest()
    runs = []
    active = None
    try:
        for line in args.log.read_text(encoding="utf-8").splitlines():
            if not line.strip():
                continue
            row = json.loads(line)
            if row["stage"] == "candidate":
                active = None
                if row["jar_sha256"] == digest and row["nodes"] == args.nodes:
                    active = []
                    runs.append(active)
            if active is not None:
                active.append(row)
                if row["stage"] == "regression_pass":
                    active = None
        require(runs, "no matching build and node count")
        for rows in runs:
            check(rows, args)
    except (ValueError, KeyError, TypeError, IndexError) as error:
        raise SystemExit(f"FAIL capacity check ({error})") from error
    print(f"PASS {len(runs)} run(s) for {digest}, nodes={args.nodes}")


if __name__ == "__main__":
    main()
