"""Exercise real users against a fresh, local Spring Boot + PostgreSQL instance."""
import argparse
import asyncio
from collections import Counter
from contextlib import ExitStack, asynccontextmanager, contextmanager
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
from time import perf_counter, process_time, sleep
from types import SimpleNamespace
from urllib.parse import quote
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
def isolated_cluster(profile=False):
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
        preload = " -c shared_preload_libraries=pg_stat_statements" if profile else ""
        run(*pg, "-l", root / "pg.log", "-o", f"-p {pg_port} -h 127.0.0.1 -k ''{preload}", "start")
        try:
            yield SimpleNamespace(root=root, env=env, port=pg_port, db_password=db_password,
                                  password=secrets.token_urlsafe(32), signing_key=secrets.token_urlsafe(48))
        finally:
            run(*pg, "-m", "fast", "stop")


@contextmanager
def server(cluster, jar, database):
    root = Path(tempfile.mkdtemp(dir=cluster.root))
    port = local_port()
    origin = "http://127.0.0.1:" + port
    app_env = dict(cluster.env, SERVER_ADDRESS="127.0.0.1", SERVER_PORT=port,
                   DATABASE_URL=f"jdbc:postgresql://127.0.0.1:{cluster.port}/{database}",
                   DATABASE_DRIVER="org.postgresql.Driver", DATABASE_USERNAME="capacity_test",
                   DATABASE_PASSWORD=cluster.db_password, FINFLOW_AUTH_ENABLED="true",
                   FINFLOW_AUTH_DEFAULT_USERNAME=username(0), FINFLOW_AUTH_DEFAULT_PASSWORD=cluster.password,
                   FINFLOW_AUTH_JWT_SECRET=cluster.signing_key,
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
            yield origin
        finally:
            if app.poll() is None:
                app.terminate()
                try:
                    app.wait(timeout=20)
                except subprocess.TimeoutExpired:
                    app.kill()
                    app.wait()
            # Expose aggregate diagnostics only, even when a stage failed.
            with (root / "app.log").open("rb") as stream:
                timeouts = sum(b"Connection is not available, request timed out" in line for line in stream)
            if timeouts:
                emit(stage="pool_timeout_log", occurrences=timeouts)


def sql(cluster, statement, database="postgres"):
    # Local, generated maintenance credentials, never an inherited connection string.
    command = ["psql", "-X", "-A", "-t", "-q", "-w", "-v", "ON_ERROR_STOP=1", "-h", "127.0.0.1",
               "-p", cluster.port, "-U", "capacity_test", "-d", database, "-c", statement]
    result = subprocess.run(command, check=True, cwd=cluster.root, text=True, capture_output=True,
                            env=dict(cluster.env, PGPASSWORD=cluster.db_password))
    return result.stdout.strip()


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


@asynccontextmanager
async def actors(origin, users, tokens=()):
    context = ssl.create_default_context()
    limits = httpx.Limits(max_connections=4, max_keepalive_connections=2, keepalive_expiry=10)
    clients = [httpx.AsyncClient(base_url=origin + "/api/", trust_env=False, verify=context,
                                 limits=limits, timeout=60) for _ in range(users)]
    try:
        for client, token in zip(clients, tokens):
            client.cookies.set("FINFLOW_SESSION", token)
        yield clients
    finally:
        await asyncio.gather(*(client.aclose() for client in clients))


async def seed(origin, password, options):
    async with actors(origin, options.users) as clients:
        start = perf_counter()
        await provision(clients, password)
        emit(stage="accounts", users=options.users, seconds=round(perf_counter() - start, 2))
        org = await organize(clients, options)
        tokens = tuple(c.cookies["FINFLOW_SESSION"] for c in clients)
        require(len(set(tokens)) == options.users, "session reuse detected")
        return org, tokens


def percentiles(elapsed):
    elapsed.sort()
    return {f"p{p}_ms": round(elapsed[math.ceil(len(elapsed)*p/100)-1], 1) for p in (50, 95, 99)}


async def measure(label, indices, limit, operation, probe=None, batched=False):
    """Each scheduled item performs exactly one request and validates its response."""
    errors = Counter()
    elapsed = []
    roles = {}
    active = peak = 0
    if probe:
        probe.before()
    cpu = process_time()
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
            if batched:
                roles.setdefault(i[0], []).append(elapsed[-1])
            active -= 1

    for batch in indices if batched else [indices]:
        await limited(batch, limit, timed)
        if errors:
            break
    wall = perf_counter() - start
    client_cpu = process_time() - cpu
    extra = probe.after() if probe else {}
    if roles:
        extra["roles"] = {k: dict(requests=len(v), **percentiles(v)) for k, v in roles.items()}
    n = len(elapsed)
    failures = sum(errors.values())
    latency = percentiles(elapsed)
    emit(stage=label, requests=n, peak_inflight=peak, launch_window_ms=round((last_start-start)*1000, 1),
         **latency, max_ms=round(elapsed[-1], 1), seconds=round(wall, 3), rps=round(n/wall, 1),
         client_cpu_ms=round(client_cpu*1000, 1), failures=failures, error_pct=round(100*failures/n, 3),
         errors=errors, **extra)
    require(failures == 0, "Failed stage " + label)
    require(not probe or extra["http_sends"] == n, "Unexpected HTTP send count in " + label)
    if probe and "_hot_" in label:
        key = label.split("_hot_")[0]
        probe.hot_times.setdefault(key, []).extend(elapsed)
        probe.hot_wall[key] += wall


async def organize(clients, options):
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

    return SimpleNamespace(root=root, departments=departments, teams=teams, staff=staff,
                           boss=boss, reports=reports, tasks=tasks)


async def workload(clients, options, org):
    start = perf_counter()
    users, reads, writes = len(clients), options.concurrency, options.write_concurrency
    root, departments, teams, staff = org.root, org.departments, org.teams, org.staff
    boss, reports, tasks = org.boss, org.reports, org.tasks.copy()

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


async def standard(origin, password, options):
    async with actors(origin, options.users) as clients:
        start = perf_counter()
        await provision(clients, password)
        emit(stage="accounts", users=options.users, seconds=round(perf_counter() - start, 2))
        org = await organize(clients, options)
        await workload(clients, options, org)


def regression_client():
    try:
        import aiohttp
    except ImportError:
        raise CheckFailed("Install aiohttp for regression tests") from None
    return aiohttp


class Probe:
    """Observe actual HTTP sends separately from scheduling; optional PostgreSQL query totals."""
    def __init__(self, cluster, database, profile):
        self.cluster = cluster
        self.database = database
        self.profile = profile
        self.hot_times = {}
        self.hot_wall = Counter()
        self.reset()

    def reset(self):
        self.sent = []
        self.created = 0

    async def on_send(self, *_):
        self.sent.append(perf_counter())

    async def on_create(self, *_):
        self.created += 1

    @staticmethod
    def cpu():
        try:
            lines = Path("/sys/fs/cgroup/cpu.stat").read_text().splitlines()
            return {key: int(value) for key, value in (line.split() for line in lines)}
        except (OSError, ValueError):
            return {}

    def before(self):
        self.reset()
        if self.profile:
            sql(self.cluster, "select pg_stat_statements_reset()", self.database)
        self.initial_cpu = self.cpu()

    def after(self):
        fields = dict(http_sends=len(self.sent), new_connections=self.created)
        now = self.cpu()
        periods = now.get("nr_periods", 0) - self.initial_cpu.get("nr_periods", 0)
        if periods > 0 and "nr_throttled" in self.initial_cpu and "nr_throttled" in now:
            throttles = now["nr_throttled"] - self.initial_cpu["nr_throttled"]
            fields["throttled_period_pct"] = round(100*throttles/periods, 1)
        if self.sent:
            fields["send_window_ms"] = round(1000*(self.sent[-1]-self.sent[0]), 1)
        if self.profile:
            # Report only known statement categories. Never export query text, parameters or credentials.
            result = sql(self.cluster, """
                with classified as (
                    select calls,total_exec_time,
                        jit_generation_time + jit_inlining_time + jit_optimization_time + jit_emission_time as jit,
                        shared_blks_hit + shared_blks_read as blocks,case
                      when query ilike '%team_tenant%for update%' then 'tenant_lock'
                      when query ilike '%team_task%' and query ilike '%as relation%'
                           and query ilike 'select count(%' then 'inbox_count'
                      when query ilike '%team_task%' and query ilike '%as relation%' then 'inbox'
                      when query ilike '%team_task%' and query ilike 'select count(case%' then 'task_count'
                      when query ilike '%team_task%' and query ilike '%group by t.unit_id,t.project_id%' then 'task_groups'
                      when query ilike '%team_task%' and query ilike '%as proxy_review%' then 'task_rows'
                      when query ilike '%team_task%' then 'tasks'
                      when query ilike '%team_decision%' then 'decisions'
                      when query ilike '%team_member%' then 'membership'
                      when query ilike '%user_account%' then 'identity'
                      when query ilike '%team_unit%' then 'directory'
                      when query ilike '%team_event%' then 'events'
                      else 'other' end as bucket
                    from pg_stat_statements
                    where dbid=(select oid from pg_database where datname=current_database())
                      and query not ilike '%pg_stat_statements%'
                )
                select coalesce(json_object_agg(bucket,json_build_array(n,ms,jit_ms,blocks)),'{}') from (
                  select bucket,sum(calls) n,round(sum(total_exec_time)::numeric,1) ms,
                         round(sum(jit)::numeric,1) jit_ms,sum(blocks) blocks
                  from classified group by bucket order by ms desc
                ) grouped
                """, self.database)
            fields["pg_calls_ms"] = json.loads(result)
        return fields


async def regression(origins, org, tokens, options, probe):
    """Replay the same seed against one or two JVMs without rerunning account activation."""
    aiohttp = regression_client()
    trace = aiohttp.TraceConfig()
    trace.on_request_headers_sent.append(probe.on_send)
    trace.on_connection_create_start.append(probe.on_create)
    timeout = aiohttp.ClientTimeout(total=90)
    connector = aiohttp.TCPConnector(limit=0, keepalive_timeout=15)
    # Cookie state belongs to the individual request, never the shared connection pool.
    async with aiohttp.ClientSession(connector=connector, cookie_jar=aiohttp.DummyCookieJar(),
                                     trace_configs=[trace], timeout=timeout, trust_env=False) as session:
        await replay(session, origins, org, tokens, options, probe)


async def replay(session, origins, org, tokens, options, probe):
    tasks = org.tasks.copy()
    staff = org.staff
    managers = range(staff.start)
    users = range(len(tokens))
    reads, writes = options.concurrency, options.write_concurrency
    headers = [{"Cookie": "FINFLOW_SESSION=" + token} for token in tokens]
    offset = 0

    async def request(i, path, body=None, expected=200):
        url = origins[(i + offset) % len(origins)] + "/api/" + path
        async with session.request("POST" if body else "GET", url, headers=headers[i], json=body,
                                   allow_redirects=False) as response:
            require(response.status == expected, f"HTTP {response.status} expected {expected}")
            return await response.json() if expected == 200 else await response.read()

    async def stage(label, indices, limit, operation):
        await measure(label, indices, limit, operation, probe=probe)

    async def identity(i):
        me = await request(i, "auth/me")
        require(me["username"] == username(i) and me["admin"] == (i == 0), "actor mismatch")

    async def forbid(i):
        department = i if i in org.departments else org.boss[i] if i in org.teams else org.boss[org.boss[i]]
        foreign = next(j for j in staff if org.boss[org.boss[j]] != department)
        await request(i, org.root + "tasks/" + tasks[foreign]["id"], expected=403)

    async def inbox(i):
        data = await request(i, "teamops/inbox?size=5")
        require(data["total"] == len(data["items"]) == 1, "inbox count mismatch")
        row = data["items"][0]
        task = tasks[i]
        require(row["id"] == task["id"] and row["owner"] == username(i) and row["role"] == "OWNER"
                and row["status"] == task["status"] and row["progress"] == task["progress"], "inbox scope mismatch")

    async def badges(i):
        data = await request(i, "teamops/inbox?countsOnly=true")
        counts = data["counts"]
        require(not data["items"] and data["total"] == counts["ALL"] == counts["OWNED"] == 1
                and counts["CLAIM"] == int(tasks[i]["status"] == "PENDING_CLAIM")
                and counts["IN_PROGRESS"] == int(tasks[i]["status"] == "IN_PROGRESS")
                and counts["AI_ATTENTION"] == counts["REVIEW"] == 0, "badge mismatch")

    digests = {}

    async def revision(i):
        digest = (await request(i, "teamops/inbox/revision"))["revision"]
        require(len(digest) == 64, "invalid revision")
        digests[i] = digest

    async def leader(i, pending=(), target=None):
        data = await request(i, org.root + "tasks?filter=OPEN&size=5")
        expected = org.reports[i]
        rows = {item["id"] for item in data["items"]}
        require(data["total"] == data["counts"]["OPEN"] == len(expected)
                and rows <= {tasks[j]["id"] for j in expected} and len(rows) == min(5, len(expected)),
                "leader scope mismatch")
        groups = [g for g in data["groups"] if g["dimension"] == "project"]
        # Only requests in this batch can be in flight. Each increments progress by one point.
        # Stationary projects and the end-of-round read must agree exactly.
        bounds = {}
        for j in expected:
            item = tasks[j]
            count, low, high = bounds.get(item["projectId"], (0, 0, 0))
            before, after = (target - 1, target) if j in pending else (item["progress"], item["progress"])
            bounds[item["projectId"]] = count + 1, low + before, high + after
        require(len(groups) == len(bounds) and {g["projectId"] for g in groups} == set(bounds),
                "project scope mismatch")
        for group in groups:
            count, low, high = bounds[group["projectId"]]
            require(group["formal"] == count and low <= group["progressSum"] <= high
                    and group["accepted"] == 0, "leader progress mismatch")

    async def read(label, updated=False):
        before = digests.copy()
        await stage("revision_" + label, staff, reads, revision)
        require(len(set(digests.values())) == len(staff), "duplicate revision")
        if updated:
            require(all(digests[i] != before[i] for i in staff), "stale revision")
        await stage("inbox_" + label, staff, reads, inbox)
        if options.counts_only:
            await stage("badges_" + label, staff, reads, badges)
        await stage("managers_" + label, managers, reads, leader)

    async def change(label, limit, action, progress, mixed=False):
        prior_tasks = tasks.copy()

        async def one(i):
            prior = prior_tasks[i]
            body = dict(confirmed=True, requestId=str(uuid4()), action=action, version=prior["version"])
            if action == "PROGRESS":
                body.update(progress=progress, note=f"已核对 {progress}%")
            data = await request(i, org.root + "tasks/" + prior["id"] + "/actions", body)
            task = data["task"]
            require(task["id"] == prior["id"] and task["version"] == prior["version"] + 1
                    and task["owner"] == username(i) and task["status"] == "IN_PROGRESS"
                    and task["progress"] == progress, "write mismatch")
            tasks[i] = task

        try:
            if mixed:
                await mixed_batches(label, progress, staff, managers, writes, reads, one, inbox, leader, probe)
            else:
                await stage(label, staff, limit, one)
        except CheckFailed:
            # A timed-out POST may have committed. Reconcile without retrying any write.
            outcomes = Counter()

            async def reconcile(i):
                prior = prior_tasks[i]
                task = (await request(i, org.root + "tasks/" + prior["id"]))["task"]
                committed = task["version"] == prior["version"] + 1 and task["progress"] == progress
                unchanged = task["version"] == prior["version"] and task["progress"] == prior["progress"]
                require(task["id"] == prior["id"] and task["owner"] == username(i)
                        and (unchanged or committed), "unexpected persisted write")
                acknowledged = tasks[i]["version"] > prior["version"]
                require(not acknowledged or committed, "acknowledged update missing")
                outcomes["acknowledged" if acknowledged else "committed_without_ack" if committed else "unchanged"] += 1

            await stage("reconcile_" + label, staff, min(reads, 32), reconcile)
            emit(stage=label + "_outcomes", **outcomes)
            raise

    # Warm authentication and open sockets. No task or inbox requests have run on this JVM.
    await stage("identity", users, min(reads, 64), identity)
    await read("first")
    for index in range(options.rounds):
        await read("hot_" + str(index + 1))
    # Aggregate original latencies, not a mean of percentiles.
    for endpoint, samples in probe.hot_times.items():
        wall = probe.hot_wall[endpoint]
        emit(stage="hot_summary", endpoint=endpoint, samples=len(samples),
             rps=round(len(samples)/wall, 1), **percentiles(samples))
    await stage("denied", range(2, len(tokens)), min(32, reads), forbid)
    await change("claim", writes, "CLAIM", 0)
    for label, limit, value in (("paced", writes, 35), ("burst", reads, 70)):
        # Reopen sockets outside the timed write. Each writer owns a different task.
        await stage("prewarm_" + label, staff, reads, identity)
        await change("write_" + label, limit, "PROGRESS", value)
        offset ^= 1
        await read(label, updated=True)
    for index in range(1, options.mixed_rounds + 1):
        await change(f"mixed_{index}", writes, "PROGRESS", 70 + index, mixed=True)
        offset ^= 1
        await read(f"mixed_{index}", updated=True)
    if options.watch:
        # The UI's badge-only watch uses its own actor-scoped revision. A plain /revision
        # token would invalidate unrelated members on every tenant write.
        await watch_badges(request, stage, staff, reads, tasks, org.root)
    emit(stage="regression_pass", accounts=len(tokens), writers=len(staff), nodes=len(origins))


async def mixed_batches(label, target, staff, managers, writes, reads, update, inbox, leader, probe):
    size = min(writes, len(staff) // 2, (reads - 1) // 2)
    shift = (target - 71) % len(staff)
    order = list(staff[shift:]) + list(staff[:shift])
    pending = set()

    def batches():
        for index, start in enumerate(range(0, len(order), size)):
            pending.clear()
            pending.update(order[start:start+size])
            jobs = []
            for pos in range(start, start + len(pending)):
                jobs.append(("write", order[pos]))
                jobs.append(("inbox", order[(pos + size) % len(order)]))
            jobs.insert(len(pending), ("manager", managers[(index + shift) % len(managers)]))
            yield jobs

    async def dispatch(job):
        role, i = job
        if role == "manager":
            return await leader(i, pending, target)
        return await (update(i) if role == "write" else inbox(i))

    # A barrier between batches makes the permissible project totals knowable without SQL fixtures.
    await measure(label, batches(), reads, dispatch, probe=probe, batched=True)


async def watch_badges(request, stage, staff, limit, tasks, root):
    path = "teamops/inbox?watch=true&countsOnly=true&since="
    revisions = {}
    actor = staff.start

    async def poll(i, changed=False):
        prior = revisions.get(i, "")
        expected = 200 if not prior or changed and i == actor else 204
        data = await request(i, path + quote(prior, safe=""), expected=expected)
        if expected == 204:
            require(data == b"", "unchanged watch returned a body")
            return
        counts = data["counts"]
        require(not data["items"] and counts["OWNED"] == data["total"] == 1
                and counts["IN_PROGRESS"] == int(not changed) and counts["BLOCKED"] == int(changed),
                "watch returned incorrect badge state")
        require(len(data["revision"]) == 64 and data["revision"] != prior, "unchanged watch token")
        revisions[i] = data["revision"]

    async def block(i):
        task = tasks[i]
        body = dict(confirmed=True, requestId=str(uuid4()), action="BLOCK", version=task["version"],
                    reason="容量验收，等待协调")
        updated = (await request(i, root + "tasks/" + task["id"] + "/actions", body))["task"]
        require(updated["id"] == task["id"] and updated["version"] == task["version"] + 1
                and updated["status"] == "BLOCKED", "watch task not blocked")

    async def open_inbox(i):
        data = await request(i, "teamops/inbox?watch=true&size=5&filter=ALL&since=")
        require(data["revision"] == revisions[i] and data["total"] == len(data["items"]) == 1,
                "watch and full page disagree")
        row = data["items"][0]
        require(row["id"] == tasks[i]["id"] and row["status"] == "BLOCKED"
                and row["owner"] == username(i), "wrong task after watch update")

    await stage("watch_initial", staff, limit, poll)
    require(len(set(revisions.values())) == len(staff), "duplicate watch tokens")
    await stage("watch_idle", staff, limit, poll)
    await stage("watch_write", [actor], 1, block)
    await stage("watch_delta", staff, limit, lambda i: poll(i, changed=True))
    await stage("watch_open", [actor], 1, open_inbox)
    await stage("watch_settled", staff, limit, poll)
    emit(stage="watch_pass", initial_204=len(staff), changed_200=1, unchanged_204=len(staff)-1,
         settled_204=len(staff))


def run_candidate(cluster, jar, nodes, org, tokens, options):
    with jar.open("rb") as source:
        digest = hashlib.file_digest(source, "sha256").hexdigest()
    emit(stage="candidate", jar_sha256=digest, nodes=nodes, readers=options.concurrency,
         writers=options.write_concurrency, rounds=options.rounds, counts_only=options.counts_only,
         pg_jit=sql(cluster, "select pg_jit_available()") == "t",
         profile_sql=options.profile_sql, watch=options.watch, mixed_rounds=options.mixed_rounds,
         aiohttp=regression_client().__version__)
    database = "capacity_run"
    sql(cluster, "create database capacity_run template capacity_seed")
    try:
        if options.profile_sql:
            sql(cluster, "create extension pg_stat_statements", database)
        with ExitStack() as stack:
            origins = [stack.enter_context(server(cluster, jar, database)) for _ in range(nodes)]
            probe = Probe(cluster, database, options.profile_sql)
            with asyncio.Runner(loop_factory=fast_loop) as runner:
                runner.run(regression(origins, org, tokens, options, probe))
    finally:
        sql(cluster, "drop database capacity_run with (force)")


def fast_loop():
    try:
        import uvloop
    except ImportError:
        return asyncio.new_event_loop()
    return uvloop.new_event_loop()



def main():
    parser = argparse.ArgumentParser(description=__doc__)
    default = Path(__file__).resolve().parents[1] / "backend-java/target/finbtp-backend-0.1.0-SNAPSHOT.jar"
    parser.add_argument("--jar", type=Path, default=default)
    parser.add_argument("--users", type=int, help="Total accounts, default 1000 or 1027 in regression mode")
    parser.add_argument("--concurrency", type=int, help="Readers and regression burst writers, max 1000")
    parser.add_argument("--write-concurrency", type=int, default=20, help="Concurrent writers, 1..80")
    parser.add_argument("--rounds", type=int, help="Repeated reads, default 1 or 3 warm rounds in regression mode")
    parser.add_argument("--counts-only", action="store_true", help="Also test the lightweight inbox badge endpoint")
    parser.add_argument("--regression", action="store_true", help="Replay first, warm and post-write reads using database clones")
    parser.add_argument("--compare-jar", type=Path, help="Replay a second build on the same seeded snapshot")
    parser.add_argument("--nodes", type=int, nargs="+", choices=(1, 2), help="Test one or two JVMs, e.g. --nodes 1 2")
    parser.add_argument("--profile-sql", action="store_true", help="Collect pg_stat_statements totals for each measured stage")
    parser.add_argument("--watch", action="store_true", help="Test actor-scoped badge polling on the last build")
    parser.add_argument("--mixed-rounds", type=int, default=0, help="Interleave updates and scoped reads for 1..20 rounds")
    args = parser.parse_args()
    if not args.regression and (args.compare_jar or args.nodes or args.profile_sql or args.watch or args.mixed_rounds):
        parser.error("--compare-jar, --nodes, --profile-sql, --watch and --mixed-rounds require --regression")
    if args.users is None:
        args.users = 1027 if args.regression else 1000
    if args.rounds is None:
        args.rounds = 3 if args.regression else 1
    if args.concurrency is None:
        args.concurrency = min(args.users, 1000)
    if not 10 <= args.users <= 1027 or not 1 <= args.concurrency <= min(args.users, 1000):
        parser.error("Choose 10..1027 users and 1..min(users, 1000) concurrent readers")
    if not 1 <= args.write_concurrency <= 80 or not 1 <= args.rounds <= 10:
        parser.error("Choose 1..80 concurrent writers and 1..10 rounds")
    if not 0 <= args.mixed_rounds <= 20 or (args.mixed_rounds and args.concurrency < 3):
        parser.error("Mixed mode needs 1..20 rounds and concurrency of at least 3")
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
        if args.regression:
            require(shutil.which("psql"), "Install psql for regression tests")
            regression_client()
            builds = [jar] + ([args.compare_jar.resolve()] if args.compare_jar else [])
            require(all(item.is_file() for item in builds), "Missing comparison build")
            with isolated_cluster(args.profile_sql) as cluster:
                sql(cluster, "create database capacity_seed")
                with server(cluster, jar, "capacity_seed") as origin:
                    org, tokens = asyncio.run(seed(origin, cluster.password, args))
                sql(cluster, "analyze", "capacity_seed")
                failed = 0
                for index, build in enumerate(builds):
                    options = argparse.Namespace(**vars(args))
                    options.watch = args.watch and index == len(builds) - 1
                    for nodes in args.nodes or [1]:
                        try:
                            run_candidate(cluster, build, nodes, org, tokens, options)
                        except CheckFailed as error:
                            emit(stage="candidate_failed", error=str(error), nodes=nodes)
                            failed += 1
                require(failed == 0, f"{failed} failed regression runs")
        else:
            with isolated_cluster() as cluster, server(cluster, jar, "postgres") as origin:
                asyncio.run(standard(origin, cluster.password, args))
    except Exception as error:
        emit(stage="FAIL", error=str(error) if isinstance(error, CheckFailed) else type(error).__name__)
        raise SystemExit(1) from None


if __name__ == "__main__":
    main()
