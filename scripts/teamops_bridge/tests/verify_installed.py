"""Run with a clean Python -I and an installed wheel against disposable Spring Boot + H2 over TLS.

All requests go to loopback. Synthetic provider events exercise real TeamOps approvals,
uncertain delivery, reconciliation, and user-visible progress. No vendor services are used.
"""
import argparse
from datetime import UTC, datetime, timedelta
from hashlib import sha256
import http.client
from importlib.metadata import version
import json
import os
from pathlib import Path
import runpy
import secrets
import ssl
import subprocess
import tempfile

from teamops_bridge.v1 import Adapter, Receipt, Reconciliation, contract, accept_minutes_attachment

support = runpy.run_path(str(Path(__file__).resolve().parents[2] / "verify-teamops-enterprise.py"))


class User:
    def __init__(self, port, cert, username, password):
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        context.load_verify_locations(cafile=cert)
        self.connection = http.client.HTTPSConnection("127.0.0.1", port, context=context, timeout=15)
        self.headers = {"Content-Type": "application/json"}
        info = self.call("/api/auth/login", dict(username=username, password=password))
        assert info["username"] == username and self.headers.get("Cookie")

    def call(self, path, data=None):
        self.connection.request("GET" if data is None else "POST", path,
                                None if data is None else json.dumps(data), self.headers)
        result = self.connection.getresponse()
        if cookie := result.getheader("Set-Cookie"):
            self.headers["Cookie"] = cookie.split(";", 1)[0]
        assert result.status == 200, result.status
        return json.loads(result.read())


def bound_adapter(work, port, cert, tenant, tokens, provider, **handlers):
    token_file = work / (provider + ".key")
    token_file.write_text(tokens[provider], encoding="ascii")
    os.environ.pop("TEAMOPS_BRIDGE_TOKEN", None)
    os.environ.update(TEAMOPS_BRIDGE_URL=f"https://127.0.0.1:{port}", TEAMOPS_BRIDGE_TENANT=tenant,
                      TEAMOPS_BRIDGE_PROVIDER=provider, TEAMOPS_BRIDGE_CA_FILE=str(cert),
                      TEAMOPS_BRIDGE_TOKEN_FILE=str(token_file))
    client = Adapter(tenant=tenant, provider=provider, **handlers)
    assert client.ready() == {"provider": provider, "ready": True}
    return client

