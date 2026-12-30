"""Exercise the shipped private gateway against a temporary Java service and H2.
Requires Docker Compose v2, preloaded nginx:1.29-alpine and eclipse-temurin:21-jre-alpine,
OpenSSL and the packaged backend. Never configure it with a live enterprise connector.
"""
import argparse
from contextlib import contextmanager
from http.client import HTTPSConnection
import json
import os
from pathlib import Path
import runpy
import secrets
import socket
import ssl
import subprocess
import tempfile
import time

from teamops_bridge import Bridge, BridgeError, Receipt
from teamops_bridge.v1 import Adapter

ROOT = Path(__file__).resolve().parents[1]
FIXTURE = runpy.run_path(str(ROOT / "scripts/verify-teamops-enterprise.py"))
GATEWAY = "teamops-bridge-gateway"
HOST = "127.0.0.1"


def port():
    with socket.socket() as probe:
        probe.bind((HOST, 0))
        return probe.getsockname()[1]


def certificate(work):
    cert, key = work / "server.crt", work / "server.key"
    subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-days", "1", "-nodes",
                    "-subj", "/CN=TeamOps-Local-Test", "-addext", f"subjectAltName=IP:{HOST}",
                    "-keyout", key, "-out", cert], check=True, stderr=subprocess.DEVNULL)
    return cert, key


@contextmanager
def services(work, jar, startup_timeout=100, auth_timeout=15):
    cert, key = certificate(work)
    password = secrets.token_urlsafe(32)
    policy = work / "connectors.json"
    policy.write_text('{"tenants":{}}')
    api, gateway = port(), port()
    while gateway == api:
        gateway = port()
    # The extra Java loopback port is ONLY for creating users and fixtures in this disposable stack.
    base = work / "test.json"
    base.write_text(json.dumps({"services": {"java-api": {
        "image": "eclipse-temurin:21-jre-alpine",
        "entrypoint": ["java", "-XX:ActiveProcessorCount=2", "-XX:TieredStopAtLevel=1", "-Xmx768m",
                       "-jar", "/app.jar"],
        "working_dir": "/work",
        "ports": [f"{HOST}:{api}:8080"],
        "volumes": [{"type": "bind", "source": str(jar), "target": "/app.jar", "read_only": True,
                     "bind": {"create_host_path": False}}],
        "environment": {"FINFLOW_AUTH_DEFAULT_USERNAME": "organizer", "FINFLOW_AUTH_DEFAULT_PASSWORD": password,
                        "FINFLOW_AUTH_JWT_SECRET": secrets.token_hex(32), "WORKER_BASE_URL": "http://127.0.0.1:1",
                        "DATABASE_URL": "jdbc:h2:file:./data/test;MODE=PostgreSQL"},
        "healthcheck": {"test": ["CMD", "wget", "-Y", "off", "-q", "-O", "/dev/null", "http://127.0.0.1:8080/actuator/health"],
                        "interval": "1s", "timeout": "3s", "retries": startup_timeout - 10},
    }}}))
    env = {k: os.environ[k] for k in ("PATH", "HOME", "LANG", "DOCKER_HOST", "DOCKER_CONFIG", "XDG_RUNTIME_DIR")
           if k in os.environ}
    host = env.get("DOCKER_HOST") or subprocess.check_output(
        ["docker", "context", "inspect", "--format", "{{.Endpoints.docker.Host}}"], text=True, env=env).strip()
    if not host.startswith("unix://"):
        raise SystemExit("Use a local Unix socket Docker daemon for this isolated test.")
    env.update(STUDIO_BRIDGE_TLS_CERT=str(cert), STUDIO_BRIDGE_TLS_KEY=str(key), STUDIO_BRIDGE_PORT=str(gateway),
               FINFLOW_TEAMOPS_CONNECTORS_FILE=str(policy))
    prefix = ["docker", "compose", "--env-file", os.devnull, "--project-directory", str(ROOT),
              "--project-name", "bridge-test-" + secrets.token_hex(8), "-f", str(base),
              "-f", str(ROOT / "docker-compose.teamops.yml"), "-f", str(ROOT / "docker-compose.bridge.yml")]

    def compose(*args):
        limit = startup_timeout + 50 if args[0] == "up" else 150
        return subprocess.check_output([*prefix, *args], cwd=work, env=env, timeout=limit)

    try:
        compose("up", "-d", "--pull", "never", "--wait", "--wait-timeout", str(startup_timeout))
        member_password = secrets.token_urlsafe(32)
        tenant, project = FIXTURE["bootstrap"](api, password, member_password, auth_timeout=auth_timeout)
        tokens = {p: secrets.token_hex(32) for p in FIXTURE["PROVIDERS"]}
        # Preserve the inode of the read-only bind mount when writing the fresh test policy.
        assert FIXTURE["write_policy"](work, tenant, project, tokens) == policy
        config = json.loads(policy.read_text())
        config["tenants"][tenant]["wetaskWorkspace"] = True
        tokens["personal"] = secrets.token_hex(32)
        config["personalWeTask"] = dict(wetaskToken=tokens["personal"], sharedTenants=[tenant],
                                        people={"organizer": {"employeeId": "E1"}, "alice": {"employeeId": "E2"}})
        policy.write_text(json.dumps(config))
        compose("restart", "--no-deps", "java-api")
        compose("up", "-d", "--pull", "never", "--wait", "--wait-timeout", str(startup_timeout))
        assert compose("port", GATEWAY, "9443").decode().strip() == f"{HOST}:{gateway}"
        yield gateway, cert, tenant, project, tokens, FIXTURE["Client"](api, auth_timeout=auth_timeout).login("organizer", password), \
            FIXTURE["Client"](api, auth_timeout=auth_timeout).login("alice", member_password)
        logs = compose("logs", "--no-color", GATEWAY)
        assert b"/internal/" not in logs and all(token.encode() not in logs for token in tokens.values())
    finally:
        compose("down", "--volumes", "--timeout", "10")


