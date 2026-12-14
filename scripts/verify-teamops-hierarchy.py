"""Real, destructive-to-test-state acceptance on an isolated local instance only.

Creates 10 departments, each with a manager and individual contributors. Uses
the public invitation, membership, task and inbox endpoints; no database access.
Distinct sessions, 12 simultaneous requests by default. Optional mixed-load
profiling only runs against the local service started by --isolated.
"""
import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from datetime import datetime, timedelta, timezone
import os
from pathlib import Path
import runpy
import secrets
import tempfile
from time import perf_counter
from urllib.parse import urlparse
from uuid import uuid4

import httpx


def main():
    helpers = runpy.run_path(str(Path(__file__).with_name("verify-teamops-enterprise.py")))
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--isolated", action="store_true", help="Start the packaged JAR with a temporary database")
    parser.add_argument("--members", choices=(100, 1000), type=int, default=int(os.getenv("TEAMOPS_TEST_MEMBERS", "100")))
    parser.add_argument("--parallel", type=int, default=12, help="Simultaneous operations on isolated data, 1..96")
    parser.add_argument("--mixed", action="store_true", help="Read today, inbox and revision while tasks change")
    parser.add_argument("--java", default="java")
    parser.add_argument("--jar", type=Path, default=helpers["DEFAULT_JAR"])
    args = parser.parse_args()
    if not __debug__:
        parser.error("Run without -O, assertions are required")
    if not 1 <= args.parallel <= 96 or (not args.isolated and (args.mixed or args.parallel != 12)):
        parser.error("Use --isolated for custom load profiles, parallelism 1..96")
    if args.isolated:
        password = secrets.token_urlsafe(32)
        with tempfile.TemporaryDirectory(prefix="teamops-hierarchy-") as tmp:
            with helpers["backend"](args.java, args.jar.resolve(), Path(tmp), password) as port:
                verify(f"http://127.0.0.1:{port}", args.members, "organizer", password, args.parallel, args.mixed)
    else:
        verify(os.environ.get("TEAMOPS_URL", "http://127.0.0.1:5174").rstrip("/"), args.members,
               os.environ["FINFLOW_TEST_USERNAME"], os.environ["FINFLOW_TEST_PASSWORD"])