def verify(work, port, cert, tenant, project, tokens, password, member_password):
    approved = support["approved"]
    admin = User(port, cert, "organizer", password)
    member = User(port, cert, "alice", member_password)
    base = "/api/teamops/" + tenant

    def bind(provider, **handlers):
        return bound_adapter(work, port, cert, tenant, tokens, provider, **handlers)

    outlook, welink = bind("outlook"), bind("welink")
    now = datetime.now(UTC).replace(microsecond=0)
    calendar = dict(externalId="calendar-1", organizerEmployeeId="E1", version=1, cancelled=False, title="例会",
                    startsAt=now.isoformat(), endsAt=(now+timedelta(hours=1)).isoformat(), timeZone="Asia/Shanghai")
    assert not outlook.ingest(calendar)["replayed"] and outlook.ingest(calendar)["replayed"]
    meeting = dict(externalId="meeting-1", hostEmployeeId="E1", participantEmployeeIds=["E2"], title="例会",
                   projectId=project, heldAt=calendar["startsAt"], timeZone="Asia/Shanghai", consent=True,
                   calendarId=calendar["externalId"], transcript="行动项：陈静明天提交周报，验收标准：列出三项风险")
    result = welink.ingest(meeting)
    assert not result["replayed"] and welink.ingest(meeting)["replayed"]
    path = base + "/meetings/" + result["meetingId"]
    draft = admin.call(path)
    minutes = dict(topics=["周报"], facts=[], opinions=[], decisions=[], risks=[], questions=[])
    published = admin.call(path+"/confirm", approved(version=draft["version"], minutes=minutes))
    task = support["assign"](admin, base, project, published)

    jobs, checks = [], []

    def deliver(job):
        jobs.append(job)
        raise TimeoutError("lost downstream acknowledgment")

    def lookup(key):
        checks.append(key)
        return Receipt.sent("WT-1")

    wetask = bind("wetask", deliver=deliver, lookup=lookup)
    path = base + "/connectors/wetask/" + task["id"]
    plan = admin.call(path)
    assert wetask.dispatch_once() is None
    approval = approved(version=plan["version"], fingerprint=plan["fingerprint"])
    assert admin.call(path, approval)["state"] == "QUEUED"
    assert wetask.dispatch_once() == "UNCERTAIN" and wetask.dispatch_once() is None
    assert len(jobs) == 1 and jobs[0]["idempotencyKey"] == plan["fingerprint"] and "lease" not in jobs[0]
    assert wetask.reconcile_page() == Reconciliation(1, 0, 0, "")
    assert wetask.reconcile_page() == Reconciliation(0, 0, 0, "")
    assert checks == [plan["fingerprint"]] and len(jobs) == 1
    link, = wetask.links()["items"]
    claim = dict(eventId="claim-1", externalId="WT-1", employeeId="E2", projectKey="OPS-1",
                 sourceVersion=1, version=link["version"], action="CLAIM")
    started = wetask.ingest(claim)
    change = dict(claim, eventId="progress-2", sourceVersion=2, version=started["version"],
                  action="PROGRESS", progress=65, note="已汇总")
    assert wetask.ingest(change)["outcome"] == "APPLIED"
    assert wetask.ingest(change)["outcome"] == "DUPLICATE"
    personal, = member.call("/api/teamops/inbox?filter=OWNED")["items"]
    team, = admin.call(base + "/tasks?projectId=" + project)["items"]
    assert personal["id"] == team["id"] == task["id"] and team["progress"] == personal["progress"] == 65
    mail_path = base + "/connectors/outlook/" + published["id"]
    preview = admin.call(mail_path)
    content = preview["body"].encode("utf-8")
    assert "提交周报" in preview["body"] and "65%" in preview["body"] and "已汇总" not in preview["body"]
    assert preview["attachment"]["sha256"] == sha256(content).hexdigest()
    assert not member.call(mail_path)["canSend"]
    sent = []

    @accept_minutes_attachment
    def deliver_minutes(job):
        payload = job["payload"]
        assert payload["recipients"] == ["alice@corp.example"]
        assert payload["attachment"] == {**preview["attachment"], "data": content}
        sent.append(job["idempotencyKey"])
        return Receipt.sent("MAIL-1", attachment_sha256=sha256(payload["attachment"]["data"]).hexdigest())

    sender = bind("outlook", deliver=deliver_minutes, lookup=lambda key: Receipt.uncertain())
    assert sender.dispatch_once() is None
    approval = approved(version=preview["version"], fingerprint=preview["fingerprint"])
    assert admin.call(mail_path, approval)["state"] == "QUEUED"
    assert sender.dispatch_once() == "SENT" and sender.dispatch_once() is None
    assert sent == [preview["fingerprint"]] and admin.call(mail_path)["state"] == "SENT"
    admin.connection.close()
    member.connection.close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, default=support["DEFAULT_JAR"])
    parser.add_argument("--java", default="java")
    args = parser.parse_args()
    if not __debug__ or not args.jar.is_file():
        parser.error("Build the backend first and run without -O")
    assert version("databuddy-teamops-bridge") == contract()["version"]
    assert "check_account_once" in contract()["providers"]["wetask"]["methods"]
    assert callable(Adapter.check_account_once)
    assert "list_projects_once" in contract()["providers"]["wetask"]["methods"]
    assert callable(Adapter.list_projects_once)
    assert "list_todos_once" in contract()["providers"]["wetask"]["methods"]
    assert callable(Adapter.list_todos_once)
    assert "todo_action_once" in contract()["providers"]["wetask"]["methods"]
    assert callable(Adapter.todo_action_once)
    assert "todo_files_once" in contract()["providers"]["wetask"]["methods"]
    assert callable(Adapter.todo_files_once)
    assert callable(Adapter.evidence_once)
    assert {p for p, v in contract()["providers"].items() if "evidence_once" in v["methods"]} == {"wetask", "outlook"}
    assert "workspace_once" in contract()["providers"]["wetask"]["methods"]
    assert callable(Adapter.workspace_once)
    assert "workspace_files_once" in contract()["providers"]["wetask"]["methods"]
    assert callable(Adapter.workspace_files_once)
    assert contract()["providers"]["outlook"]["minutesAttachment"]["optIn"] == "accept_minutes_attachment"
    assert callable(accept_minutes_attachment)
    with tempfile.TemporaryDirectory() as directory:
        work = Path(directory).resolve()
        secrets_pair = [secrets.token_urlsafe(32) for _ in range(2)]
        launch = (args.java, args.jar.resolve(), work, secrets_pair[0])
        with support["backend"](*launch) as port:
            tenant, project = support["bootstrap"](port, *secrets_pair)
        tokens = {p: secrets.token_hex(32) for p in support["PROVIDERS"]}
        policy = support["write_policy"](work, tenant, project, tokens)
        settings = json.loads(policy.read_text(encoding="utf-8"))
        settings["tenants"][tenant]["outlookMinutesAttachment"] = True
        policy.write_text(json.dumps(settings), encoding="utf-8")
        cert = work / "cert.pem"
        subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-keyout", work/"key.pem",
                        "-out", cert, "-days", "1", "-subj", "/CN=127.0.0.1", "-addext",
                        "subjectAltName=IP:127.0.0.1"], check=True, capture_output=True, timeout=15)
        (work / "application.properties").write_text(
            "server.ssl.enabled=true\nserver.ssl.certificate=file:cert.pem\n"
            "server.ssl.certificate-private-key=file:key.pem\n", encoding="ascii")
        with support["backend"](*launch, policy) as port:
            verify(work, port, cert, tenant, project, tokens, *secrets_pair)

        # Evidence is gated by workspace mode. Exercise the real, authenticated empty queues
        # separately from the manual dispatch approval flow above.
        settings = json.loads(policy.read_text(encoding="utf-8"))
        settings["tenants"][tenant]["wetaskWorkspace"] = True
        settings["tenants"][tenant]["wetaskTeamFiles"] = True
        policy.write_text(json.dumps(settings), encoding="utf-8")

        def unexpected_read(job):
            raise AssertionError("no evidence jobs expected")

        with support["backend"](*launch, policy) as port:
            for provider in ("outlook", "wetask"):
                client = bound_adapter(work, port, cert, tenant, tokens, provider)
                assert client.evidence_once(unexpected_read) is False
                if provider == "wetask":
                    assert client.todo_files_once(unexpected_read, unexpected_read) is False
                    assert client.workspace_files_once(unexpected_read, unexpected_read) is False
        print("PASS installed wheel, Spring HTTPS, meeting replay, approval, uncertain receipt, lookup, "
              "personal/team progress, Outlook minutes attachment, Outlook/WeTask evidence polling, multi-file queues")


if __name__ == "__main__":
    main()