class Gateway:
    def __init__(self, gateway, cert, tenant, provider, token):
        self.port, self.tenant, self.provider, self.token = gateway, tenant, provider, token
        self.prefix = f"/internal/teamops/{tenant}/{provider}"
        self.tls = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        self.tls.load_verify_locations(cafile=cert)

    def call(self, path, data=None, expect=200, *, headers=None, method=None, absolute=False):
        conn = HTTPSConnection(HOST, self.port, context=self.tls, timeout=15)
        try:
            conn.request(method or ("POST" if data is not None else "GET"),
                         path if absolute else self.prefix + path, None if data is None else json.dumps(data),
                         {"Authorization": "Bearer " + self.token, "Content-Type": "application/json", **(headers or {})})
            response = conn.getresponse()
            body = response.read()
            assert response.status == expect, (self.provider, path, response.status, "expected", expect)
            assert not response.getheader("Set-Cookie")
            if expect == 200:
                assert "no-store" in response.getheader("Cache-Control", "")
                return json.loads(body)
        finally:
            conn.close()

    def sdk(self, cert):
        os.environ.pop("TEAMOPS_BRIDGE_TOKEN_FILE", None)
        os.environ.update(TEAMOPS_BRIDGE_URL=f"https://{HOST}:{self.port}", TEAMOPS_BRIDGE_PROVIDER=self.provider,
                          TEAMOPS_BRIDGE_TENANT=self.tenant, TEAMOPS_BRIDGE_TOKEN=self.token,
                          TEAMOPS_BRIDGE_CA_FILE=str(cert))
        return Bridge.from_env()


