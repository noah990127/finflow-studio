"""Exercise TeamOps over loopback HTTP, with a real Spring Boot JAR and a disposable H2 database.

Build with 'mvn -DskipTests package' in backend-java. Then run this script with Python 3.11+
and Java 21 on PATH. The script acts as the trusted intranet adapters, using synthetic events
and receipts. It cannot connect to a vendor, deliver mail or create an external task.
"""
import argparse
from contextlib import contextmanager
from datetime import UTC, datetime, timedelta
from http.client import HTTPConnection
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import tempfile
import time
from uuid import uuid4

PROVIDERS = ("welink", "outlook", "wetask")
DEFAULT_JAR = Path(__file__).resolve().parents[1] / "backend-java/target/finbtp-backend-0.1.0-SNAPSHOT.jar"


class Client:
    def __init__(self, port, prefix="", token=None, *, auth_timeout=15):
        self.port = port
        self.auth_timeout = auth_timeout
        self.prefix = prefix
        self.headers = {"Content-Type": "application/json"}
        if token:
            self.headers["Authorization"] = "Bearer " + token

    def call(self, path, data=None, expect=200):
        method = "GET" if data is None else "POST"
        # Keep connector and business timeouts fixed. A CPU-constrained, cold JVM can
        # spend longer validating the disposable account's password hash.
        auth = not self.prefix and path in ("/api/auth/login", "/api/auth/accept-invite")
        conn = HTTPConnection("127.0.0.1", self.port, timeout=self.auth_timeout if auth else 15)
        try:
            conn.request(method, self.prefix + path, None if data is None else json.dumps(data), self.headers)
            response = conn.getresponse()
            body = response.read()
            assert response.status == expect, (method, path, response.status, "expected", expect)
            if cookie := response.getheader("Set-Cookie"):
                self.headers["Cookie"] = cookie.split(";", 1)[0]
            return json.loads(body) if body else None
        finally:
            conn.close()

    def login(self, username, password):
        assert self.call("/api/auth/login", dict(username=username, password=password))["username"] == username
        return self


@contextmanager
def backend(java, jar, work, password, policy=None, *, worker_port=1, execution_endpoint=None, agent_gateway=False):
    # Deliberately exclude inherited database, auth, mail and Spring configuration.
    env = {k: os.environ[k] for k in ("PATH", "LANG", "SYSTEMROOT") if k in os.environ}
    env.update(FINFLOW_AUTH_DEFAULT_USERNAME="organizer", FINFLOW_AUTH_DEFAULT_PASSWORD=password,
               FINFLOW_AUTH_JWT_SECRET=secrets.token_hex(32), WORKER_BASE_URL=f"http://127.0.0.1:{int(worker_port)}",
               DATABASE_URL="jdbc:h2:file:./data/acceptance;MODE=PostgreSQL")
    bind_port = 0
    if agent_gateway:
        import socket
        with socket.socket() as probe:
            probe.bind(("127.0.0.1", 0))
            bind_port = probe.getsockname()[1]
        env["FINFLOW_AGENT_GATEWAY_BASE_URL"] = f"http://127.0.0.1:{bind_port}"
    if execution_endpoint:
        env["FINFLOW_TEAMOPS_EXECUTION_MODEL_BASE_URL"] = execution_endpoint
    if policy:
        env["FINFLOW_TEAMOPS_CONNECTORS"] = str(policy)
    command = [java, "-Djava.io.tmpdir=" + str(work), "-jar", str(jar),
               "--server.address=127.0.0.1", f"--server.port={bind_port}", "--spring.output.ansi.enabled=never"]
    log = work / "spring.log"
    with log.open("wb") as stream:
        process = subprocess.Popen(command, cwd=work, env=env, stdout=stream, stderr=subprocess.STDOUT)
        try:
            # Allow slower disposable CI machines to start Java. Product and request timeouts are unchanged.
            deadline = time.monotonic() + max(1, min(600, int(os.environ.get("STUDIO_TEST_JAVA_START_SECONDS", "90"))))
            while process.poll() is None and time.monotonic() < deadline:
                text = log.read_text(encoding="utf-8", errors="replace")
                match = re.search(r"Tomcat started on port (\d+)", text)
                if match and "Started FinBtpStudioApplication" in text:
                    yield int(match.group(1))
                    return
                time.sleep(0.2)
            raise RuntimeError("Local Java service did not start. Check the JAR and Java version.")
        finally:
            if process.poll() is None:
                process.terminate()
                try:
                    process.wait(timeout=15)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait()


def approved(**fields):
    return dict(requestId=str(uuid4()), confirmed=True, **fields)