def verify(origin, count, username, password, parallel=12, mixed=False):
    if urlparse(origin).hostname not in {"127.0.0.1", "localhost", "::1"}:
        raise SystemExit("Use an isolated local instance.")
    if count not in (100, 1000):
        raise SystemExit("Choose 100 or 1000 test accounts.")
    names = [f"check-{uuid4().hex[:16]}" for _ in range(count)]
    team_size = count // 10
    staff = [i for i in range(count) if i % team_size]
    managers = list(range(0, count, team_size))
    started = perf_counter()

    def log(text):
        print(f"{perf_counter() - started:.1f}s {text}", flush=True)

    with ExitStack() as stack, ThreadPoolExecutor(max_workers=parallel) as pool:
        def client():
            return stack.enter_context(httpx.Client(base_url=origin + "/api/", trust_env=False, timeout=60,
                limits=httpx.Limits(max_keepalive_connections=2, keepalive_expiry=2)))
        admin = client()
        admin.post("auth/login", json={"username": username, "password": password}).raise_for_status()
        people = [client() for _ in names]

        def post(session, route, **data):
            response = session.post("teamops/" + route, json=dict(data, confirmed=True, requestId=str(uuid4())))
            return response.raise_for_status().json()

        def invite(i):
            invitation = admin.post("auth/invitations", json={"username": names[i], "reset": False})
            token = invitation.raise_for_status().json()["token"]
            people[i].post("auth/accept-invite", json={"token": token,
                "password": secrets.token_urlsafe(30) + "a9!"}).raise_for_status()

        route = post(admin, "tenants", name="分层隔离验收 " + names[0])["id"] + "/"
        units = [post(admin, route + "units", name=f"业务部 {i + 1}", kind="DEPARTMENT")["id"]
                 for i in range(10)]
        # Leave headroom under the invitation endpoint's in-flight limit.
        invitations = stack.enter_context(ThreadPoolExecutor(max_workers=6))
        for lead in managers:
            group = range(lead, lead + team_size)
            list(invitations.map(invite, group))
            members = [dict(username=names[i], displayName=f"成员 {i}", unitId=units[lead // team_size],
                            role="MANAGER" if i == lead else "MEMBER", manager="" if i == lead else names[lead])
                       for i in group]
            assert len(post(admin, route + "members/batch", members=members)) == team_size
            if team_size == 100:
                log(f"enrolled {lead + team_size} of {count}")
        log(f"activated and enrolled {count} accounts across 10 departments")
        deadline = (datetime.now(timezone.utc) + timedelta(days=5)).isoformat()

        def assign(i):
            lead = i // team_size * team_size
            return post(people[lead], route + "tasks", title=f"复核 {i}", criteria="现场核对",
                        unitId=units[i // team_size], owner=names[i], reviewer=names[lead], dueAt=deadline)["task"]

        pending = dict(zip(staff, pool.map(assign, staff)))
        assert len({task["id"] for task in pending.values()}) == len(staff)
        log(f"{len(pending)} tasks assigned by department managers")

        def read(session, path):
            return session.get("teamops/" + path).raise_for_status().json()

        def work(i):
            task = pending[i]
            inbox = read(people[i], "inbox?filter=CLAIM")
            assert inbox["total"] == 1 and inbox["items"][0]["id"] == task["id"]
            for action, fields in [("CLAIM", {}), ("PROGRESS", {"progress": 70, "note": "已核对 70%"}),
                                   ("SUBMIT", {"note": "等待核验", "noEvidenceReason": "线下核验"})]:
                task = post(people[i], route + "tasks/" + task["id"] + "/actions",
                            action=action, version=task["version"], **fields)["task"]
            assert task["status"] == "SUBMITTED"
            return task

        if mixed:
            # Individual sessions read their own tasks concurrently. Managers poll while reports arrive.
            def sample(i):
                before = perf_counter()
                if i in managers:
                    data = read(people[i], route + "today")
                    assert all(t["owner"] in names[i+1:i+team_size] for t in data["queue"]["items"])
                    kind = "today"
                elif i % 3:
                    revision = read(people[i], route + "revision")
                    assert revision["revision"] > 0
                    kind = "revision"
                else:
                    data = read(people[i], "inbox?size=5")
                    assert all(t["id"] == pending[i]["id"] for t in data["items"])
                    kind = "inbox"
                return kind, (perf_counter()-before)*1000

            requests, writes = [], {}
            load_start = perf_counter()
            for i in range(count):
                requests.append(pool.submit(sample, i))
                if i not in managers:
                    writes[i] = pool.submit(work, i)
            submitted = {i: future.result() for i, future in writes.items()}
            samples = [f.result() for f in requests]
            log(f"mixed run: {len(samples)} sampled reads, {len(submitted)} member workflows, "
                f"at most {parallel} concurrent requests, elapsed {perf_counter()-load_start:.1f}s")
            for label in ("today", "inbox", "revision"):
                times = sorted(ms for name, ms in samples if name == label)
                log(f"{label}: {len(times)} requests, p50={times[(len(times)-1)//2]:.0f}ms "
                    f"p95={times[(len(times)*95+99)//100-1]:.0f}ms max={times[-1]:.0f}ms")
        else:
            submitted = dict(zip(staff, pool.map(work, staff)))
        log("all contributors saw exactly their own task, claimed, updated and submitted")
        progress = read(admin, route + "tasks?filter=SUBMITTED&size=1")
        assert progress["total"] == len(staff)
        buckets = [g for g in progress["groups"] if g["dimension"] == "project"]
        assert sum(g["formal"] for g in buckets) == len(staff)
        assert sum(g["progressSum"] for g in buckets) == len(staff) * 100
        assert sum(g["accepted"] for g in buckets) == 0
        assert progress["counts"]["MY_REVIEW"] == 0
        for lead in managers:
            review = read(people[lead], "inbox?filter=REVIEW&size=100")
            assert review["total"] == team_size - 1
            assert {t["id"] for t in review["items"]} == {
                submitted[i]["id"] for i in range(lead + 1, lead + team_size)}
            dashboard = read(people[lead], route + "tasks?filter=PRIORITY&size=1")
            assert dashboard["total"] == dashboard["counts"]["MY_REVIEW"] == team_size - 1
            focus = read(people[lead], route + "today")
            assert focus["queue"]["total"] == focus["queue"]["assigned"] == team_size - 1
            assert all(t["reason"] == "MY_REVIEW" and t["owner"] in names[lead+1:lead+team_size]
                       for t in focus["queue"]["items"])
            other = submitted[(lead + team_size) % count + 1]
            assert people[lead].get("teamops/" + route + "tasks/" + other["id"]).status_code == 403

        def accept(i):
            task = submitted[i]
            accepted = post(people[i // team_size * team_size], route + "tasks/" + task["id"] + "/actions",
                            action="ACCEPT", note="已核验", version=task["version"])["task"]
            assert accepted["status"] == "ACCEPTED"
            assert read(people[i], "inbox")["total"] == 0

        list(pool.map(accept, staff))
        result = read(admin, route + "tasks?size=1")
        assert result["counts"]["ACCEPTED"] == result["total"] == len(staff)
        assert all(read(people[i], "inbox")["total"] == 0 for i in managers)
        assert all(read(people[i], route + "today")["queue"]["total"] == 0 for i in managers)
        log(f"PASS {len(staff)} accepted, 10 peer department denials, no actionable items remaining")


if __name__ == "__main__":
    main()