def verify(gateway, cert, tenant, project, tokens, admin, member):
    peers = {p: Gateway(gateway, cert, tenant, p, tokens[p]) for p in FIXTURE["PROVIDERS"]}
    site = Gateway(gateway, cert, "personal", "wetask", tokens["personal"])
    wetask, outlook, welink = (peers[p] for p in ("wetask", "outlook", "welink"))
    for peer in peers.values():
        deadline = time.monotonic() + 15
        while True:
            try:
                assert peer.sdk(cert).ready()["ready"] is True
                break
            except BridgeError as error:
                if error.status not in (502, 503, 504) or time.monotonic() >= deadline:
                    raise
                time.sleep(.5)
    # Trusting the temporary CA must not turn off hostname or chain validation.
    for context, hostname in ((wetask.tls, "wrong.invalid"), (ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT), HOST)):
        with socket.create_connection((HOST, gateway), timeout=10) as channel:
            try:
                with context.wrap_socket(channel, server_hostname=hostname):
                    raise AssertionError("An invalid TLS identity was accepted")
            except ssl.SSLCertVerificationError:
                pass
    for path in ("/", "/api/auth/login", "/api/teamops/inbox", "/device/teamops/status", "/actuator/health"):
        wetask.call(path, expect=404, absolute=True)
    for path in ("/ready?token=ignored", "/links?other=ignored", "/calendar"):
        wetask.call(path, expect=404)
    wetask.call("/claim", expect=404)
    wetask.call("/account/claim", expect=404)
    wetask.call("/account/claim?query=unexpected", {}, expect=404)
    assert wetask.sdk(cert).check_account_once(lambda _: None) is False
    assert wetask.sdk(cert).list_projects_once(lambda _: None) is False
    for bridge in (outlook, wetask):
        bridge.call("/agent/claim", expect=404)
        bridge.call("/agent/claim?extra=true", {}, expect=404)
        bridge.call("/agent/claim", {}, headers={"Authorization":"Bearer "+tokens["welink"]}, expect=403)
        bridge.call("/agent/claim", {}, headers={"Cookie":"bad=1"}, expect=403)
        bridge.call("/agent/receipt", dict(lease="invalid",state="FAILED"), expect=403)
        assert bridge.call("/agent/claim", {}) == {}
        bridge.call("/evidence/claim", expect=404)
        bridge.call("/evidence/claim?unexpected=yes", {}, expect=404)
        for header in ({"Cookie":"bad=1"}, {"Origin":"https://example.invalid"},
                       {"Authorization":"Bearer "+tokens["welink"]}):
            bridge.call("/evidence/claim", {}, headers=header, expect=403)
        bridge.call("/evidence/receipt", {"leaseId":"stale","state":"FAILED"}, expect=403)
        assert bridge.sdk(cert).evidence_once(lambda _: None) is False
    welink.call("/agent/claim", {}, expect=404)
    welink.call("/evidence/claim", {}, expect=404)
    wetask.call("/projects/claim", expect=404)
    wetask.call("/todos/claim", expect=404)
    wetask.call("/todos/claim?unexpected=true", {}, expect=404)
    wetask.call("/todos/claim", {}, headers={"Origin":"https://example.invalid"}, expect=403)
    wetask.call("/todos/receipt", {"leaseId":"stale"}, expect=403)
    wetask.call("/todos/actions/claim", expect=404)
    wetask.call("/todos/actions/claim?other=true", {}, expect=404)
    wetask.call("/todos/actions/claim", {}, headers={"Cookie":"bad=1"}, expect=403)
    wetask.call("/todos/actions/file", dict(leaseId="invalid",offset=0), expect=403)
    wetask.call("/todos/actions/files-claim", expect=404)
    wetask.call("/todos/actions/files-claim?other=true", {}, expect=404)
    wetask.call("/todos/actions/files-claim", {}, headers={"Cookie":"bad=1"}, expect=403)
    assert wetask.call("/todos/actions/files-claim", {}) == {}
    wetask.call("/todos/actions/files-read", dict(leaseId="invalid", fileIndex=0, offset=0), expect=403)
    wetask.call("/todos/actions/files-receipt", dict(leaseId="invalid", outcome="SENT"), expect=403)
    wetask.call("/todos/actions/receipt", dict(leaseId="invalid",outcome="SENT"), expect=403)
    wetask.call("/workspace/claim", expect=404)
    wetask.call("/workspace/claim?unexpected=true", {}, expect=404)
    wetask.call("/workspace/claim", {}, headers={"Cookie": "ignored=yes"}, expect=403)
    wetask.call("/workspace/receipt", {"leaseId": "absent", "outcome": "FAILED"}, expect=403)
    wetask.call("/projects/receipt", {"state": "UNAVAILABLE", "leaseId": "stale","items":[]}, expect=403)
    wetask.call("/account/receipt", {"state": "UNAVAILABLE", "leaseId": "stale"}, expect=403)
    wetask.call("/ready", method="POST", expect=404)
    wetask.call("/internal/teamops/other/wetask/ready", expect=403, absolute=True)
    wetask.call("/links?size=0", expect=400)  # prove the query reaches the Java validator
    for header in ({"Cookie": "test=unused"}, {"Origin": "https://example.invalid"},
                   {"Authorization": ""}, {"Authorization": "Bearer " + tokens["welink"]}):
        wetask.call("/ready", headers=header, expect=403)
    welink.call("/chat-key?employeeId=E1", expect=403)  # chat is disabled by the test policy
    welink.call("/pair", {}, expect=403)
    welink.call("/chat-transfer", {}, expect=400)
    assert wetask.sdk(cert).links(size=1)["items"] == []
    assert outlook.sdk(cert).uncertain(size=1)["items"] == []
    assert site.sdk(cert).ready()["ready"]
    site.call("/ready", headers={"Authorization": "Bearer " + tokens["wetask"]}, expect=403)
    wetask.call("/ready", headers={"Authorization": "Bearer " + tokens["personal"]}, expect=403)
    for path in ("/workspace/claim", "/claim", "/agent/claim", "/projects/claim", "/todos/actions/claim",
                 "/account/claim?x=1", "/todos/claim?x=1", "/progress"):
        site.call(path, {}, expect=404)
    site.call("/links", expect=404)
    site.call("/internal/teamops/personal/outlook/ready", expect=404, absolute=True)
    site.call("/account/claim", {}, headers={"Cookie": "bad=1"}, expect=403)
    site.call("/todos/claim", {}, headers={"Origin": "https://example.invalid"}, expect=403)
    identity = "/api/teamops/my-wetask-account"
    assert member.call(identity, {})["state"] == "CHECKING"
    assert site.sdk(cert).check_account_once(lambda _: "E2")
    assert member.call(identity, {})["state"] == "CONNECTED"
    print("PASS TLS, isolated routes, no browser sessions, provider authorization, SDK pagination")
    base = "/api/teamops/" + tenant
    meeting = FIXTURE["meeting"](admin, member, base, project, outlook, welink)
    FIXTURE["dispatch"](admin, member, base, "outlook", outlook, meeting, "mail-1")
    task = FIXTURE["assign"](admin, base, project, meeting)
    def deliver(command):
        assert command["actorEmployeeId"] == "E1"
        assert command["objectId"] == task["id"] and command["payload"]["ownerEmployeeId"]=="E2"
        return Receipt.sent("WT-1")
    wetask.sdk(cert)
    adapter = Adapter(provider="wetask", tenant=tenant, deliver=deliver, lookup=lambda _: Receipt.uncertain())
    assert adapter.dispatch_once() == "SENT"
    assert adapter.dispatch_once() is None
    path = "/api/teamops/my-wetask-inbox"
    assert member.call(path, {})["sources"][0]["state"] == "CHECKING"
    def lookup(employee):
        assert employee=="E2"
        def records():
            yield dict(employeeId="E2",externalId="WT-1",projectKey="OPS-1",title="已关联",status="待处理")
            for i in range(211):
                yield dict(employeeId="E2",externalId="T-"+str(i),projectKey="other",title="本人工作",status="待核对",
                           progress=i%100,dueAt="2027-01-01T10:00:00+08:00",version=12,actions=["SUBMIT"])
        return employee,records()
    assert adapter.list_todos_once(lookup)
    listing = member.call(path, dict(page=3,size=100))
    assert listing["total"] == 211 and len(listing["items"]) == 11
    assert not adapter.list_todos_once(lookup)
    print("PASS automatic dispatch via SDK, HTTPS private paginated inbox and duplicate exclusion")
    def site_todos(employee):
        assert employee == "E2"
        return "E2", [dict(employeeId="E2", externalId="WT-1", projectKey="OPS-1", title="已关联", status="待处理"),
                      dict(employeeId="E2", externalId="T-1", projectKey="other", title="同源副本", status="待核对"),
                      dict(employeeId="E2", externalId="P-1", projectKey="P", title="仅本人", status="待核对")]
    assert site.sdk(cert).list_todos_once(site_todos)
    assert member.call(path, {})["total"] == 212
    assert member.call(path, {"tenantId": tenant})["total"] == 211
    private = runpy.run_path(str(ROOT / "scripts/verify-personal-wetask.py"))
    target = dict(tenantId=tenant, projectKey="other", externalId="T-1")
    cmd = FIXTURE["approved"](**target, version=12, action="SUBMIT", note="已完成核对")
    data = b"part,total\n" + b"item,18\n"*55100
    job = private["upload"](member, cmd, data, 200)
    received = []
    def submit(item):
        received.append(item)
        return dict(outcome="SENT", verifiedEmployeeId="E2", projectKey="other", externalId="T-1", remoteVersion=13)
    assert adapter.todo_action_once(submit, lambda _: None)
    assert not adapter.todo_action_once(submit, lambda _: None)
    item, = received
    assert item["attachment"]["data"] == data and item["idempotencyKey"] == job["id"]
    assert item["note"] == cmd["note"] and item["action"] == "SUBMIT" and item["expectedVersion"] == 12
    assert member.call(path+"/status", target)["state"] == "SENT"
    assert adapter.list_todos_once(lambda employee: (employee, []))
    left, = member.call(path, {})["items"]
    assert left["externalId"] == "P-1"
    print("PASS HTTPS employee submit, SDK file chunks, validated receipt and source refresh")
    def private_todos(employee):
        assert employee == "E2"
        return "E2", [dict(employeeId="E2", projectKey="P", externalId="P-2", title="本人工作", status="待核对",
                            version=4, actions=["PROGRESS"])]
    assert site.sdk(cert).list_todos_once(private_todos)
    item, = member.call(path, {})["items"]
    assert item["tenantId"] == "personal" and item["externalId"] == "P-2" and not item["actions"]
    assert not member.call(path, dict(tenantId=tenant))["items"]
    print("PASS site identity and read-only personal inbox, team action and data isolation")
    assert wetask.sdk(cert).links(size=1)["items"][0]["taskId"] == task["id"]
    FIXTURE["progress"](admin, member, base, task, wetask)
    def execute(command):
        assert command["employeeId"] == "E1" and command["operation"] == "PROGRESS"
        assert command["fields"]["action"] == "ACCEPT" and command["expectedVersion"] == 3
        return dict(outcome="SENT", verifiedEmployeeId="E1", projectKey="OPS-1", externalId="WT-1", remoteVersion=4)
    wetask.sdk(cert)
    adapter = Adapter(provider="wetask", tenant=tenant)
    assert adapter.workspace_once(execute, lambda _: None)
    assert not adapter.workspace_once(execute, lambda _: None)
    assert admin.call(base + "/wetask-workspace/tasks/" + task["id"])["state"] == "SENT"
    print("PASS HTTPS calendar, meeting, approval, claims, receipts, WeTask progress and human acceptance")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, default=FIXTURE["DEFAULT_JAR"])
    parser.add_argument("--startup-timeout", type=int, default=100,
                        help="Seconds to allow only for container startup on slow CI workers (100–900).")
    parser.add_argument("--auth-timeout", type=int, default=15,
                        help="Timeout only for initial test account password validation and setup (15–90 seconds).")
    args = parser.parse_args()
    if not 15 <= args.auth_timeout <= 90:
        parser.error("--auth-timeout must be between 15 and 90 seconds")
    if not 100 <= args.startup_timeout <= 900:
        parser.error("--startup-timeout must be between 100 and 900 seconds")
    if not __debug__ or not args.jar.is_file():
        parser.error("Use a packaged Java backend and run without -O.")
    with tempfile.TemporaryDirectory(prefix="studio-bridge-") as folder:
        with services(Path(folder), args.jar.resolve(), args.startup_timeout, args.auth_timeout) as configuration:
            verify(*configuration)
    print("PASS isolated Java and Nginx containers stopped, no adapter request data in gateway logs")


if __name__ == "__main__":
    main()