def bootstrap(port, password, member_password, *, auth_timeout=15):
    admin = Client(port, auth_timeout=auth_timeout).login("organizer", password)
    tenant = admin.call("/api/teamops/tenants", approved(name="企业接入验收"))["id"]
    base = "/api/teamops/" + tenant
    assert admin.call(base + "/connectors") == dict.fromkeys(PROVIDERS, False)
    invitation = admin.call("/api/auth/invitations", dict(username="alice", reset=False))
    Client(port, auth_timeout=auth_timeout).call("/api/auth/accept-invite", dict(token=invitation["token"], password=member_password))
    admin.call(base + "/members", approved(username="alice", displayName="陈静", role="MEMBER",
                                          unitId="", enabled=True, version=0))
    project = admin.call(base + "/projects", approved(name="验收项目", owner="organizer", memberIds=["alice"]))
    return tenant, project["id"]


def write_policy(work, tenant, project, tokens):
    policy = {p + "Token": tokens[p] for p in PROVIDERS}
    policy["people"] = {
        "organizer": {"employeeId": "E1", "email": "organizer@corp.example"},
        "alice": {"employeeId": "E2", "email": "alice@corp.example"},
    }
    policy["projects"] = {project: "OPS-1"}
    path = work / "connectors.json"
    path.write_text(json.dumps({"tenants": {tenant: policy}}), encoding="utf-8")
    path.chmod(0o600)
    return path


def meeting(admin, member, base, project, outlook, welink):
    now = datetime.now(UTC).replace(microsecond=0)
    event = dict(externalId="calendar-1", organizerEmployeeId="E1", version=1, cancelled=False,
                 title="项目例会", startsAt=(now - timedelta(minutes=20)).isoformat(),
                 endsAt=(now + timedelta(minutes=10)).isoformat(), timeZone="Asia/Shanghai")
    assert not outlook.call("/calendar", event)["replayed"]
    assert outlook.call("/calendar", event)["replayed"]
    upcoming, = admin.call(base + "/agenda")["upcoming"]
    assert upcoming["externalId"] == event["externalId"]
    assert not member.call(base + "/agenda")["upcoming"]

    source = dict(externalId="meeting-1", hostEmployeeId="E1", participantEmployeeIds=["E2"], unitId="",
                  projectId=project, title=event["title"], agenda="项目进度", heldAt=event["startsAt"],
                  timeZone=event["timeZone"], calendarId=event["externalId"], consent=True,
                  transcript="林总：决策：按周复盘\n林总：行动项：陈静明天提交周报，验收标准：列出三项风险")
    welink.call("/meetings", dict(source, consent=False), expect=400)
    welink.call("/meetings", dict(source, participantEmployeeIds=["unknown"]), expect=403)
    result = welink.call("/meetings", source)
    assert not result["replayed"] and result["status"] == "DRAFT"
    replay = welink.call("/meetings", source)
    assert replay["replayed"] and replay["meetingId"] == result["meetingId"]
    imported, = admin.call(base + "/agenda")["imports"]
    assert imported["meetingId"] == result["meetingId"] and imported["calendarId"] == event["externalId"]
    assert member.call(base + "/agenda")["imports"] == []
    assert member.call(base + "/meetings")["total"] == 0
    path = base + "/meetings/" + result["meetingId"]
    draft = admin.call(path)
    assert not admin.call(base + "/connectors/outlook/" + draft["id"])["canSend"]
    minutes = dict(topics=["项目进度"], facts=[], opinions=[], decisions=["按周复盘"], risks=[], questions=[])
    published = admin.call(path + "/confirm", approved(version=draft["version"], minutes=minutes))
    assert published["status"] == "CONFIRMED" and member.call(path)["minutes"] == minutes
    assert admin.call(base + "/tasks")["total"] == 0
    return published


def assign(admin, base, project, published):
    segment = next(s for s in published["segments"] if "行动项" in s["text"])
    request = approved(title="提交周报", description="汇总本周风险", criteria="列出三项风险", priority="P2",
                       projectId=project, owner="alice", reviewer="organizer", meetingId=published["id"],
                       segmentId=segment["id"], dueAt=(datetime.now(UTC) + timedelta(days=2)).isoformat())
    task = admin.call(base + "/tasks", request)["task"]
    assert task["status"] == "PENDING_CLAIM" and task["meetingId"] == published["id"]
    assert admin.call(base + "/tasks", request)["task"]["id"] == task["id"]
    return task


