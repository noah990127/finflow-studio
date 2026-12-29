"""Exercise paired device protocol across two loopback Studio JVMs and ephemeral PostgreSQL.

Python 3.11+, cryptography, websockets>=15, openssl, Java 21 and the PostgreSQL tools used
by verify-teamops-cluster.py. Synthetic evidence and a temporary TLS trust root only.
No browser, employee program, company endpoint or existing application database is used.
"""
import argparse
from base64 import b64encode
from concurrent.futures import ThreadPoolExecutor
from datetime import UTC, datetime, timedelta
import http.client
import json
import os
from pathlib import Path
import runpy
import secrets
import shutil
import ssl
import subprocess
import sys
import tempfile
from threading import Barrier
import time
from urllib.parse import urlencode
from uuid import uuid4

from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
from cryptography.hazmat.primitives.serialization import Encoding, PublicFormat
from websockets.sync.client import connect
from websockets.exceptions import ConnectionClosed

HERE = Path(__file__).resolve().parent
cluster = runpy.run_path(str(HERE / "verify-teamops-cluster.py"))
sys.path.insert(0, str(HERE))
from teamops_bridge.series import sign_series

HOST = cluster["LOCAL"]
ACCOUNT = cluster["ACCOUNT"]
SERIES = "test-project-weekly"


def confirmed(**fields):
    return dict(requestId=str(uuid4()), confirmed=True, **fields)


def race(ports, operation):
    gate = Barrier(len(ports))

    def run(port):
        gate.wait(timeout=10)
        return operation(port)

    with ThreadPoolExecutor(max_workers=len(ports)) as pool:
        return list(pool.map(run, ports))


