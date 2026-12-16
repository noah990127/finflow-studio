"""Exercise real users against a fresh, local Spring Boot + PostgreSQL instance."""
import argparse
import asyncio
from collections import Counter
from contextlib import contextmanager
from datetime import datetime, timedelta, timezone
import hashlib
import json
import math
import os
from pathlib import Path
import resource
import secrets
import shutil
import socket
import ssl
import subprocess
import tempfile
from time import perf_counter, sleep
from uuid import uuid4

import httpx


class CheckFailed(Exception):
    """Safe diagnostic, never include request bodies, response bodies or headers."""


def require(condition, message):
    if not condition:
        raise CheckFailed(message)


def emit(**fields):
    print(json.dumps(fields, ensure_ascii=False), flush=True)


def local_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return str(sock.getsockname()[1])


@contextmanager
def isolated_server(jar):
    require(os.geteuid() != 0, "initdb requires an unprivileged user")
    for tool in ("initdb", "pg_ctl", "java"):
        require(shutil.which(tool), "Missing executable: " + tool)
    with tempfile.TemporaryDirectory(prefix="teamops-capacity-") as directory:
        root = Path(directory)
        # No inherited database URL, Spring profiles, connector credentials or proxy.
        env = dict(PATH=os.environ["PATH"], HOME=directory, LANG="C.UTF-8", TMPDIR=directory)
        pg_port = local_port()
        db_password = secrets.token_urlsafe(36)
        credentials = root / "password"
        credentials.write_text(db_password + "\n", encoding="utf-8")
        data = root / "pg"

        def run(*args):
            subprocess.run(args, check=True, cwd=root, env=env,
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

        run("initdb", "-D", data, "--auth=scram-sha-256", "--encoding=UTF8", "--no-locale",
            "--username=capacity_test", "--pwfile", credentials)
        credentials.unlink()
        pg = ("pg_ctl", "-D", data, "-w")
        run(*pg, "-l", root / "pg.log", "-o", f"-p {pg_port} -h 127.0.0.1 -k ''", "start")
        try:
            port = local_port()
            origin = "http://127.0.0.1:" + port
            password = secrets.token_urlsafe(32)
            app_env = dict(env, SERVER_ADDRESS="127.0.0.1", SERVER_PORT=port,
                           DATABASE_URL=f"jdbc:postgresql://127.0.0.1:{pg_port}/postgres",
                           DATABASE_DRIVER="org.postgresql.Driver", DATABASE_USERNAME="capacity_test",
                           DATABASE_PASSWORD=db_password, FINFLOW_AUTH_ENABLED="true",
                           FINFLOW_AUTH_DEFAULT_USERNAME=username(0), FINFLOW_AUTH_DEFAULT_PASSWORD=password,
                           FINFLOW_AUTH_JWT_SECRET=secrets.token_urlsafe(48),
                           WORKER_BASE_URL="http://127.0.0.1:1", FINFLOW_TEAMOPS_SCAN_START_MS="3600000")
            with (root / "app.log").open("wb") as log:
                app = subprocess.Popen(["java", "-XX:ActiveProcessorCount=2", "-Xmx1152m", "-jar", jar],
                                       cwd=root, env=app_env, stdout=log, stderr=subprocess.STDOUT)
                try:
                    with httpx.Client(base_url=origin, trust_env=False, timeout=2) as health:
                        for _ in range(240):
                            require(app.poll() is None, "Spring startup failed")
                            try:
                                if health.get("/actuator/health").status_code == 200:
                                    break
                            except httpx.HTTPError:
                                pass
                            sleep(0.5)
                        else:
                            raise CheckFailed("Spring health check timed out")
                    yield origin, password
                finally:
                    if app.poll() is None:
                        app.terminate()
                        try:
                            app.wait(timeout=20)
                        except subprocess.TimeoutExpired:
                            app.kill()
                            app.wait()
        finally:
            run(*pg, "-m", "fast", "stop")


def username(i):
    return f"capacity{i:04d}"


async def api(client, path, body=None, expected=200):
    response = await client.request("POST" if body is not None else "GET", path, json=body)
    require(response.status_code == expected, f"HTTP {response.status_code} expected {expected} {path}")
    return response.json() if expected == 200 else None


async def write(client, path, **fields):
    return await api(client, path, dict(fields, requestId=str(uuid4()), confirmed=True))


async def limited(indices, limit, operation):
    slots = asyncio.Semaphore(limit)

    async def one(i):
        async with slots:
            return await operation(i)

    return await asyncio.gather(*(one(i) for i in indices))


async def provision(clients, password):
    admin = clients[0]
    await api(admin, "auth/me", expected=401)
    login = await api(admin, "auth/login", dict(username=username(0), password=password))
    require(login["admin"] and login["username"] == username(0), "admin identity mismatch")

    async def activate(i):
        invite = await api(admin, "auth/invitations", dict(username=username(i), reset=False))
        identity = await api(clients[i], "auth/accept-invite",
                             dict(token=invite["token"], password=secrets.token_urlsafe(32)))
        require(identity["username"] == username(i) and not identity["admin"], "invite identity mismatch")
        if i % 100 == 0:
            emit(stage="activation", account_index=i)

    await limited(range(1, len(clients)), 3, activate)


async def run_test(origin, password, options):
    context = ssl.create_default_context()
    limits = httpx.Limits(max_connections=4, max_keepalive_connections=2, keepalive_expiry=10)
    clients = [httpx.AsyncClient(base_url=origin + "/api/", trust_env=False, verify=context,
                                 limits=limits, timeout=60) for _ in range(options.users)]
    try:
        start = perf_counter()
        await provision(clients, password)
        emit(stage="accounts", users=options.users, seconds=round(perf_counter() - start, 2))
        return await workload(clients, options)
    finally:
        await asyncio.gather(*(client.aclose() for client in clients))


async def measure(label, indices, limit, operation):
    """Each scheduled item performs exactly one request and validates its response."""
    errors = Counter()
    elapsed = []
    active = peak = 0
    start = last_start = perf_counter()

    async def timed(i):
        nonlocal active, peak, last_start
        active += 1
        peak = max(peak, active)
        before = last_start = perf_counter()
        try:
            await operation(i)
        except Exception as error:
            # Bucket errors without logging a URL, session or payload.
            key = str(error).split(" expected ")[0] if isinstance(error, CheckFailed) else type(error).__name__
            errors[key] += 1
        finally:
            elapsed.append((perf_counter() - before) * 1000)
            active -= 1

    await limited(indices, limit, timed)
    wall = perf_counter() - start
    elapsed.sort()
    n = len(elapsed)
    failures = sum(errors.values())
    latency = {f"p{p}_ms": round(elapsed[math.ceil(n*p/100)-1], 1) for p in (50, 95, 99)}
    emit(stage=label, requests=n, peak_inflight=peak, launch_window_ms=round((last_start-start)*1000, 1),
         **latency, max_ms=round(elapsed[-1], 1), seconds=round(wall, 3), rps=round(n/wall, 1),
         failures=failures, error_pct=round(100*failures/n, 3), errors=errors)
    require(failures == 0, "Failed stage " + label)


async def workload(clients, options):
    users = len(clients)
    reads = options.concurrency
    writes = options.write_concurrency
    admin = clients[0]
    start = perf_counter()
    tenant = (await write(admin, "teamops/tenants", name="分层容量验收"))["id"]
    root = f"teamops/{tenant}/"
    # 0 = admin, 1 = leader, followed by department managers, team leads, then staff.
    departments = range(2, 7 if users >= 47 else 4)
    team_count = min(4 * len(departments), (users - departments.stop) // 2)
    teams = range(departments.stop, departments.stop + team_count)
    staff = range(teams.stop, users)
    units = {}
    boss = {i: 1 for i in departments}
    for i in departments:
        dept = await write(admin, root + "units", kind="DEPARTMENT", name=f"业务部 {i}")
        units[i] = dept["id"]
    for i in teams:
        boss[i] = departments[(i - teams.start) % len(departments)]
        team = await write(admin, root + "units", kind="TEAM", name=f"交付组 {i}", parentId=units[boss[i]])
        units[i] = team["id"]
    for i in staff:
        boss[i] = teams[(i - staff.start) % len(teams)]
        units[i] = units[boss[i]]
    roster = [dict(username=username(i), displayName=f"验收成员 {i}", unitId=units.get(i, ""),
                   manager=username(boss[i]) if i in boss else "",
                   role="LEADER" if i == 1 else "MEMBER" if i in staff else "MANAGER")
              for i in range(1, users)]
    for offset in range(0, len(roster), 100):
        batch = roster[offset:offset+100]
        saved = await write(admin, root + "members/batch", members=batch)
        require({m["username"] for m in saved} == {m["username"] for m in batch}, "roster mismatch")

    projects = {}
    reports = {i: set() for i in range(staff.start)}
    for i in staff:
        for manager in (0, 1, boss[boss[i]], boss[i]):
            reports[manager].add(i)
    for i in teams:
        project = await write(admin, root + "projects", name=f"交付项目 {i}", unitId=units[i],
                              owner=username(i), memberIds=[username(j) for j in sorted(reports[i])],
                              goal="核对分层进展", status="ACTIVE")
        projects[i] = project["id"]
    emit(stage="organization", departments=len(departments), teams=len(teams), projects=len(projects),
         staff=len(staff), seconds=round(perf_counter() - start, 2))

    tasks = {}
    deadline = (datetime.now(timezone.utc) + timedelta(days=5)).isoformat()

    async def assign(i):
        manager = boss[i]
        task = (await write(clients[manager], root + "tasks", title=f"验收交付 {i}",
                            unitId=units[i], projectId=projects[manager], criteria="核对并提交结果",
                            owner=username(i), reviewer=username(manager), dueAt=deadline))["task"]
        require(task["owner"] == username(i) and task["status"] == "PENDING_CLAIM", "assignment mismatch")
        tasks[i] = task

    await measure("assign", staff, writes, assign)
    require(len({t["id"] for t in tasks.values()}) == len(staff), "duplicate tasks")

    def task_path(i):
        return root + "tasks/" + tasks[i]["id"]

    async def denied(i):
        # Includes every department manager, team lead and contributor.
        department = i if i in departments else boss[i] if i in teams else boss[boss[i]]
        other = next(j for j in staff if boss[boss[j]] != department)
        await api(clients[i], task_path(other), expected=403)

    await measure("cross_department_403", range(2, users), min(32, reads), denied)

    async def identity(i):
        me = await api(clients[i], "auth/me")
        require(me["username"] == username(i) and me["admin"] == (i == 0), "session mismatch")

    await limited(range(users), min(32, reads), identity)
    versions = set()

    async def revision(i):
        digest = (await api(clients[i], "teamops/inbox/revision"))["revision"]
        require(len(digest) == 64 and digest not in versions, "revision mismatch")
        versions.add(digest)

    async def overview(i, state):
        data = await api(clients[i], root + f"tasks?filter={state}&size=5")
        visible = {tasks[j]["id"] for j in reports[i]}
        rows = {item["id"] for item in data["items"]}
        require(data["total"] == data["counts"][state] == len(visible), "management count mismatch")
        require(rows <= visible and len(rows) == min(5, len(visible)), "management scope mismatch")
        groups = [g for g in data["groups"] if g["dimension"] == "project"]
        require(sum(g["formal"] for g in groups) == len(visible), "project count mismatch")
        progress = {"OPEN": 0, "IN_PROGRESS": 70, "ACCEPTED": 100}[state]
        require(sum(g["progressSum"] for g in groups) == progress * len(visible), "progress mismatch")
        require(sum(g["accepted"] for g in groups) == (len(visible) if state == "ACCEPTED" else 0),
                "acceptance count mismatch")

    async def dashboard(i, state):
        if i not in staff:
            return await overview(i, state)
        data = await api(clients[i], "teamops/inbox?size=5")
        if state == "ACCEPTED":
            require(data["total"] == 0 and not data["items"], "closed task in inbox")
            return
        require(data["total"] == 1 and len(data["items"]) == 1, "personal count mismatch")
        item = data["items"][0]
        require(item["id"] == tasks[i]["id"] and item["owner"] == username(i)
                and item["role"] == "OWNER" and item["status"] == tasks[i]["status"]
                and item["progress"] == tasks[i]["progress"], "personal task mismatch")

    async def badges(label, state):
        if not options.counts_only:
            return

        async def check(i):
            data = await api(clients[i], "teamops/inbox?countsOnly=true")
            owned = int(i in staff and state != "ACCEPTED")
            reviews = len(reports[i]) if i in teams and state == "SUBMITTED" else 0
            counts = data["counts"]
            require(data["items"] == [] and data["total"] == counts["ALL"] == owned + reviews,
                    "badge count or payload mismatch")
            require(counts["OWNED"] == owned and counts["REVIEW"] == reviews
                    and counts["CLAIM"] == (owned if state == "OPEN" else 0)
                    and counts["SUBMITTED"] == (owned + reviews if state == "SUBMITTED" else 0)
                    and counts["AI_ATTENTION"] == 0, "badge scope mismatch")

        await measure(label, range(users), reads, check)

    for round_no in range(1, options.rounds+1):
        versions.clear()
        await measure(f"revision_{round_no}", range(users), reads, revision)
        await measure(f"open_{round_no}", range(users), reads, lambda i: dashboard(i, "OPEN"))
        await badges(f"badges_open_{round_no}", "OPEN")

    async def transition(action, expected, **fields):
        async def change(i):
            actor = boss[i] if action == "ACCEPT" else i
            task = (await write(clients[actor], task_path(i) + "/actions", action=action,
                                version=tasks[i]["version"], **fields))["task"]
            require(task["id"] == tasks[i]["id"] and task["status"] == expected
                    and task["version"] > tasks[i]["version"], "transition mismatch")
            tasks[i] = task

        await measure(action.lower(), staff, writes, change)

    await transition("CLAIM", "IN_PROGRESS")
    await transition("PROGRESS", "IN_PROGRESS", note="核对完成 70%", progress=70)
    await measure("progress_visible", range(users), reads, lambda i: dashboard(i, "IN_PROGRESS"))
    await transition("SUBMIT", "SUBMITTED", note="已现场核对", noEvidenceReason="线下核验")

    async def review(i):
        data = await api(clients[i], "teamops/inbox?filter=REVIEW&size=100")
        require(data["total"] == len(reports[i]) and
                {t["id"] for t in data["items"]} == {tasks[j]["id"] for j in reports[i]}, "review queue mismatch")

    await measure("review", teams, reads, review)
    await badges("badges_submitted", "SUBMITTED")
    await transition("ACCEPT", "ACCEPTED", note="验收通过")
    await measure("accepted_visible", range(users), reads, lambda i: dashboard(i, "ACCEPTED"))
    await badges("badges_closed", "ACCEPTED")
    emit(stage="PASS", users=users, accepted=len(staff), seconds=round(perf_counter()-start, 2))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    default = Path(__file__).resolve().parents[1] / "backend-java/target/finbtp-backend-0.1.0-SNAPSHOT.jar"
    parser.add_argument("--jar", type=Path, default=default)
    parser.add_argument("--users", type=int, default=1000, help="Total distinct accounts, 10..1000")
    parser.add_argument("--concurrency", type=int, help="Concurrent readers, default all accounts")
    parser.add_argument("--write-concurrency", type=int, default=20, help="Concurrent writers, 1..80")
    parser.add_argument("--rounds", type=int, default=1, help="Repeat revision and initial dashboard reads 1..10 times")
    parser.add_argument("--counts-only", action="store_true", help="Also test the lightweight inbox badge endpoint")
    args = parser.parse_args()
    if args.concurrency is None:
        args.concurrency = args.users
    if not 10 <= args.users <= 1000 or not 1 <= args.concurrency <= args.users:
        parser.error("Choose 10..1000 users and 1..users concurrent readers")
    if not 1 <= args.write_concurrency <= 80 or not 1 <= args.rounds <= 10:
        parser.error("Choose 1..80 concurrent writers and 1..10 rounds")
    jar = args.jar.resolve()
    try:
        require(jar.is_file(), "Build the Spring Boot jar first")
        soft, _ = resource.getrlimit(resource.RLIMIT_NOFILE)
        require(soft == resource.RLIM_INFINITY or soft >= args.users + 200,
                "Increase the file descriptor limit, for example ulimit -n 4096")
        with jar.open("rb") as source:
            digest = hashlib.file_digest(source, "sha256").hexdigest()
        emit(stage="config", jar_sha256=digest, users=args.users, readers=args.concurrency,
             writers=args.write_concurrency, rounds=args.rounds, counts_only=args.counts_only)
        with isolated_server(jar) as (origin, password):
            asyncio.run(run_test(origin, password, args))
    except Exception as error:
        emit(stage="FAIL", error=str(error) if isinstance(error, CheckFailed) else type(error).__name__)
        raise SystemExit(1) from None


if __name__ == "__main__":
    main()