def dispatch(admin, member, base, provider, adapter, item, external_id):
    path = f"{base}/connectors/{provider}/{item['id']}"
    assert adapter.call("/claim", {})["job"] is None
    plan = admin.call(path)
    assert plan["canSend"] and plan["version"] == item["version"]
    assert not member.call(path)["canSend"]
    approval = approved(version=plan["version"], fingerprint=plan["fingerprint"])
    admin.call(path, dict(approval, confirmed=False), expect=400)
    admin.call(path, dict(approval, fingerprint="stale"), expect=409)
    member.call(path, approval, expect=403)
    assert adapter.call("/claim", {})["job"] is None
    assert admin.call(path, approval)["state"] == "QUEUED"
    assert admin.call(path, approval)["state"] == "QUEUED"
    job = adapter.call("/claim", {})["job"]
    assert job["objectId"] == item["id"] and job["idempotencyKey"] == plan["fingerprint"]
    assert adapter.call("/claim", {})["job"] is None
    payload = job["payload"]
    if provider == "outlook":
        assert payload["sender"] == "organizer@corp.example"
        assert payload["recipients"] == plan["recipients"] == ["alice@corp.example"]
        assert payload["body"] == plan["body"] and "按周复盘" in payload["body"]
        assert "陈静" not in payload["body"] and payload["subject"] == plan["subject"]
    else:
        assert payload["projectKey"] == plan["projectKey"] == "OPS-1"
        assert payload["ownerEmployeeId"] == "E2" and payload["title"] == item["title"]
    receipt = dict(id=job["id"], lease=job["lease"], outcome="SENT", externalId=external_id)
    adapter.call("/receipt", dict(receipt, lease="invalid"), expect=403)
    assert adapter.call("/receipt", receipt)["state"] == "SENT"
    assert adapter.call("/receipt", receipt)["state"] == "SENT"
    assert not admin.call(path, approval)["canSend"]
    assert adapter.call("/claim", {})["job"] is None


def progress(admin, member, base, task, wetask):
    link, = wetask.call("/links")["items"]
    assert link["taskId"] == task["id"] and link["externalId"] == "WT-1" and not link["needsReconciliation"]
    claim = dict(eventId="claim-1", externalId="WT-1", employeeId="E2", projectKey="OPS-1",
                 sourceVersion=1, version=link["version"], action="CLAIM")
    wetask.call("/progress", dict(claim, employeeId="E1"), expect=403)
    started = wetask.call("/progress", claim)
    assert started["outcome"] == "APPLIED" and started["status"] == "IN_PROGRESS"
    change = dict(claim, eventId="progress-2", sourceVersion=2, version=started["version"],
                  action="PROGRESS", progress=65, note="风险清单已汇总")
    result = wetask.call("/progress", change)
    assert result["outcome"] == "APPLIED"
    assert wetask.call("/progress", change)["outcome"] == "DUPLICATE"
    assert wetask.call("/progress", dict(claim, eventId="older"))["outcome"] == "STALE"
    wetask.call("/progress", dict(change, progress=99), expect=409)
    personal, = member.call("/api/teamops/inbox?filter=OWNED")["items"]
    team, = admin.call(base + "/tasks?projectId=" + task["projectId"])["items"]
    assert personal["id"] == team["id"] == task["id"] and personal["progress"] == team["progress"] == 65
    assert team["version"] == result["version"] and team["lastNote"] == change["note"]
    path = base + "/tasks/" + task["id"]
    state = member.call(path + "/external-progress")
    assert state["linked"] and state["sourceVersion"] == 2 and state["lastAction"] == "PROGRESS"
    submit = dict(claim, eventId="submit-3", action="SUBMIT", sourceVersion=3, version=result["version"],
                  note="例会已报告风险", noEvidenceReason="口头汇报")
    submitted = wetask.call("/progress", submit)
    assert submitted["status"] == "SUBMITTED"
    wetask.call("/progress", dict(claim, eventId="accept-4", action="ACCEPT", sourceVersion=4,
                                  version=submitted["version"]), expect=400)
    accepted = admin.call(path + "/actions", approved(action="ACCEPT", version=submitted["version"]))
    assert accepted["task"]["status"] == "ACCEPTED"