def run(args, root, pg, sql):
    storage = root / "storage"
    storage.mkdir()
    private = Ed25519PrivateKey.generate()
    public = private.public_key().public_bytes(Encoding.DER, PublicFormat.SubjectPublicKeyInfo)
    cert, key = root / "test.crt", root / "test.key"
    subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
                    "-subj", "/CN=" + HOST, "-addext", "subjectAltName=IP:" + HOST,
                    "-keyout", key, "-out", cert], check=True, timeout=15, capture_output=True)
    tls = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    tls.load_verify_locations(cafile=cert)
    password = secrets.token_urlsafe(32)
    props = {"server.ssl.enabled": True, "server.ssl.certificate": cert.as_uri(),
             "server.ssl.certificate-private-key": key.as_uri(),
             "finflow.teamops.series-public-key": b64encode(public).decode(),
             "finflow.teamops.meeting-model-enabled": "false"}
    env = dict(PATH=os.environ["PATH"], LANG="C.UTF-8", DATABASE_DRIVER="org.postgresql.Driver",
               DATABASE_URL=f"jdbc:postgresql://{HOST}:{pg['PGPORT']}/postgres", DATABASE_USERNAME=pg["PGUSER"],
               DATABASE_PASSWORD=pg["PGPASSWORD"], FINFLOW_STORAGE_ROOT=str(storage), FINFLOW_AUTH_DEFAULT_USERNAME=ACCOUNT,
               FINFLOW_AUTH_DEFAULT_PASSWORD=password, FINFLOW_AUTH_JWT_SECRET=secrets.token_urlsafe(48),
               WORKER_BASE_URL="http://127.0.0.1:1", SPRING_APPLICATION_JSON=json.dumps(props))

    def call(port, path, body=None, headers=None, expect=200, login=False):
        connection = http.client.HTTPSConnection(HOST, port, context=tls, timeout=30)
        try:
            connection.request("GET" if body is None else "POST", path,
                               None if body is None else json.dumps(body),
                               {"Content-Type": "application/json", **(headers or {})})
            reply = connection.getresponse()
            assert reply.status == expect, (path, reply.status, expect)
            data = reply.read()
            if login:
                cookie = reply.getheader("Set-Cookie", "").split(";")[0]
                assert cookie
                return {"Cookie": cookie}
            return json.loads(data) if data and expect == 200 else {}
        finally:
            connection.close()

    def web(port, path, body=None):
        return call(port, path, body, cookie)

    def device(port, route, body=None, expect=200):
        return call(port, "/device/teamops/" + route, body or {}, auth, expect)

    def wake(port):
        return connect(f"wss://{HOST}:{port}/device/teamops/wake", ssl=tls, proxy=None,
                       additional_headers=auth, compression=None, close_timeout=2)

    def claim(port):
        return device(port, "claim", {"mode": "LOGIN"}).get("job")

    def acknowledge(port, job, result, expect=200):
        response = device(port, "receipt", dict(id=job["id"], lease=job["lease"],
                                                outcome="SUCCESS", result=result), expect)
        if expect == 200:
            assert response["accepted"]

    def occurrence():
        # Wait for a distinct post-grant instant. Use the same provider ID on both occurrences.
        started = datetime.now(UTC).replace(microsecond=0) + timedelta(seconds=1)
        ended = started + timedelta(seconds=1)
        time.sleep(max(0, ended.timestamp() - time.time()) + .08)
        return dict(bindingId=binding, version=1, meetingId="reused-id", seriesId=SERIES, title="测试例会",
                    heldAt=started.isoformat(), endedAt=ended.isoformat())

    def signed(item, job, text):
        proof = sign_series(sign=private.sign, tenant=tenant, host=ACCOUNT, job_id=job["id"],
                            meeting_id=item["meetingId"], series_id=SERIES, held_at=item["heldAt"],
                            title=item["title"], transcript=text, participants=["alice"], verified_host_lines=[1])
        return dict(text=text, attestation=proof)

    def ready(port, event):
        assert device(port, "series/ready", event)["accepted"]

    node = cluster["node"]
    with node(root, args, env, "a") as a, node(root, args, env, "b") as b:
        for jvm in (a, b):
            cluster["wait"](jvm[1], "cluster startup")
            assert call(jvm[0], "/actuator/health")["status"] == "UP"
        left, right = ports = a[0], b[0]
        cookie = call(left, "/api/auth/login", dict(username=ACCOUNT, password=password), login=True)
        tenant = web(right, "/api/teamops/tenants", confirmed(name="设备集群测试"))["id"]
        base = "/api/teamops/" + tenant
        invitation = web(left, "/api/auth/invitations", dict(username="alice", reset=False))
        call(right, "/api/auth/accept-invite", dict(token=invitation["token"], password=secrets.token_urlsafe(32)))
        web(right, base + "/members", confirmed(username="alice", displayName="陈静", role="MEMBER",
                                                 unitId="", enabled=True, version=0))
        project = web(left, base + "/projects", confirmed(name="验收项目", owner=ACCOUNT, memberIds=["alice"]))["id"]
        devices = base + "/devices"
        code = web(left, devices + "/pairing", dict(confirmed=True, meetingSource="CLI"))["code"]
        secret = secrets.token_urlsafe(32)
        pair = call(right, "/device/teamops/pair", dict(code=code, name="模拟设备", secret=secret,
                    capabilities=["LIST", "IMPORT"], targets=[], meetingSource="CLI"))
        assert pair["actor"] == ACCOUNT
        auth = {"Authorization": "Bearer " + pair["deviceId"] + "." + secret}
        path = devices + "/" + pair["deviceId"]
        web(left, path + "/approve", dict(confirmed=True, fingerprint=pair["fingerprint"]))
        assert claim(right) is None
        with wake(left) as channel:
            # WSS is a process-local hint. The shared claim API is authoritative across replicas.
            assert channel.ping().wait(5)
            previous = dict(id="older", seriesId=SERIES, heldAt="2026-05-15T10:00:00+08:00", title="例会")
            jobs = path + "/jobs"
            listing = web(left, jobs, confirmed(kind="LIST", date="2026-05-15"))["id"]
            assert channel.recv(timeout=5) == "wake"
            job = claim(right)
            assert job["id"] == listing and job["kind"] == "LIST"
            acknowledge(left, job, {"meetings": [previous]})
            binding = web(right, path + "/bindings", confirmed(listJobId=listing, meetingId=previous["id"],
                          scope="SERIES", projectId=project, unitId=""))["id"]
            endpoint = path + "/bindings/" + binding
            web(right, endpoint + "/automation", confirmed(version=0, enabled=True, autoAssign=True,
                                                        allowModel=False, days=3, criteria="汇总结果", recover=False))
            rule, = device(left, "series")["rules"]
            assert rule["id"] == binding and rule["version"] == 1
            print("PASS paired on two TLS replicas, local WSS wake, other replica claims LIST", flush=True)

            first = occurrence()
            # One occurrence, simultaneous discoveries on two replicas and one claim winner.
            race(ports, lambda port: ready(port, first))
            assert sql("select count(*) from team_device_job where kind='IMPORT'") == "1"
            results = race(ports, claim)
            winner, = [job for job in results if job]
            assert winner["input"] == dict(meetingId="reused-id", automatic="1")
            result = signed(first, winner, "主持人：陈静跟进预算复核。")
            acknowledge(right, winner, result)
            acknowledge(left, winner, result)
            race(ports, lambda port: ready(port, first))
            assert not any(race(ports, claim))
            assert sql("select count(*) from team_meeting") == "1"
            assert sql("select count(*) from team_task where source_type='welink_auto' and owner='alice'") == "1"
            first_recap = web(left, endpoint + "/recap")
            task, = first_recap["items"]
            assert "预算复核" in task["title"] and task["status"] == "PENDING_CLAIM"
            print("PASS concurrent discovery and claim, replayed receipt, one meeting and one assignment", flush=True)

            second = occurrence()
            ready(right, second)
            # Simulate an interrupted process with a claimed job. Only the disposable test database is touched.
            old = claim(left)
            assert old and old["id"] != winner["id"] and claim(right) is None
            a[2].kill()
            a[2].wait(timeout=15)
            try:
                while channel.recv(timeout=5) == "wake":
                    pass
            except ConnectionClosed:
                pass
            else:
                raise AssertionError("expected socket disconnect")
        with wake(right) as replacement:
            assert replacement.ping().wait(5)
            assert claim(right) is None
            assert sql("""update team_device_job set lease_until=current_timestamp - interval '1 second'
                          where kind='IMPORT' and state='RUNNING' returning id""") == old["id"]
            new = claim(right)
            assert new["id"] == old["id"] and old["lease"] != new["lease"]
            result = signed(second, new, "主持人：陈静跟进客户回访。")
            acknowledge(right, old, result, expect=409)
            acknowledge(right, new, result)
            acknowledge(right, new, result)
            ready(right, second)
            assert claim(right) is None
            assert sql("select count(*) from team_meeting") == "2"
            assert sql("select count(*) from team_task") == "2"
            assert sql("select count(distinct auto_source) from team_device_job where kind='IMPORT'") == "2"
            history = web(right, endpoint + "/history")["items"]
            assert len(history) == 2 and all(row["assigned"] == 1 for row in history)
            assert len({row["meetingId"] for row in history}) == 2
            assert web(right, endpoint + "/recap")["meetingId"] == history[0]["meetingId"]
            previous = web(right, endpoint + "/recap?" + urlencode({"before": second["heldAt"]}))
            assert previous == first_recap and previous["meetingId"] == history[1]["meetingId"]
            web(right, path + "/revoke", dict(confirmed=True))
            device(right, "claim", expect=401)
            call(right, endpoint + "/recap", headers=cookie, expect=403)
            print("PASS JVM loss, WSS reconnect, expired lease reclaimed, stale receipt rejected, "
                  "same provider ID at distinct times, previous-meeting recap, revocation", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, default=cluster["DEFAULT_JAR"])
    parser.add_argument("--java", default="java")
    args = parser.parse_args()
    if not __debug__ or os.geteuid() == 0 or not args.jar.is_file():
        parser.error("Build the backend first, run unprivileged and without -O")
    for name in (args.java, "initdb", "pg_ctl", "psql", "openssl"):
        if not shutil.which(name):
            parser.error("Add " + name + " to PATH")
    with tempfile.TemporaryDirectory(prefix="studio-device-cluster-") as work:
        root = Path(work).resolve()
        with cluster["postgres"](root) as (pg, sql):
            run(args, root, pg, sql)


if __name__ == "__main__":
    main()