def host_directives(admin, member, base, project, welink):
    rule_path = base + "/meeting-rule"
    team_path = base + "/tasks?projectId=" + project
    inbox = "/api/teamops/inbox"
    before = admin.call(team_path)
    assert not admin.call(rule_path + "?projectId=" + project)["enabled"]
    settings = approved(unitId="", projectId=project, enabled=True, days=3, criteria="请提交跟进结果", version=0)
    member.call(rule_path, settings, expect=403)
    rule = admin.call(rule_path, settings)
    assert rule["enabled"] and rule["version"] == 1

    source = dict(externalId="meeting-2", hostEmployeeId="E1", participantEmployeeIds=["E2"], unitId="",
                  projectId=project, title="项目例会", heldAt=datetime.now(UTC).isoformat(), timeZone="Asia/Shanghai",
                  consent=True, verifiedHostLines=[1], transcript="请陈静跟进这个事\n请陈静负责其他工作")
    result = welink.call("/meetings", source)
    replay = welink.call("/meetings", source)
    assert result["status"] == "DRAFT" and not result["replayed"] and result["assignedCount"] == 1
    assert replay == dict(result, replayed=True)
    path = base + "/meetings/" + result["meetingId"]
    member.call(path, expect=403)
    draft = admin.call(path)
    assert list(draft["linkedTasks"]) == [draft["segments"][0]["id"]]
    task_id = draft["linkedTasks"][draft["segments"][0]["id"]]
    assert admin.call(team_path)["total"] == before["total"] + 1
    owned, = member.call(inbox + "?filter=CLAIM")["items"]
    assert owned["id"] == task_id and owned["owner"] == "alice"
    task_path = base + "/tasks/" + task_id
    detail = member.call(task_path)
    task = detail["task"]
    assert task["criteria"] == rule["criteria"] and task["sourceType"] == "welink_auto"
    assert detail["source"]["text"] == "请陈静跟进这个事" and "其他工作" not in json.dumps(detail, ensure_ascii=False)

    actions = task_path + "/actions"
    claimed = member.call(actions, approved(action="CLAIM", version=task["version"]))["task"]
    update = approved(action="PROGRESS", version=claimed["version"], note="已跟进", progress=80)
    updated = member.call(actions, update)["task"]
    personal, = member.call(inbox + "?filter=IN_PROGRESS")["items"]
    team = admin.call(team_path)
    managed = next(item for item in team["items"] if item["id"] == task_id)
    assert managed["progress"] == personal["progress"] == 80 and team["counts"]["IN_PROGRESS"] == 1
    submit = approved(action="SUBMIT", version=updated["version"], note="已同步结果", noEvidenceReason="口头汇报")
    submitted = member.call(actions, submit)["task"]
    review, = admin.call(inbox + "?filter=REVIEW")["items"]
    assert review["id"] == task_id and submitted["status"] == "SUBMITTED"
    accept = approved(action="ACCEPT", version=submitted["version"])
    member.call(actions, accept, expect=403)
    assert admin.call(actions, accept)["task"]["status"] == "ACCEPTED"
    assert member.call(inbox)["total"] == 0 and admin.call(inbox + "?filter=REVIEW")["total"] == 0
    assert admin.call(team_path)["counts"]["ACCEPTED"] == before["counts"]["ACCEPTED"] + 1


def verify(port, tenant, project, tokens, password, member_password):
    admin = Client(port).login("organizer", password)
    member = Client(port).login("alice", member_password)
    base = "/api/teamops/" + tenant
    internal = "/internal/teamops/" + tenant
    Client(port).call(base + "/connectors", expect=401)
    assert admin.call(base + "/connectors") == dict.fromkeys(PROVIDERS, True)
    adapters = {p: Client(port, internal + "/" + p, tokens[p]) for p in PROVIDERS}
    for provider, adapter in adapters.items():
        path = internal + "/" + provider + "/ready"
        Client(port).call(path, expect=403)
        admin.call(path, expect=403)
        assert adapter.call("/ready") == dict(ready=True, provider=provider)
    Client(port, token=tokens["welink"]).call(internal + "/outlook/claim", {}, expect=403)
    outlook, wetask = adapters["outlook"], adapters["wetask"]
    published = meeting(admin, member, base, project, outlook, adapters["welink"])
    dispatch(admin, member, base, "outlook", outlook, published, "mail-1")
    task = assign(admin, base, project, published)
    dispatch(admin, member, base, "wetask", wetask, task, "WT-1")
    progress(admin, member, base, task, wetask)
    host_directives(admin, member, base, project, adapters["welink"])
    assert outlook.call("/claim", {})["job"] is None and wetask.call("/claim", {})["job"] is None


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", default="java")
    parser.add_argument("--jar", type=Path, default=DEFAULT_JAR)
    args = parser.parse_args()
    if not __debug__ or not args.jar.is_file():
        parser.error("Run without -O and provide the packaged backend JAR")
    password, member_password = secrets.token_urlsafe(32), secrets.token_urlsafe(32)
    tokens = {p: secrets.token_hex(32) for p in PROVIDERS}
    with tempfile.TemporaryDirectory(prefix="teamops-enterprise-") as tmp:
        work = Path(tmp).resolve()
        with backend(args.java, args.jar.resolve(), work, password) as port:
            tenant, project = bootstrap(port, password, member_password)
        policy = write_policy(work, tenant, project, tokens)
        with backend(args.java, args.jar.resolve(), work, password, policy) as port:
            verify(port, tenant, project, tokens, password, member_password)
    print("PASS isolated H2 restart, connector authorization, calendar, private draft, approved delivery, "
          "idempotent receipts, verified host assignment, personal/manager progress and independent acceptance. "
          "Local HTTP only.")


if __name__ == "__main__":
    main()
