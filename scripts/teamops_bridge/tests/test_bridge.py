"""Exercise the public SDK and CLI over real, isolated TLS. No company credentials or traffic."""
from base64 import b64decode, b64encode
from contextlib import redirect_stderr, redirect_stdout
from datetime import UTC, datetime, timedelta
from hashlib import sha256
from http.server import BaseHTTPRequestHandler, HTTPServer
from importlib.util import find_spec
from io import StringIO
import json
import os
from pathlib import Path
import secrets
import shutil
import ssl
import subprocess
import sys
import tempfile
import threading
import unittest
from uuid import uuid4

from teamops_bridge import Bridge, BridgeError, Receipt, transcript_fields, accept_minutes_attachment
from teamops_bridge.v1 import Adapter, Reconciliation, contract


SCRIPTS = Path(__file__).resolve().parents[2]
PREFIX = "/internal/teamops/local/"
TODO_CLAIM = {"leaseId": "personal-lease", "employeeId": "E001"}
TODO = {"employeeId": "E001", "projectKey": "p1", "externalId": "WT-1", "title": "核验审批", "status": "待复核"}
ACTION = dict(TODO_CLAIM, verifyOnly=False, idempotencyKey="unique-key", expectedVersion=5,
              projectKey="p1", externalId="WT-1", action="CLAIM")
SENT = dict(outcome="SENT", verifiedEmployeeId="E001", projectKey="p1", externalId="WT-1", remoteVersion=6)
ACTION_PATH = PREFIX + "wetask/todos/actions/"
MEETING = {"externalId": "occurrence-5", "hostEmployeeId": "E1", "participantEmployeeIds": ["E2"],
           "title": "本周例会", "transcript": "决定：周五评审", "heldAt": "2026-05-13T08:00:00Z",
           "timeZone": "Asia/Shanghai", "consent": True}


class Listener(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        data = self.rfile.read(int(self.headers.get("Content-Length", "0")))
        self.server.calls.append((self.command, self.path, json.loads(data) if data else None))
        if self.headers.get("Authorization") != "Bearer " + self.server.token:
            self.send_error(403)
            return
        if not self.server.replies:
            self.send_error(500)
            return
        status, body = self.server.replies.pop(0)
        if status == 0:  # Connection lost after accepting a request.
            return
        if not isinstance(body, bytes):
            body = json.dumps(body).encode()
        self.send_response(status)
        if status == 307:
            self.send_header("Location", "/unexpected")
        self.send_header("Content-Type", "application/json;charset=UTF-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        try:
            self.wfile.write(body)
        except OSError:  # client declined an oversized response
            pass

    do_POST = do_GET


@unittest.skipUnless(shutil.which("openssl"), "openssl required for ephemeral loopback certificate")
class BridgeTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        directory = tempfile.TemporaryDirectory()
        cls.addClassCleanup(directory.cleanup)
        cls.cert = directory.name + "/cert.pem"
        key = directory.name + "/key.pem"
        subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-keyout", key,
                        "-out", cls.cert, "-days", "1", "-subj", "/CN=127.0.0.1", "-addext",
                        "subjectAltName=IP:127.0.0.1"], check=True, capture_output=True, timeout=15)
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        ctx.load_cert_chain(cls.cert, key)
        cls.server = HTTPServer(("127.0.0.1", 0), Listener)
        cls.addClassCleanup(cls.server.server_close)
        cls.server.socket = ctx.wrap_socket(cls.server.socket, server_side=True)
        cls.url = f"https://127.0.0.1:{cls.server.server_port}"
        worker = threading.Thread(target=cls.server.serve_forever, daemon=True)
        worker.start()
        cls.addClassCleanup(worker.join)
        cls.addClassCleanup(cls.server.shutdown)

    def setUp(self):
        self.server.token = secrets.token_hex(32)
        self.calls = self.server.calls = []
        self.replies = self.server.replies = []
        self.env = {"TEAMOPS_BRIDGE_URL": self.url, "TEAMOPS_BRIDGE_TOKEN": self.server.token,
                    "TEAMOPS_BRIDGE_TOKEN_FILE": "",
                    "TEAMOPS_BRIDGE_CA_FILE": self.cert, "TEAMOPS_BRIDGE_TENANT": "local",
                    "TEAMOPS_BRIDGE_PROVIDER": "wetask", "HTTPS_PROXY": "http://127.0.0.1:1",
                    "NO_PROXY": ""}
        for key, value in self.env.items():
            if key in os.environ:
                self.addCleanup(os.environ.__setitem__, key, os.environ[key])
            else:
                self.addCleanup(os.environ.pop, key, None)
            os.environ[key] = value

    def cli(self, *args, **overrides):
        result = subprocess.run([sys.executable, "-B", "-m", "teamops_bridge", *args],
                                cwd=SCRIPTS, capture_output=True, timeout=10, env={**self.env, **overrides})
        self.assertNotIn(self.server.token.encode(), result.stdout + result.stderr)
        return result

    def test_agent_connections_check_employee_before_access_and_never_retry_unknown_mail(self):
        for provider, operation, payload in [("outlook", "SEND_MAIL", dict(subject="进展", text="待核对", recipient="qa@example.org")),
                                             ("wetask", "SEARCH", dict(keyword="采购"))]:
            os.environ["TEAMOPS_BRIDGE_PROVIDER"] = provider
            adapter = Adapter(tenant="local", provider=provider)
            job = dict(lease="l1", requestId="a", employeeId="E1", operation=operation, payload=payload)
            seen = []
            for actor in ("E2", "E1"):
                self.replies.extend([(200, job), (200, {"accepted": True})])

                def execute(request):
                    seen.append(request)
                    if provider == "outlook":
                        raise TimeoutError()
                    return dict(state="READY", verifiedEmployeeId="E1", items=[
                        dict(project="PR", key="A", title="采购", version=5, actions=["PROGRESS"], excerpt="待核对", private="omit")])

                self.assertTrue(adapter.agent_once(lambda employee: actor, execute))
                receipt = self.calls[-1][-1]
                self.assertNotIn("omit", str(receipt))
                self.assertEqual(receipt["state"], "REVOKED" if actor=="E2" else "READY" if provider=="wetask" else "UNCERTAIN")
            self.assertEqual(len(seen), 1)
            self.assertNotIn("lease", seen[0])

    def test_uncertain_agent_writes_reconcile_from_a_private_journal_without_payload_or_replay(self):
        os.environ["TEAMOPS_BRIDGE_PROVIDER"] = "outlook"
        adapter = Adapter(tenant="local", provider="outlook")
        job = dict(lease="lease-1", requestId="a", employeeId="E1", operation="SEND_MAIL",
                   payload=dict(subject="进度", text="核对", recipient="qa@example.org"))
        writes, journal = [], []
        self.replies.extend([(200,job), (200,{"accepted":True}), (200,{"accepted":True})])
        def lost(cmd):
            writes.append(cmd)
            raise TimeoutError()
        adapter.agent_once(lambda e:e, lost, remember=lambda row:journal.append(row) or True)
        self.assertEqual(self.calls[-1][2]["state"], "UNCERTAIN")
        self.assertEqual(set(journal[0]), {"tenant","provider","requestId","employeeId","lease"})
        self.assertFalse(adapter.agent_reconcile(journal[0],lambda e:e,lambda key:None))
        self.assertFalse(adapter.agent_reconcile(journal[0],lambda e:"wrong",self.fail))
        receipt = dict(requestId="a", verifiedEmployeeId="E1",state="SENT",externalId="123")
        with self.assertRaises(BridgeError):
            adapter.agent_reconcile(journal[0],lambda e:e,lambda k:dict(receipt, requestId="wrong"))
        self.assertTrue(adapter.agent_reconcile(journal[0],lambda e:e,lambda k:receipt))
        self.assertEqual(len(writes),1)
        self.assertEqual(self.calls[-1][2],dict(lease="lease-1",verifiedEmployeeId="E1",state="SENT",externalId="123"))
        self.replies.extend([(200,dict(job,lease="lease-2",requestId="b")), (200,{"accepted":True})])
        adapter.agent_once(lambda e:e,lost,remember=lambda row:False)
        self.assertEqual(self.calls[-1][2]["state"],"FAILED")
        self.assertEqual(len(writes),1)

    def test_temporary_failure_only_retries_the_receipt_never_the_write(self):
        os.environ["TEAMOPS_BRIDGE_PROVIDER"] = "outlook"
        adapter = Adapter(tenant="local", provider="outlook")
        job = dict(lease="lease-1", requestId="a", employeeId="E1", operation="SEND_MAIL",
                   payload=dict(subject="进度", text="核对", recipient="qa@example.org"))
        seen = []

        def execute(request):
            seen.append(request)
            return dict(state="SENT", verifiedEmployeeId="E1", externalId="sent-1")

        self.replies.extend([(200, job), (503, {}), (200, {"accepted":True})])
        self.assertTrue(adapter.agent_once(lambda e: e, execute))
        self.assertEqual(len(seen), 1)
        self.assertEqual(len(self.calls), 3)
        self.assertEqual(self.calls[-2], self.calls[-1])
        self.replies.extend([(200, dict(job, lease="l2", requestId="b")), (403, {})])
        with self.assertRaises(BridgeError):
            adapter.agent_once(lambda e: e, execute)
        self.assertEqual(len(seen), 2)
        self.assertEqual(len(self.calls), 5)

    def test_workspace_scopes_execution_and_reconciles_without_resending(self):
        adapter = Adapter(tenant="local", provider="wetask")
        job = dict(leaseId="l", idempotencyKey="k", employeeId="E1", operation="UPDATE", projectKey="p",
                   expectedVersion=4, verifyOnly=False, fields=dict(name="标题", goal="目标", status="ACTIVE"))
        result = dict(outcome="SENT", verifiedEmployeeId="E1", remoteVersion=5, projectKey="p",
                      project=dict(job["fields"], private="secret"))
        ran, checked = [], []
        for verify, answer, state in [(False, result, "SENT"), (False, dict(result, remoteVersion=4), "UNCERTAIN"),
                                      (False, dict(result, verifiedEmployeeId="E2"), "UNCERTAIN"),
                                      (True, result, "SENT"), (True, None, "UNCERTAIN")]:
            self.replies.extend([(200, dict(job, verifyOnly=verify)), (200, {"state": state})])
            self.assertTrue(adapter.workspace_once(lambda payload: ran.append(payload) or answer,
                                                   lambda key: checked.append(key) or answer))
            self.assertEqual(self.calls[-1][2]["outcome"], state)
            self.assertNotIn("secret", str(self.calls[-1]))
        self.assertEqual(checked, ["k", "k"])
        self.assertEqual(len(ran), 3)
        self.assertNotIn("leaseId", str(ran))

    def test_evidence_is_scoped_to_verified_principal_and_one_project(self):
        for provider in ("wetask","outlook"):
            os.environ["TEAMOPS_BRIDGE_PROVIDER"] = provider
            client = Adapter(tenant="local", provider=provider)
            path = PREFIX + provider + "/evidence/"
            extra = {"projectKey":"研发-4"} if provider == "wetask" else {}
            claim = dict(leaseId="lease", employeeId="E2", keyword="年度 2027_投产.X-4", **extra)
            self.replies.append((200, {}))
            self.assertFalse(client.evidence_once(self.fail))
            for state in ("READY","EMPTY","DENIED"):
                result = dict(state=state,verifiedEmployeeId="E2",**extra)
                if state == "READY":
                    result["excerpt"] = "摘录\n\t" + "😀"*1498
                self.replies.extend([(200,claim),(200,{"accepted":True})])
                reads = []
                self.assertTrue(client.evidence_once(lambda q: reads.append(dict(q)) or result))
                self.assertEqual(reads,[dict(employeeId="E2",keyword=claim["keyword"],**extra)])
                self.assertEqual(self.calls[-2:],[
                    ("POST",path+"claim",{}), ("POST",path+"receipt",dict(result,leaseId="lease"))])

    def test_evidence_rejects_wrong_scope_and_unsafe_parameters_before_read(self):
        claim = dict(leaseId="lease",employeeId="E2",keyword="需求",projectKey="p1")
        bridge = Bridge()
        invalid = [dict(claim,keyword=k) for k in ("A","a"*65,"ab\n","[*]","https://x","x\u200by","a%b"," a "," xz","...")]
        invalid += [dict(claim,url="https://invalid"),dict(claim,employeeId=""),
                    dict(claim,projectKey=""),dict(claim,projectKey="https://invalid"),dict(claim,token="internal"),
                    {k:v for k,v in claim.items() if k!="projectKey"}]
        for job in invalid:
            self.replies.extend([(200,job),(200,{"accepted":True})])
            calls = []
            self.assertTrue(bridge.evidence_once(calls.append))
            self.assertFalse(calls)
            self.assertEqual(self.calls[-1][2], {"leaseId":"lease","state":"FAILED"})
        os.environ["TEAMOPS_BRIDGE_PROVIDER"] = "outlook"
        self.replies.extend([(200,claim),(200,{"accepted":True})])
        calls = []
        self.assertTrue(Bridge().evidence_once(calls.append))
        self.assertFalse(calls)
        self.assertEqual(self.calls[-1][2], {"leaseId":"lease","state":"FAILED"})

    def test_evidence_never_forwards_unverified_content_or_provider_failures(self):
        adapter = Adapter(tenant="local", provider="wetask")
        claim = dict(leaseId="lease",employeeId="E2",keyword="需求",projectKey="p1")
        result = dict(verifiedEmployeeId="E2",state="READY",excerpt="private",projectKey="p1")
        def broken(query):
            raise RuntimeError("private")
        for read in (broken,*(lambda q,error=error: dict(result,**error) for error in (
                dict(verifiedEmployeeId="E3"),dict(projectKey="p2"),dict(state="EMPTY"),dict(state="DENIED"),
                dict(state="FAILED"),dict(excerpt=""),dict(excerpt="x"*3001),dict(excerpt="😀"*1501),
                dict(excerpt="ab\x00c"),dict(excerpt="ab\u200bc"),dict(raw="extra")))):
            self.replies.extend([(200,claim),(200,{"accepted":True})])
            self.assertTrue(adapter.evidence_once(read))
            self.assertEqual(self.calls[-1][2], {"leaseId":"lease","state":"FAILED"})
        self.replies.extend([(200,claim),(200,{"accepted":False})])
        with self.assertRaises(BridgeError):
            adapter.evidence_once(broken)

    def test_evidence_validates_handlers_and_provider_before_claim(self):
        async def asynchronous(query): pass
        for handler in (asynchronous,lambda:None,lambda a,b:None,None):
            with self.assertRaises(BridgeError):
                Bridge().evidence_once(handler)
        os.environ["TEAMOPS_BRIDGE_PROVIDER"] = "welink"
        with self.assertRaises(BridgeError):
            Bridge().evidence_once(self.fail)
        self.assertFalse(self.calls)
        self.assertEqual({k for k,v in contract()["providers"].items() if "evidence_once" in v["methods"]},
                         {"outlook","wetask"})

    @staticmethod
    def files_job():
        prefix = "application/vnd.openxmlformats-officedocument."
        files = []
        payloads = []
        for index, (suffix, mime) in enumerate((("xlsx", prefix+"spreadsheetml.sheet"),
                                                ("pptx", prefix+"presentationml.presentation"),
                                                ("pdf", "application/pdf"),
                                                ("docx", prefix+"wordprocessingml.document"))):
            data = secrets.token_bytes((384 * 1024 if index == 0 else 0) + 17)
            files.append(dict(name="核验."+suffix, mediaType=mime, size=len(data), sha256=sha256(data).hexdigest()))
            payloads.append(data)
        return dict(ACTION, action="SUBMIT", attachments=files, note="确认全量提交",
                    attachmentSha256=[meta["sha256"] for meta in files]), payloads

    def enqueue_files(self, job, payloads, outcome="SENT"):
        self.replies.append((200, job))
        for index, data in enumerate(payloads):
            for offset in range(0, len(data), 384*1024):
                content = b64encode(data[offset:offset+384*1024]).decode()
                self.replies.append((200, dict(fileIndex=index, offset=offset, content=content)))
        self.replies.append((200, {"state":outcome}))

    def test_team_files_have_a_separate_queue_and_reconcile_only_by_key(self):
        job, payloads = self.files_job()
        adapter = Adapter(tenant="local", provider="wetask")
        job.pop("note")
        # Team submissions may contain distinct reviewed documents of the same type.
        job["attachments"][1].update(name="other.pdf",mediaType="application/pdf")
        job["attachments"][0].update(name="first.pdf",mediaType="application/pdf")
        for count in [4, 1]:
            group = dict(job, attachments=job["attachments"][:count], attachmentSha256=job["attachmentSha256"][:count])
            self.enqueue_files(group, payloads[:count])
            writes = []
            receipt = dict(SENT, attachmentSha256=group["attachmentSha256"])
            self.assertTrue(adapter.workspace_files_once(lambda cmd: writes.append(cmd) or receipt, self.fail))
            self.assertEqual([f["data"] for f in writes[0]["attachments"]],payloads[:count])
            self.assertTrue(all("/workspace/files-" in call[1] for call in self.calls))
            self.assertEqual(self.calls[-1][2]["attachmentSha256"],group["attachmentSha256"])
            review = dict(group, verifyOnly=True)
            del review["attachments"]
            self.enqueue_files(review, [])
            self.assertTrue(adapter.workspace_files_once(self.fail,lambda key: receipt if key==group["idempotencyKey"] else self.fail()))
        self.enqueue_files(job,payloads,"UNCERTAIN")
        self.assertTrue(adapter.workspace_files_once(lambda _: SENT,self.fail))
        self.assertEqual(self.calls[-1][2]["outcome"],"UNCERTAIN")

    def test_todo_files_only_one_callback_after_all_four_files_are_verified(self):
        job, payloads = self.files_job()
        adapter = Adapter(tenant="local", provider="wetask")
        self.enqueue_files(job, payloads)
        writes = []
        receipt = dict(SENT, attachmentSha256=job["attachmentSha256"])
        self.assertTrue(adapter.todo_files_once(lambda cmd: writes.append(cmd) or receipt, self.fail))
        self.assertEqual(len(writes), 1)
        self.assertEqual(writes[0]["idempotencyKey"], job["idempotencyKey"])
        self.assertEqual(writes[0]["attachments"],
                         [dict(meta,data=data) for meta,data in zip(job["attachments"], payloads)])
        self.assertFalse({"leaseId","verifyOnly","attachment","attachmentSha256"}.intersection(writes[0]))
        self.assertEqual(self.calls[0], ("POST", ACTION_PATH+"files-claim", {}))
        self.assertEqual(self.calls[1:-1], [
            ("POST", ACTION_PATH+"files-read", dict(leaseId=job["leaseId"],fileIndex=index,offset=offset))
            for index, data in enumerate(payloads) for offset in range(0, len(data), 384*1024)])
        self.assertEqual(self.calls[-1], ("POST", ACTION_PATH+"files-receipt", dict(receipt, leaseId=job["leaseId"])))

    def test_todo_files_refuses_invalid_manifest_and_last_file_corruption_without_writing(self):
        job, payloads = self.files_job()
        files = job["attachments"]
        adapter = Adapter(tenant="local", provider="wetask")
        writes = []
        for bad in (dict(job, attachments=files[:-1]),dict(job, attachment=files[0]),
                    dict(job, action="CLAIM"),dict(job, attachments=files[::-1]),
                    dict(job, attachments=[dict(meta,size=20*1024*1024) for meta in files]),
                    dict(job, attachments=[dict(meta,name="x.docx",mediaType=files[-1]["mediaType"]) for meta in files]),
                    dict(job, attachmentSha256=job["attachmentSha256"]+["f"*64])):
            self.enqueue_files(bad, [], "FAILED")
            self.assertTrue(adapter.todo_files_once(writes.append,writes.append))
            self.assertEqual(self.calls[-1][2], dict(leaseId=job["leaseId"],outcome="FAILED"))
        self.enqueue_files(job,payloads[:-1]+[b"X"*len(payloads[-1])],"FAILED")
        self.assertTrue(adapter.todo_files_once(writes.append,writes.append))
        self.assertEqual(self.calls[-1][2], dict(leaseId=job["leaseId"],outcome="FAILED"))
        self.assertFalse(writes)

    def test_todo_files_requires_actual_attachment_hashes_on_write_and_lookup(self):
        job, payloads = self.files_job()
        hashes = job["attachmentSha256"]
        adapter = Adapter(tenant="local", provider="wetask")
        self.enqueue_files(job, payloads, "UNCERTAIN")
        writes, lookups = [], []
        adapter.todo_files_once(lambda cmd: writes.append(cmd) or SENT, self.fail)
        self.assertEqual(self.calls[-1][2], dict(leaseId=job["leaseId"],outcome="UNCERTAIN"))
        check = dict(ACTION, action="SUBMIT", verifyOnly=True, attachmentSha256=hashes)
        for found in (hashes[1:],hashes[::-1],hashes):
            state = "SENT" if found == hashes else "UNCERTAIN"
            self.enqueue_files(check, [], state)
            self.assertTrue(adapter.todo_files_once(writes.append,lambda key: lookups.append(key)
                                                    or dict(SENT, attachmentSha256=found)))
            self.assertEqual(self.calls[-1][2]["outcome"], state)
        self.assertEqual(len(writes),1)
        self.assertEqual(lookups,[job["idempotencyKey"]]*3)
        self.assertEqual(self.calls[-1][2]["attachmentSha256"],hashes)

    def test_todo_files_validates_provider_handlers_and_never_downgrades_to_single(self):
        adapter = Adapter(tenant="local", provider="wetask")
        for invalid in (None,lambda:None,lambda x,y:None):
            with self.assertRaises(BridgeError):
                adapter.todo_files_once(invalid,self.fail)
        self.assertFalse(self.calls)
        self.replies.append((200,{}))
        self.assertFalse(adapter.todo_files_once(self.fail,self.fail))
        job, _ = self.files_job()
        self.enqueue_files(job,[],"UNCERTAIN")
        calls = []
        self.assertTrue(adapter.todo_action_once(calls.append,calls.append))
        self.assertFalse(calls)
        self.assertEqual(self.calls[-1][2]["outcome"],"UNCERTAIN")
        self.assertEqual({p for p,v in contract()["providers"].items() if "todo_files_once" in v["methods"]},{"wetask"})
        os.environ["TEAMOPS_BRIDGE_PROVIDER"] = "welink"
        with self.assertRaises(BridgeError):
            Adapter(tenant="local",provider="welink").todo_files_once(self.fail,self.fail)

    def test_todo_action_prevalidates_callbacks_provider_and_lease(self):
        async def unsupported(_):
            return SENT

        delegated = []
        adapter = Adapter(tenant="local", provider="wetask")
        for bad in (None, lambda: None, lambda a, b: None, unsupported):
            for args in ((bad, delegated.append), (delegated.append, bad)):
                with self.assertRaises(BridgeError):
                    adapter.todo_action_once(*args)
        for service in ("welink", "outlook"):
            os.environ["TEAMOPS_BRIDGE_PROVIDER"] = service
            with self.assertRaises(BridgeError):
                Adapter(tenant="local", provider=service).todo_action_once(delegated.append, delegated.append)
        self.assertFalse(self.calls)
        self.replies.extend([(200, {}), (200, dict(ACTION, leaseId=""))])
        self.assertFalse(adapter.todo_action_once(delegated.append, delegated.append))
        with self.assertRaises(BridgeError):
            adapter.todo_action_once(delegated.append, delegated.append)
        self.assertFalse(delegated)
        self.assertEqual(self.calls, [("POST", ACTION_PATH + "claim", {})] * 2)

    def test_todo_action_scopes_callback_and_receipt_for_every_action(self):
        adapter = Adapter(tenant="local", provider="wetask")
        writes, reads = [], []
        for change in ({}, dict(action="BLOCK", note="请协调\n资源"), dict(action="RESUME"),
                       dict(action="PROGRESS", progress=0), dict(action="PROGRESS", progress=100, note="待验收"),
                       dict(action="SUBMIT", note="最终成果\n\t" + "文" * 3994)):
            job = dict(ACTION, **change)
            self.replies.extend([(200, job), (200, {"state": "SENT"})])
            self.assertTrue(adapter.todo_action_once(
                lambda cmd: writes.append(cmd) or dict(SENT, raw=self.server.token), reads.append))
            self.assertEqual(writes[-1], {k: v for k, v in job.items() if k not in ("leaseId", "verifyOnly")})
            self.assertEqual(self.calls[-1], ("POST", ACTION_PATH + "receipt", dict(SENT, leaseId=job["leaseId"])))
        self.assertFalse(reads)
        self.assertNotIn(self.server.token, repr(self.calls))

    def test_todo_action_verifies_attachment_chunks_before_dispatch(self):
        adapter = Adapter(tenant="local", provider="wetask")
        content = secrets.token_bytes(384 * 1024 + 17)
        attachment = dict(name="核对.docx", size=len(content), sha256=sha256(content).hexdigest(),
                          mediaType="application/vnd.openxmlformats-officedocument.wordprocessingml.document")
        job = dict(ACTION, action="SUBMIT", attachment=attachment)
        writes = []
        requests = []
        self.replies.append((200, job))
        for offset in (0, 384 * 1024):
            part = b64encode(content[offset:offset+384*1024]).decode()
            self.replies.append((200, dict(offset=offset, content=part)))
            requests.append(("POST", ACTION_PATH + "file", dict(leaseId=job["leaseId"], offset=offset)))
        self.replies.append((200, {"state": "SENT"}))
        self.assertTrue(adapter.todo_action_once(lambda cmd: writes.append(cmd) or SENT, self.fail))
        self.assertEqual(self.calls[1:-1], requests)
        self.assertEqual(len(writes), 1)
        self.assertEqual(writes[0]["attachment"], dict(attachment, data=content))
        self.assertEqual(self.calls[-1][2], dict(SENT, leaseId=job["leaseId"]))

    def test_todo_action_requires_xlsx_name_and_sheet_content_type_to_match(self):
        adapter = Adapter(tenant="local", provider="wetask")
        content = secrets.token_bytes(5000)
        attachment = dict(name="汇总.xlsx", size=len(content), sha256=sha256(content).hexdigest(),
                          mediaType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")
        job = dict(ACTION, action="SUBMIT", attachment=attachment)
        writes = []
        self.replies.extend([(200,job),(200,dict(offset=0, content=b64encode(content).decode())),(200,{"state":"SENT"})])
        self.assertTrue(adapter.todo_action_once(lambda cmd:writes.append(cmd) or SENT, self.fail))
        self.assertEqual(writes[0]["attachment"],dict(attachment,data=content))
        for invalid in (dict(name="汇总.xlsm"),dict(mediaType="text/csv")):
            self.replies.extend([(200,dict(job,attachment=dict(attachment,**invalid))),(200,{"state":"UNCERTAIN"})])
            self.assertTrue(adapter.todo_action_once(self.fail,self.fail))
            self.assertEqual(self.calls[-1][2],dict(leaseId=job["leaseId"],outcome="UNCERTAIN"))

    def test_todo_action_refuses_invalid_attachment_before_executing(self):
        adapter = Adapter(tenant="local", provider="wetask")
        meta = dict(name="核对.csv", mediaType="text/csv; charset=UTF-8", size=2, sha256=sha256(b"ab").hexdigest())
        job = dict(ACTION, action="SUBMIT", attachment=meta)
        ran = []
        for invalid in (dict(name="../file.csv"), dict(name="path\\file.csv"), dict(name="a.exe"),
                        dict(name="a\n.csv"), dict(mediaType="text/html"), dict(size=0),
                        dict(size=20 * 1024 * 1024 + 1), dict(sha256="bad"), dict(url="other-site")):
            self.replies.extend([(200, dict(job, attachment=dict(meta, **invalid))), (200, {"state": "UNCERTAIN"})])
            self.assertTrue(adapter.todo_action_once(ran.append, ran.append))
            self.assertEqual(self.calls[-2][1], ACTION_PATH + "claim")
        bad_chunk = b64encode(b"x" * (384 * 1024 + 1)).decode()
        for page in (dict(offset=1, content="YWI="), dict(offset=False, content="YWI="), dict(offset=0, content=""),
                     dict(offset=0, content="bad!"), dict(offset=0, content="YWJj"), dict(offset=0, content="YWE="),
                     dict(offset=0, content=bad_chunk), dict(offset=0, content="YWI=", command="untrusted")):
            self.replies.extend([(200, job), (200, page), (200, {"state": "UNCERTAIN"})])
            self.assertTrue(adapter.todo_action_once(ran.append, ran.append))
            self.assertEqual(self.calls[-2][1], ACTION_PATH + "file")
            self.assertEqual(self.calls[-1][2], dict(leaseId=job["leaseId"], outcome="UNCERTAIN"))
        self.assertFalse(ran)

    def test_todo_action_reconciliation_never_fetches_private_bytes_or_replays(self):
        adapter = Adapter(tenant="local", provider="wetask")
        keys, ran = [], []
        for changes in ({}, dict(attachment={"name": "not-for-lookup"}), dict(action="BLOCK"),
                        dict(action="PROGRESS")):
            job = dict(dict(ACTION, verifyOnly=True, action="SUBMIT"), **changes)
            self.replies.extend([(200, job), (200, {"state": "SENT"})])
            self.assertTrue(adapter.todo_action_once(ran.append, lambda key: keys.append(key) or SENT))
            self.assertEqual(self.calls[-1][2], dict(SENT, leaseId=job["leaseId"]))
        self.assertEqual(keys, [ACTION["idempotencyKey"]] * 4)
        self.assertEqual(len(self.calls), 8)
        self.assertFalse(ran)

    def test_todo_action_rejects_invalid_commands_before_dispatch(self):
        adapter = Adapter(tenant="local", provider="wetask")
        ran = []
        for fields in (dict(verifyOnly=1), dict(verifyOnly=None), dict(projectKey=""), dict(employeeId="a b"),
                       dict(externalId="...!"), dict(idempotencyKey=""), dict(expectedVersion=True),
                       dict(expectedVersion=2**53), dict(expectedVersion=0), dict(action="DELETE"), dict(action="BLOCK"),
                       dict(action="BLOCK", note=" "), dict(action="SUBMIT"), dict(action="PROGRESS"),
                       dict(action="PROGRESS", progress=True), dict(action="PROGRESS", progress=101),
                       dict(progress=0), dict(note="x\0"), dict(note="x"*4001),
                       dict(attachment={}), dict(token=self.server.token)):
            self.replies.extend([(200, dict(ACTION, **fields)), (200, {"state": "UNCERTAIN"})])
            self.assertTrue(adapter.todo_action_once(ran.append, ran.append))
            self.assertEqual(self.calls[-1][2], dict(leaseId=ACTION["leaseId"], outcome="UNCERTAIN"))
        self.assertFalse(ran)
        self.assertNotIn(self.server.token, repr(self.calls))

    def test_todo_action_checks_actual_identity_target_and_strict_revision(self):
        adapter = Adapter(tenant="local", provider="wetask")

        def send(command):
            command.update(employeeId="other", expectedVersion=1, projectKey="other", externalId="other")
            if response is None:
                raise RuntimeError(self.server.token)
            return response

        for response in (None, {}, {"outcome": "SENT"}, dict(SENT, outcome="OK"), dict(SENT, remoteVersion=5),
                         dict(SENT, remoteVersion=True), dict(SENT, remoteVersion=2**53),
                         dict(SENT, verifiedEmployeeId="other"), dict(SENT, projectKey="other"),
                         dict(SENT, externalId="other")):
            for check in (False, True):
                self.replies.extend([(200, dict(ACTION, verifyOnly=check)), (200, {"state": "UNCERTAIN"})])
                self.assertTrue(adapter.todo_action_once(send, lambda _: response))
                self.assertEqual(self.calls[-1][2], dict(leaseId=ACTION["leaseId"], outcome="UNCERTAIN"))
        for state in ("FAILED", "CONFLICT", "REVOKED", "UNCERTAIN"):
            response = dict(outcome=state, error=self.server.token)
            self.replies.extend([(200, ACTION), (200, {"state": state})])
            self.assertTrue(adapter.todo_action_once(send, self.fail))
            self.assertEqual(self.calls[-1][2], dict(leaseId=ACTION["leaseId"], outcome=state))
        self.assertNotIn(self.server.token, repr(self.calls))

    def test_todo_action_lost_receipt_never_reinvokes_write(self):
        adapter = Adapter(tenant="local", provider="wetask")
        for failure in ((0, {}), (200, {"state": "FAILED"}), (403, {})):
            self.replies.extend([(200, ACTION), failure])
            writes = []
            with self.assertRaises(BridgeError):
                adapter.todo_action_once(lambda cmd: writes.append(cmd) or SENT, self.fail)
            self.assertEqual(len(writes), 1)
            self.assertEqual(self.calls[-1][2], dict(SENT, leaseId=ACTION["leaseId"]))
            self.assertFalse(self.replies)

    def test_only_personal_projects_cross_the_bridge(self):
        adapter = Adapter(tenant="local", provider="wetask")
        good = {"key": "P", "name": "项目", "url": "private"}
        for answer, state in ((("E1", [good]), "READY"), (("E2", [good]), "MISMATCH"),
                              (("E1", [good, good]), "UNAVAILABLE"), (None, "LOGIN_REQUIRED"),
                              (("E1", []), "READY"), (("E1", [{"key": str(i), "name": "标题"} for i in range(501)]), "PARTIAL")):
            self.replies.extend([(200, dict(leaseId="lease", employeeId="E1")), (200, {"accepted": True})])
            self.assertTrue(adapter.list_projects_once(lambda _: answer))
            method, path, body = self.calls[-1]
            self.assertEqual((method,path,body["state"]), ("POST", PREFIX+"wetask/projects/receipt",state))
            self.assertNotIn("private", str(body))
            self.assertNotIn("E2", str(body))
            self.assertEqual(len(body["items"]), min(500,len(answer[1])) if state in ("READY","PARTIAL") else 0)
        self.replies.append((200, {}))
        self.assertFalse(adapter.list_projects_once(lambda _: None))

    def test_todos_stream_all_pages_deduplicate_per_project_and_filter_fields(self):
        adapter = Adapter(tenant="local", provider="wetask")
        lookups, checkpoints = [], []
        expected = [dict(TODO, externalId=f"WT-{i}", progress=i % 101) for i in range(501)]
        expected.append(dict(TODO, projectKey="另一个项目", dueAt="2026-05-13T08:00:00Z"))

        def upstream():
            for i, row in enumerate(expected):
                if i and i % 100 == 0:
                    checkpoints.append(len(self.calls))
                    yield dict(TODO, title="重复条目")
                yield dict(row, token=self.server.token, url="private", leaseId="other", raw={"secret": True})

        def lookup(employee):
            lookups.append(employee)
            return "E001", upstream()

        self.replies.append((200, TODO_CLAIM))
        self.replies.extend([(200, {"accepted": True})] * 6)
        self.assertTrue(adapter.list_todos_once(lookup))
        self.assertEqual(lookups, ["E001"])
        self.assertEqual(checkpoints, [2, 3, 4, 5, 6])
        self.assertEqual(self.calls[0], ("POST", PREFIX + "wetask/todos/claim", {}))
        self.assertEqual(len(self.calls), 7)
        for page, call in enumerate(self.calls[1:], 1):
            body = dict(leaseId="personal-lease", verifiedEmployeeId="E001", page=page,
                        items=expected[(page-1)*100:page*100], state="READY" if page == 6 else "PAGE")
            self.assertEqual(call, ("POST", PREFIX + "wetask/todos/receipt", body))

    def test_todos_finish_empty_and_exact_page_reads_and_accept_field_limits(self):
        bridge = Bridge.from_env()
        row = dict(TODO, externalId="A_:.@/-" + "9" * 153, title="🚀" * 120, status="好" * 64,
                   projectName="项" * 160, projectKey="目" * 256, priority="高" * 32,
                   progress=100, dueAt="2028-02-29T13:30:00.123+08:00")
        sparse = dict(TODO, title="核验　审批", projectName="", priority="")
        for rows in ([], [row], [sparse], [dict(TODO, externalId=str(i)) for i in range(100)]):
            self.replies.append((200, TODO_CLAIM))
            pages = 1 + len(rows) // 100
            self.replies.extend([(200, {"accepted": True})] * pages)
            self.assertTrue(bridge.list_todos_once(lambda _: ("E001", rows)))
            self.assertEqual(self.calls[-1][2], dict(leaseId="personal-lease", verifiedEmployeeId="E001",
                                                      state="READY", page=pages, items=rows[(pages-1)*100:]))

    def test_todos_supply_seconds_for_java_instant_without_losing_nanoseconds(self):
        self.replies.extend([(200, TODO_CLAIM), (200, {"accepted": True})])
        rows = [dict(TODO, externalId=str(i), dueAt=due) for i, due in enumerate(
            ("2028-02-29T13:30+08:00", "2028-02-29T13:30Z", "2028-02-29T13:30:00.123456789Z"))]
        self.assertTrue(Bridge.from_env().list_todos_once(lambda _: ("E001", rows)))
        self.assertEqual([item["dueAt"] for item in self.calls[-1][2]["items"]],
                         ["2028-02-29T13:30:00+08:00", "2028-02-29T13:30:00Z", "2028-02-29T13:30:00.123456789Z"])

    def test_todos_allow_bounded_multiline_descriptions_and_split_oversized_utf8_pages(self):
        bridge = Bridge.from_env()
        rows = [dict(TODO, externalId=str(i), version=2**53-1, description="甲\r\n\t" + "新" * 3996,
                     actions=["CLAIM", "PROGRESS", "BLOCK", "RESUME", "SUBMIT"]) for i in range(100)]
        self.replies.extend([(200, TODO_CLAIM), (200, {"accepted": True}), (200, {"accepted": True})])
        self.assertTrue(bridge.list_todos_once(lambda _: ("E001", iter(rows))))
        first, last = (call[2] for call in self.calls[1:])
        self.assertEqual((first["state"], last["state"]), ("PAGE", "READY"))
        self.assertEqual(first["items"] + last["items"], rows)
        for body in (first, last):
            self.assertLess(len(json.dumps(body, ensure_ascii=False).encode()), 1024 * 1024)

    def test_todos_reject_unversioned_grants_and_inconsistent_snapshots(self):
        bridge = Bridge.from_env()
        good = dict(TODO, version=2, actions=["PROGRESS"])
        for changes in (dict(version=None), dict(actions=["PROGRESS", "PROGRESS"]), dict(actions=["DELETE"]),
                        dict(actions="PROGRESS"), dict(actions=[{}])):
            self.replies.extend([(200, TODO_CLAIM), (200, {"accepted": True})])
            self.assertTrue(bridge.list_todos_once(lambda _: ("E001", [dict(good, **changes)])))
            self.assertEqual(self.calls[-1][2]["state"], "UNAVAILABLE")
        for duplicate in (dict(good, version=3), dict(good, actions=[])):
            self.replies.extend([(200, TODO_CLAIM), (200, {"accepted": True})])
            self.assertTrue(bridge.list_todos_once(lambda _: ("E001", [good, duplicate])))
            self.assertEqual(self.calls[-1][2]["state"], "UNAVAILABLE")
        rows = [dict(TODO, actions=[]), dict(TODO, externalId="WT-2", version=1)]
        self.replies.extend([(200, TODO_CLAIM), (200, {"accepted": True})])
        self.assertTrue(bridge.list_todos_once(lambda _: ("E001", rows)))
        self.assertEqual(self.calls[-1][2]["items"], rows)

    def test_todos_login_mismatch_and_upstream_errors_do_not_disclose_identity_or_auth(self):
        adapter = Adapter(tenant="local", provider="wetask")
        consumed = []

        def fail(employee):
            raise RuntimeError(self.server.token)

        def denied():
            consumed.append(True)
            yield TODO

        for lookup, state in ((lambda _: None, "LOGIN_REQUIRED"), (fail, "UNAVAILABLE"),
                              (lambda _: ("other", denied()), "MISMATCH"),
                              (lambda _: ("", []), "UNAVAILABLE"), (lambda _: ("E001", {}), "UNAVAILABLE"),
                              (lambda _: ("E001", ""), "UNAVAILABLE"), (lambda _: ("E001", None), "UNAVAILABLE")):
            self.replies.extend([(200, TODO_CLAIM), (200, {"accepted": True})])
            self.assertTrue(adapter.list_todos_once(lookup))
            self.assertEqual(self.calls[-1][2], dict(leaseId="personal-lease", state=state, page=1, items=[]))
        self.assertFalse(consumed)

    def test_todos_abort_staged_and_pending_rows_on_late_error_or_foreign_duplicate(self):
        bridge = Bridge.from_env()

        def upstream():
            for i in range(101):
                yield dict(TODO, externalId=f"WT-{i}")
            if foreign:
                yield dict(TODO, employeeId="Other", token=self.server.token)
            else:
                raise TimeoutError(self.server.token)

        for foreign in (False, True):
            self.replies.extend([(200, TODO_CLAIM), (200, {"accepted": True}), (200, {"accepted": True})])
            self.assertTrue(bridge.list_todos_once(lambda _: ("E001", upstream())))
            self.assertEqual(self.calls[-2][2]["state"], "PAGE")
            self.assertEqual(self.calls[-1][2], dict(leaseId="personal-lease", page=2, items=[],
                                                      state="MISMATCH" if foreign else "UNAVAILABLE"))
        self.assertNotIn(self.server.token, repr(self.calls))
        self.assertNotIn("Other", repr(self.calls))
        self.assertNotIn("READY", repr(self.calls))

    def test_todos_do_not_turn_malformed_rows_into_successful_reads(self):
        bridge = Bridge.from_env()
        for field, values in (
            ("employeeId", [None, ""]), ("externalId", ["!", "a" * 161, "含空 格"]),
            ("projectKey", ["", "a b", "a\u3000b", "a" * 257]), ("projectName", ["a" * 161]),
            ("title", [" ", "a\n", "a\u200b", "🚀" * 121, "\ud800"]), ("status", ["", "a" * 65]),
            ("priority", ["a" * 33]), ("progress", [-1, 101, 2.5, True, "0"]),
            ("description", ["a" * 4001, "a\0b", "🚀" * 2001, 7]),
            ("version", [0, -1, 2**53, 1.5, True, "1"]),
            ("dueAt", ["2026-02-29T12:00:00Z", "2026-01-01T01:00:00", "2026-01-01T01:00:00+08:99"]),
        ):
            for value in values:
                with self.subTest(field=field, value=value):
                    self.replies.extend([(200, TODO_CLAIM), (200, {"accepted": True})])
                    row = {**TODO, field: value}
                    self.assertTrue(bridge.list_todos_once(lambda _: ("E001", [row])))
                    self.assertEqual(self.calls[-1][2], dict(leaseId="personal-lease", page=1,
                                                              items=[], state="UNAVAILABLE"))

    def test_todos_prevalidate_callback_and_provider_and_stop_at_rejected_ack(self):
        async def asynchronous(employee):
            return None

        def generator(employee):
            yield TODO

        bridge = Bridge.from_env()
        for lookup in (None, lambda: None, lambda a, b: None, asynchronous, generator):
            with self.assertRaises(BridgeError):
                bridge.list_todos_once(lookup)
        for provider in ("outlook", "welink"):
            os.environ["TEAMOPS_BRIDGE_PROVIDER"] = provider
            with self.assertRaises(BridgeError):
                Adapter(tenant="local", provider=provider).list_todos_once(lambda _: None)
        self.assertFalse(self.calls)
        invoked = []
        self.replies.append((200, {}))
        self.assertFalse(bridge.list_todos_once(invoked.append))
        self.replies.append((200, {"leaseId": "lease"}))
        with self.assertRaises(BridgeError):
            bridge.list_todos_once(invoked.append)
        self.assertFalse(invoked)
        rows = (dict(TODO, externalId=str(i)) for i in range(101))
        self.replies.extend([(200, TODO_CLAIM), (200, {"accepted": False})])
        with self.assertRaises(BridgeError):
            bridge.list_todos_once(lambda _: ("E001", rows))
        self.assertEqual(next(rows)["externalId"], "100")
        self.assertEqual(len(self.calls), 4)
        self.assertEqual(self.calls[-1][2]["state"], "PAGE")

    def test_site_identity_and_todo_reader_never_calls_team_routes(self):
        os.environ["TEAMOPS_BRIDGE_TENANT"] = "personal"
        adapter = Adapter(tenant="personal", provider="wetask")
        self.replies.extend([(200, {"ready": True, "provider": "wetask"}),
                             (200, TODO_CLAIM), (200, {"accepted": True}),
                             (200, TODO_CLAIM), (200, {"accepted": True})])
        self.assertTrue(adapter.ready()["ready"])
        self.assertTrue(adapter.check_account_once(lambda _: "E001"))
        self.assertTrue(adapter.list_todos_once(lambda _: ("E001", [TODO])))
        self.assertEqual([call[1] for call in self.calls], ["/internal/teamops/personal/wetask/" + route
                         for route in ("ready", "account/claim", "account/receipt", "todos/claim", "todos/receipt")])
        for forbidden in (lambda: adapter.list_projects_once(lambda _: None),
                          lambda: adapter.todo_action_once(lambda _: SENT, lambda _: None),
                          lambda: adapter.workspace_once(lambda _: SENT, lambda _: None),
                          lambda: adapter.agent_once(lambda _: "E001", lambda _: {})):
            with self.assertRaises(BridgeError):
                forbidden()
        for provider in ("outlook", "welink"):
            os.environ["TEAMOPS_BRIDGE_PROVIDER"] = provider
            with self.assertRaises(BridgeError):
                Adapter(tenant="personal", provider=provider)
        self.assertEqual(len(self.calls), 5)

    def test_personal_account_checks_are_read_only_and_redacted(self):
        adapter = Adapter(tenant="local", provider="wetask")
        def fail(_):
            raise RuntimeError("confidential detail")
        for lookup, state in ((lambda _: "E001", "CONNECTED"), (lambda _: None, "LOGIN_REQUIRED"),
                              (lambda _: "other", "MISMATCH"), (fail, "UNAVAILABLE")):
            self.replies.extend([(200, dict(leaseId="lease", employeeId="E001")), (200, {"accepted": True})])
            self.assertTrue(adapter.check_account_once(lookup))
            receipt = dict(leaseId="lease", state=state)
            if state == "CONNECTED":
                receipt["verifiedEmployeeId"] = "E001"
            self.assertEqual(self.calls[-2:], [("POST", PREFIX + "wetask/account/claim", {}),
                                                 ("POST", PREFIX + "wetask/account/receipt", receipt)])
        self.replies.append((200, {}))
        self.assertFalse(adapter.check_account_once(fail))
        self.assertNotIn("confidential detail", str(self.calls))

    def test_resume_rechecks_the_same_employee_and_never_accepts_the_resume_result_as_identity(self):
        for tenant in ("personal", "local"):
            os.environ["TEAMOPS_BRIDGE_TENANT"] = tenant
            adapter = Adapter(tenant=tenant, provider="wetask")
            path = f"/internal/teamops/{tenant}/wetask/account/"
            for initial, resume_result, second, state, sequence in (
                ("E001", False, None, "CONNECTED", "V"),
                ("other", True, "E001", "MISMATCH", "V"),
                ("", True, "E001", "UNAVAILABLE", "V"),
                (False, True, "E001", "UNAVAILABLE", "V"),
                (ValueError("private"), True, "E001", "UNAVAILABLE", "V"),
                (None, False, "E001", "LOGIN_REQUIRED", "VR"),
                (None, 1, "E001", "UNAVAILABLE", "VR"),
                (None, None, "E001", "UNAVAILABLE", "VR"),
                (None, "private", "E001", "UNAVAILABLE", "VR"),
                (None, ValueError("private"), "E001", "UNAVAILABLE", "VR"),
                (None, True, None, "LOGIN_REQUIRED", "VRV"),
                (None, True, "other", "MISMATCH", "VRV"),
                (None, True, ValueError("private"), "UNAVAILABLE", "VRV"),
                (None, True, {"token": "private"}, "UNAVAILABLE", "VRV"),
                (None, True, "E001", "CONNECTED", "VRV"),
            ):
                with self.subTest(tenant=tenant, state=state, sequence=sequence):
                    steps = []
                    identities = iter((initial, second))

                    def verify(employee):
                        steps.append(("V", employee))
                        value = next(identities)
                        if isinstance(value, Exception):
                            raise value
                        return value

                    def resume(employee):
                        steps.append(("R", employee))
                        if isinstance(resume_result, Exception):
                            raise resume_result
                        return resume_result

                    self.replies.extend([(200, TODO_CLAIM), (200, {"accepted": True})])
                    self.assertTrue(adapter.check_account_once(verify, resume_session=resume))
                    self.assertEqual(steps, [(op, "E001") for op in sequence])
                    expected = dict(leaseId=TODO_CLAIM["leaseId"], state=state)
                    if state == "CONNECTED":
                        expected["verifiedEmployeeId"] = "E001"
                    self.assertEqual(self.calls[-2:], [("POST", path + "claim", {}),
                                                      ("POST", path + "receipt", expected)])
        self.assertNotIn("private", str(self.calls))
        self.assertNotIn("other", str(self.calls))

    def test_resume_is_opt_in_synchronous_and_only_runs_with_a_claim(self):
        adapter = Adapter(tenant="local", provider="wetask")
        invoked = []

        async def deferred(employee):
            invoked.append(employee)
            return True

        def generator(employee):
            yield employee

        for invalid in (deferred, generator, lambda: True, 1):
            with self.assertRaises(BridgeError):
                adapter.check_account_once(invoked.append, resume_session=invalid)
            with self.assertRaises(BridgeError):
                adapter.check_account_once(invalid, resume_session=invoked.append)
        with self.assertRaises(TypeError):
            adapter.check_account_once(invoked.append, invoked.append)
        self.assertEqual(self.calls, [])
        self.replies.append((200, {}))
        self.assertFalse(adapter.check_account_once(invoked.append, resume_session=invoked.append))
        for verify, resume in ((lambda e: deferred(e), invoked.append),
                               (lambda _: None, lambda e: deferred(e)),
                               (lambda _: None, lambda _: (i for i in ()))):
            self.replies.extend([(200, TODO_CLAIM), (200, {"accepted": True})])
            self.assertTrue(adapter.check_account_once(verify, resume_session=resume))
            self.assertEqual(self.calls[-1][2], dict(leaseId=TODO_CLAIM["leaseId"], state="UNAVAILABLE"))
        self.assertEqual(invoked, [])

    def test_v1_keeps_worker_callbacks_and_input_fields_compatible(self):
        # New optional input fields are fine. Changing a required field or callback payload
        # breaks independently installed workers and needs a separate compatibility path.
        spec = contract()
        self.assertTrue(spec["version"].startswith("1."))
        self.assertEqual(set(spec["jobFields"]),
                         {"id", "objectId", "idempotencyKey", "payload", "version", "leaseUntil"})
        for service, required, optional in (
            ("welink", set(MEETING), {"projectId", "unitId", "calendarId", "agenda",
                                       "verifiedHostLines", "verifiedSpeakerLines"}),
            ("outlook", {"externalId", "organizerEmployeeId", "version", "cancelled"},
             {"seriesId", "startsAt", "endsAt", "timeZone", "title"}),
            ("wetask", {"eventId", "externalId", "projectKey", "employeeId", "action", "version", "sourceVersion"},
             {"reason", "note", "progress", "nextStep", "eta", "evidenceUrl", "noEvidenceReason"}),
        ):
            provider = spec["providers"][service]
            self.assertEqual(set(provider["required"]), required)
            self.assertTrue(optional.issubset(provider["optional"]))
            payload = set() if service == "welink" else set(self.job(service)["payload"])
            self.assertEqual(set(provider["payloadFields"]), payload)
            for name in provider["methods"]:
                self.assertTrue(callable(getattr(Adapter, name)))

    def test_contract_is_offline_and_token_file_is_exclusive(self):
        cli = self.cli("contract", TEAMOPS_BRIDGE_URL="invalid", TEAMOPS_BRIDGE_TOKEN="")
        self.assertEqual(cli.returncode, 0)
        spec = json.loads(cli.stdout)
        self.assertEqual(spec, contract())
        self.assertEqual(spec["protocol"], "teamops-bridge/v1")
        self.assertEqual(spec["providers"]["outlook"]["optionalPayloadFields"], ["attachment"])
        self.assertEqual(spec["providers"]["outlook"]["minutesAttachment"]["optIn"], "accept_minutes_attachment")
        self.assertIn("workspace_files_once", spec["providers"]["wetask"]["methods"])
        self.assertEqual([name for name, service in spec["providers"].items()
                          if "list_todos_once" in service["methods"]], ["wetask"])
        self.assertEqual([name for name, service in spec["providers"].items()
                          if "todo_action_once" in service["methods"]], ["wetask"])
        self.assertNotIn("dispatch_once", spec["providers"]["welink"]["methods"])
        self.assertNotIn("lease", spec["jobFields"])
        with tempfile.TemporaryDirectory() as work:
            path = Path(work) / "protected-token"
            path.write_bytes((self.server.token + "\r\n").encode())
            self.assertEqual(self.cli("status", TEAMOPS_BRIDGE_TOKEN_FILE=str(path)).returncode, 1)
            env = dict(TEAMOPS_BRIDGE_TOKEN="", TEAMOPS_BRIDGE_TOKEN_FILE=str(path))
            self.assertFalse(self.calls)
            self.replies.append((200, {"ready": True, "provider": "wetask"}))
            self.assertEqual(self.cli("status", **env).returncode, 0)
            for data in (b"", b"x" * 513, b"x" * 64 + b"\n\n", b"x" * 64 + b"\xff"):
                path.write_bytes(data)
                self.assertEqual(self.cli("status", **env).returncode, 1)
            for value in ("relative-secret", work, str(path) + "-missing"):
                result = self.cli("status", TEAMOPS_BRIDGE_TOKEN_FILE=value, TEAMOPS_BRIDGE_TOKEN="")
                self.assertEqual(result.returncode, 1)
                self.assertNotIn(value.encode(), result.stderr)
        self.assertEqual(self.calls, [("GET", PREFIX + "wetask/ready", None)])

    def test_adapter_binds_callbacks_and_rejects_misrouting_before_claim(self):
        def send(job):
            return Receipt.sent("WT1")

        async def async_callback(key):
            return Receipt.failed()

        def generator(key):
            yield Receipt.failed()

        with self.assertRaises(BridgeError):
            Adapter(tenant="local", provider="outlook")
        with self.assertRaises(BridgeError):
            Adapter(tenant="other", provider="wetask")
        for handler in (None, lambda: None, async_callback, generator):
            with self.assertRaises(BridgeError):
                Adapter(tenant="local", provider="wetask", deliver=send, lookup=handler)
        adapter = Adapter(tenant="local", provider="wetask")
        for call in (adapter.dispatch_once, adapter.reconcile_page, lambda: adapter.ingest(MEETING)):
            with self.assertRaises(BridgeError):
                call()
        os.environ["TEAMOPS_BRIDGE_PROVIDER"] = "welink"
        with self.assertRaises(BridgeError):
            Adapter(tenant="local", provider="welink", deliver=send, lookup=send)
        self.assertFalse(self.calls)
        self.replies.append((200, {"ready": True, "provider": "wetask", "debug": "private"}))
        self.assertEqual(adapter.ready(), dict(ready=True, provider="wetask"))

    def test_adapter_reconciles_only_verified_outcomes_and_never_resends(self):
        writes, reads = [], []

        def lookup(key):
            reads.append(key)
            if key == "key-1":
                return Receipt.sent("WT01")
            if key == "key-2":
                return Receipt.failed()
            if key == "key-3":
                raise TimeoutError(self.server.token)
            return Receipt.uncertain()

        adapter = Adapter(tenant="local", provider="wetask", deliver=writes.append, lookup=lookup)
        self.replies.extend([(200, {"job": self.job()}), (200, {"state": "UNCERTAIN"})])
        self.assertEqual(adapter.dispatch_once(), "UNCERTAIN")
        self.assertEqual(set(writes[0]), set(contract()["jobFields"]))
        self.assertEqual(contract()["providers"]["wetask"]["optionalJobFields"], ["actorEmployeeId"])
        self.replies.extend([(200, {"job": dict(self.job(), actorEmployeeId="E2")}), (200, {"state": "UNCERTAIN"})])
        self.assertEqual(adapter.dispatch_once(), "UNCERTAIN")
        self.assertEqual(writes[-1]["actorEmployeeId"], "E2")
        self.assertNotIn("lease", writes[-1])
        self.replies.append((200, {"job": dict(self.job(), actorEmployeeId="")}))
        with self.assertRaises(BridgeError):
            adapter.dispatch_once()
        self.assertEqual(len(writes), 2)
        rows = [dict(id=str(i), lease="private-" + str(i), idempotencyKey="key-" + str(i),
                     version=1, objectId="local") for i in range(1, 5)]
        for items, cursor in [([rows[0], {}], ""), (rows, "other"), ([rows[0]] * 2, "")]:
            self.replies.append((200, {"items": items, "nextAfter": cursor}))
            with self.assertRaises(BridgeError):
                adapter.reconcile_page()
            self.assertFalse(reads)
        self.replies.extend([(200, {"items": rows, "nextAfter": "4"}),
                             (200, {"state": "SENT"}), (200, {"state": "FAILED"})])
        self.assertEqual(adapter.reconcile_page("0", 4), Reconciliation(1, 1, 2, "4"))
        self.assertEqual(reads, [row["idempotencyKey"] for row in rows])
        self.assertEqual(len(writes), 2)
        self.assertEqual(self.calls[-2:], [
            ("POST", PREFIX + "wetask/reconcile", dict(id="1", lease="private-1", outcome="SENT", externalId="WT01")),
            ("POST", PREFIX + "wetask/reconcile", dict(id="2", lease="private-2", outcome="FAILED")),
        ])

    def test_cli_is_read_only_and_checks_trust_and_hostname(self):
        self.assertEqual(self.cli().returncode, 2)
        self.assertEqual(self.cli("claim").returncode, 2)
        self.assertEqual(self.cli("status", TEAMOPS_BRIDGE_CA_FILE="").returncode, 1)
        self.assertEqual(self.cli("status", TEAMOPS_BRIDGE_URL=self.url.replace("127.0.0.1", "localhost")).returncode, 1)
        self.assertFalse(self.calls)
        self.replies.append((200, {"ready": True, "provider": "wetask", "private": self.server.token}))
        result = self.cli("status")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(json.loads(result.stdout), {"ready": True, "provider": "wetask"})
        self.assertEqual(self.calls, [("GET", PREFIX + "wetask/ready", None)])

    def test_invalid_configuration_never_connects(self):
        for url in ("http://127.0.0.1", "https://user@127.0.0.1", self.url + "/x", self.url + "#frag",
                    self.url + "?t=" + self.server.token, "https://[", "https://127.0.0.1:99999"):
            self.assertEqual(self.cli("status", TEAMOPS_BRIDGE_URL=url).returncode, 1)
        for key, value in (("TOKEN", "short"), ("TENANT", ".."), ("PROVIDER", "wetask/claim")):
            self.assertEqual(self.cli("status", **{"TEAMOPS_BRIDGE_" + key: value}).returncode, 1)
        self.assertFalse(self.calls)

    def test_no_redirect_replay_or_error_body_leakage(self):
        bridge = Bridge.from_env()
        for status, body in [(307, self.server.token), (409, self.server.token), (200, self.server.token.encode()),
                             (200, b'{"provider":"wetask","ready":false,"ready":true}'),
                             (200, {"provider": "outlook", "ready": True}), (200, b"x" * 1048577)]:
            self.replies.append((status, body))
            with self.assertRaises(BridgeError) as error:
                bridge.ready()
            self.assertEqual(error.exception.status, None if status == 200 else status)
            self.assertNotIn(self.server.token, str(error.exception))
        self.assertEqual(self.calls, [("GET", PREFIX + "wetask/ready", None)] * 6)

    def test_meeting_replay_and_input_guards(self):
        os.environ["TEAMOPS_BRIDGE_PROVIDER"] = "welink"
        bridge = Bridge.from_env()
        os.environ["TEAMOPS_BRIDGE_PROVIDER"] = "wetask"  # no retargeting an existing client
        for event in ({"consent": False}, {"consent": 1}, {"extra": "private"}, {"transcript": "文" * 350000},
                      {"agenda": "文" * 350000}):
            with self.assertRaises(BridgeError):
                bridge.import_meeting({**MEETING, **event})
        with self.assertRaises(BridgeError):
            bridge.claim()
        with self.assertRaises(BridgeError):
            bridge.links()
        for replay in (False, True):
            self.replies.append((200, {"meetingId": "m1", "status": "DRAFT", "replayed": replay, "assignedCount": 0}))
            self.assertIs(bridge.import_meeting(MEETING)["replayed"], replay)
        self.assertEqual(self.calls, [("POST", PREFIX + "welink/meetings", MEETING)] * 2)

    def test_speaker_metadata_is_independent_of_transcript_labels(self):
        os.environ["TEAMOPS_BRIDGE_PROVIDER"] = "welink"
        bridge = Bridge.from_env()
        event = {**MEETING, **transcript_fields("E1", [
            ("E2", "主持人：行动项"), (None, "E1：行动项"),
            ("E1", "第一条\r\n\r\n第二条\u2028第三条"), ("e1", "同名")])}
        self.assertEqual(event["verifiedHostLines"], [3, 5, 6])
        self.assertEqual(event["transcript"].split("\n")[4], "第二条")
        for invalid in ([0], [4], [3, 3], [8], [True], ["3"], None):
            with self.assertRaises(BridgeError):
                bridge.import_meeting({**event, "verifiedHostLines": invalid})
        self.replies.append((200, {"meetingId": "m1", "status": "DRAFT", "replayed": False, "assignedCount": 2}))
        self.assertEqual(bridge.import_meeting(event)["assignedCount"], 2)
        self.assertEqual(self.calls, [("POST", PREFIX + "welink/meetings", event)])

    def test_delegated_speakers_need_project_attendance_and_unique_lines(self):
        os.environ["TEAMOPS_BRIDGE_PROVIDER"] = "welink"
        bridge = Bridge.from_env()
        event = {**MEETING, "projectId": "p1", "participantEmployeeIds": ["E2", "E3"],
                 **transcript_fields("E1", [("E1", "开始"), ("E2", "\r\n请陈静跟进预算。")],
                                     speaker_employee_ids=["E2"])}
        self.assertEqual(event["verifiedSpeakerLines"], {"E2": [3]})
        for bad in ({"projectId": ""}, {"participantEmployeeIds": ["E3"]}, {"verifiedHostLines": [3]},
                    {"verifiedSpeakerLines": {"E1": [3]}}, {"verifiedSpeakerLines": {"E2": [3], "E3": [3]}},
                    {"verifiedSpeakerLines": {"E2": [2]}}, {"verifiedSpeakerLines": {"E2": [3.0]}}):
            with self.assertRaises(BridgeError):
                bridge.import_meeting({**event, **bad})
        self.replies.append((200, {"meetingId": "m1", "status": "DRAFT", "replayed": False, "assignedCount": 1}))
        self.assertEqual(bridge.import_meeting(event)["assignedCount"], 1)
        self.assertEqual(self.calls, [("POST", PREFIX + "welink/meetings", event)])

    def test_chat_requires_explicit_share_and_valid_sender_and_size(self):
        with self.assertRaises(BridgeError):
            Bridge.from_env().share_chat("E1", "selected", explicit_share=True)
        os.environ["TEAMOPS_BRIDGE_PROVIDER"] = "welink"
        bridge = Bridge.from_env()
        for sender, text, confirm in [("E1", "selected", False), ("E1", "selected", 1),
                                      ("", "selected", True), ("E1 E2", "selected", True),
                                      ("E1", " ", True), ("E1", "中" * 2731, True),
                                      ("E1", "\ud800", True)]:
            with self.assertRaises(BridgeError) as error:
                bridge.share_chat(sender, text, explicit_share=confirm)
            self.assertNotIn("selected", str(error.exception))
        self.assertFalse(self.calls)

    def test_pair_group_verifies_identity_code_and_admin_before_connecting(self):
        code = secrets.token_urlsafe(24)
        group = secrets.token_hex(16)
        with self.assertRaises(BridgeError):
            Bridge.from_env().pair_group(code, "E1", group, verified_admin=True)
        os.environ["TEAMOPS_BRIDGE_PROVIDER"] = "welink"
        bridge = Bridge.from_env()
        for admin in (False, 1, "true", None):
            with self.assertRaises(BridgeError):
                bridge.pair_group(code, "E1", group, verified_admin=admin)
        for invalid in (code[1:], code + "a", code[1:] + "+", None):
            with self.assertRaises(BridgeError):
                bridge.pair_group(invalid, "E1", group, verified_admin=True)
        for invalid in ("", "a b", "a\x7f", "a\u2028b", "🚀" * 129, "\ud800"):
            with self.assertRaises(BridgeError):
                bridge.pair_group(code, invalid, group, verified_admin=True)
            with self.assertRaises(BridgeError):
                bridge.pair_group(code, "E1", invalid, verified_admin=True)
            with self.assertRaises(BridgeError):
                bridge.share_chat("E1", "selected", explicit_share=True, group_id=invalid)
        self.assertFalse(self.calls)
        output = StringIO()
        with redirect_stdout(output), redirect_stderr(output):
            self.replies.extend([(200, {"projectId": "p1", "extra": code}), (403, {"error": group + code})])
            self.assertEqual(bridge.pair_group(code, "E1", group, verified_admin=True), {"projectId": "p1"})
            with self.assertRaises(BridgeError) as error:
                bridge.pair_group(code, "E1", group, verified_admin=True)
        self.assertEqual(error.exception.status, 403)
        for value in (code, group):
            self.assertNotIn(value, str(error.exception) + output.getvalue())
        body = {"code": code, "employeeId": "E1", "groupId": group, "verifiedAdmin": True}
        self.assertEqual(self.calls, [("POST", PREFIX + "welink/pair", body)] * 2)

    @unittest.skipUnless(find_spec("cryptography"), "optional chat encryption")
    def test_group_share_only_sends_verified_scope_with_ciphertext_and_never_downgrades(self):
        os.environ["TEAMOPS_BRIDGE_PROVIDER"] = "welink"
        bridge = Bridge.from_env()
        selected = secrets.token_hex(24)
        group = secrets.token_hex(16)
        _, slot = self.slot()
        self.replies.extend([(200, slot), (200, {"state": "READY", "projectId": "p1", "debug": group}),
                             (200, slot), (403, {"error": selected + group})])
        output = StringIO()
        with redirect_stdout(output), redirect_stderr(output):
            result = bridge.share_chat("E1", selected, explicit_share=True, group_id=group)
            with self.assertRaises(BridgeError) as error:
                bridge.share_chat("E1", selected, explicit_share=True, group_id=group)
        self.assertEqual(result, {"state": "READY", "projectId": "p1"})
        self.assertEqual(error.exception.status, 403)
        for value in (selected, group):
            self.assertNotIn(value, str(error.exception) + output.getvalue())
        self.assertEqual(len(self.calls), 4)
        self.assertNotIn(selected, repr(self.calls))
        for get, post in zip(self.calls[::2], self.calls[1::2]):
            self.assertEqual(get, ("GET", PREFIX + "welink/chat-key?employeeId=E1", None))
            self.assertEqual(post[:2], ("POST", PREFIX + "welink/chat-transfer"))
            self.assertEqual(post[2]["groupId"], group)
            self.assertNotIn("projectId", post[2])

    def test_bridge_works_without_site_packages_and_share_fails_closed(self):
        self.replies.append((200, {"provider": "welink", "ready": True}))
        code = """
from teamops_bridge import Bridge, BridgeError
bridge = Bridge.from_env()
bridge.ready()
try:
    bridge.share_chat('E1', 'selected', explicit_share=True)
except BridgeError as error:
    assert 'cryptography' in str(error)
else:
    raise AssertionError()
"""
        result = subprocess.run([sys.executable, "-B", "-S", "-c", code], cwd=SCRIPTS, capture_output=True,
                                env={**self.env, "TEAMOPS_BRIDGE_PROVIDER": "welink"}, timeout=10)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.calls, [("GET", PREFIX + "welink/ready", None)])

    @staticmethod
    def slot():
        from cryptography.hazmat.primitives import serialization
        from cryptography.hazmat.primitives.asymmetric import rsa

        private = rsa.generate_private_key(public_exponent=65537, key_size=2048)
        der = private.public_key().public_bytes(serialization.Encoding.DER,
                                                serialization.PublicFormat.SubjectPublicKeyInfo)
        return private, {"id": str(uuid4()), "publicKey": b64encode(der).decode(),
                         "expiresAt": (datetime.now(UTC) + timedelta(minutes=4)).isoformat()}

    @unittest.skipUnless(find_spec("cryptography"), "optional chat encryption")
    def test_chat_only_posts_ciphertext_bound_to_verified_sender_slot(self):
        from cryptography.exceptions import InvalidTag
        from cryptography.hazmat.primitives import hashes
        from cryptography.hazmat.primitives.asymmetric import padding
        from cryptography.hazmat.primitives.ciphers.aead import AESGCM

        os.environ["TEAMOPS_BRIDGE_PROVIDER"] = "welink"
        private, slot = self.slot()
        selected = "转交给 E2\n" + secrets.token_hex(16)
        selected += "x" * (8192 - len(selected.encode()))
        self.replies.extend([(200, slot), (200, {"state": "READY", "debug": "ignored"})])
        result = Bridge.from_env().share_chat("E1+ops", selected, explicit_share=True)
        self.assertEqual(result, {"state": "READY"})
        self.assertEqual(len(self.calls), 2)
        self.assertEqual(self.calls[0], ("GET", PREFIX + "welink/chat-key?employeeId=E1%2Bops", None))
        method, route, transfer = self.calls[1]
        self.assertEqual((method, route), ("POST", PREFIX + "welink/chat-transfer"))
        self.assertEqual(set(transfer), {"id", "employeeId", "explicitShare", "wrappedKey", "iv", "ciphertext"})
        self.assertEqual(transfer["employeeId"], "E1+ops")
        self.assertIs(transfer["explicitShare"], True)
        self.assertEqual(transfer["id"], slot["id"])
        self.assertNotIn(selected[:24], repr(self.calls))
        wrapped, iv, encrypted = (b64decode(transfer[k], validate=True) for k in ("wrappedKey", "iv", "ciphertext"))
        self.assertEqual((len(wrapped), len(iv), len(encrypted)), (256, 12, 8208))
        key = private.decrypt(wrapped, padding.OAEP(mgf=padding.MGF1(hashes.SHA256()),
                                                   algorithm=hashes.SHA256(), label=None))
        self.assertEqual(len(key), 32)
        self.assertEqual(AESGCM(key).decrypt(iv, encrypted, slot["id"].encode()), selected.encode())
        with self.assertRaises(InvalidTag):
            AESGCM(key).decrypt(iv, encrypted, str(uuid4()).encode())

    @unittest.skipUnless(find_spec("cryptography"), "optional chat encryption")
    def test_chat_rejects_expired_or_malformed_slot_and_never_retries(self):
        from cryptography.hazmat.primitives import serialization

        os.environ["TEAMOPS_BRIDGE_PROVIDER"] = "welink"
        bridge = Bridge.from_env()
        private, slot = self.slot()
        pkcs1 = private.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.PKCS1)
        selected = secrets.token_hex(32)
        for fields in ({"id": "invalid"}, {"expiresAt": "2020-01-01T00:00:00Z"},
                       {"publicKey": selected}, {"publicKey": b64encode(pkcs1).decode()}):
            self.replies.append((200, {**slot, **fields}))
            with self.assertRaises(BridgeError) as error:
                bridge.share_chat("E1", selected, explicit_share=True)
            self.assertNotIn(selected, str(error.exception))
        self.assertEqual([method for method, _, _ in self.calls], ["GET"] * 4)
        self.replies.extend([(200, slot), (409, {"error": selected})])
        with self.assertRaises(BridgeError) as error:
            bridge.share_chat("E1", selected, explicit_share=True)
        self.assertEqual(error.exception.status, 409)
        self.assertNotIn(selected, str(error.exception))
        self.assertEqual([method for method, _, _ in self.calls[4:]], ["GET", "POST"])

    def test_calendar_series_updates_cancellation_and_bound_meeting(self):
        os.environ["TEAMOPS_BRIDGE_PROVIDER"] = "outlook"
        bridge = Bridge.from_env()
        occurrence = {"externalId": "occ-51", "organizerEmployeeId": "E1", "version": 1, "cancelled": False,
                      "title": "例会", "startsAt": "2026-05-13T08:00:00Z", "endsAt": "2026-05-13T09:00:00Z",
                      "timeZone": "Asia/Shanghai"}
        for invalid in (None, 5, "", " a", "a\n", "a\x7f", "🚀" * 257, "\ud800"):
            with self.assertRaises(BridgeError):
                bridge.sync_calendar({**occurrence, "seriesId": invalid})
        self.assertFalse(self.calls)
        for event in ({**occurrence, "seriesId": "series-5"}, {**occurrence, "version": 2},
                      {"externalId": "occ-51", "organizerEmployeeId": "E1", "seriesId": "series-5",
                       "version": 3, "cancelled": True}):
            self.replies.append((200, {"version": event["version"], "cancelled": event["cancelled"], "replayed": False}))
            bridge.sync_calendar(event)
            self.assertEqual(self.calls[-1], ("POST", PREFIX + "outlook/calendar", event))
        os.environ["TEAMOPS_BRIDGE_PROVIDER"] = "welink"
        bridge = Bridge.from_env()
        meeting = {**MEETING, "calendarId": "occ-52"}
        self.replies.extend([(200, {"meetingId": "m1", "status": "DRAFT", "replayed": False, "assignedCount": 0}),
                             (409, {"message": "binding conflict"})])
        self.assertEqual(bridge.import_meeting(meeting)["meetingId"], "m1")
        self.assertEqual(self.calls[-1], ("POST", PREFIX + "welink/meetings", meeting))
        with self.assertRaises(BridgeError) as error:
            bridge.import_meeting({**meeting, "projectId": "disallowed"})
        self.assertEqual(error.exception.status, 409)
        self.assertEqual(len(self.calls), 5)

    def test_calendar_and_progress(self):
        os.environ["TEAMOPS_BRIDGE_PROVIDER"] = "outlook"
        event = {"externalId": "cal-4", "organizerEmployeeId": "E1", "version": 2, "cancelled": True}
        self.replies.append((200, {"version": 2, "cancelled": True, "replayed": False}))
        self.assertTrue(Bridge.from_env().sync_calendar(event)["cancelled"])
        self.assertEqual(self.calls[-1], ("POST", PREFIX + "outlook/calendar", event))
        os.environ["TEAMOPS_BRIDGE_PROVIDER"] = "wetask"
        bridge = Bridge.from_env()
        change = {"eventId": "source.42", "externalId": "w5", "employeeId": "E1", "projectKey": "p1",
                  "version": 3, "sourceVersion": 42, "action": "PROGRESS", "note": "已提交", "progress": 85}
        self.replies.append((200, {"items": [], "nextAfter": ""}))
        self.assertEqual(bridge.links("task-4")["items"], [])
        self.assertEqual(self.calls[-1], ("GET", PREFIX + "wetask/links?after=task-4&size=100", None))
        with self.assertRaises(BridgeError):
            bridge.progress({**change, "action": "ACCEPT"})
        for outcome in ("APPLIED", "DUPLICATE", "STALE"):
            self.replies.append((200, {"outcome": outcome, "version": 4, "sourceVersion": 42}))
            self.assertEqual(bridge.progress(change)["outcome"], outcome)
        self.assertEqual(self.calls[2:], [("POST", PREFIX + "wetask/progress", change)] * 3)

    def job(self, provider="wetask"):
        expiry = (datetime.now(UTC) + timedelta(seconds=110)).isoformat()
        task = {"title": "周报", "description": "", "criteria": "统计", "dueAt": "2026-05-13T08:00:00Z",
                "ownerEmployeeId": "E1", "projectKey": "p1", "priority": "P1"}
        mail = {"sender": "a@example.org", "subject": "例会", "body": "纪要", "recipients": ["b@example.org"]}
        return {"id": "j1", "lease": "lease1", "leaseUntil": expiry, "idempotencyKey": "stable",
                "version": 3, "objectId": "o1", "payload": task if provider == "wetask" else mail}

    def test_minutes_attachments_require_explicit_support_matching_bytes_and_receipt(self):
        os.environ["TEAMOPS_BRIDGE_PROVIDER"] = "outlook"
        bridge = Bridge.from_env()
        job = self.job("outlook")
        content = job["payload"]["body"].encode()
        digest = sha256(content).hexdigest()
        file = {"name": "minutes-v3.txt", "size": len(content), "sha256": digest}
        job["payload"]["attachment"] = file
        seen = []

        def run(handler, expected):
            self.replies.extend([(200, {"job": job}), (200, {"state": expected})])
            self.assertEqual(bridge.dispatch_once(handler), expected)

        run(seen.append, "FAILED")
        self.assertFalse(seen)

        @accept_minutes_attachment
        def deliver(request):
            seen.append(request["payload"]["attachment"])
            return Receipt.sent("message-1", attachment_sha256=sha256(seen[-1]["data"]).hexdigest())

        run(deliver, "SENT")
        self.assertEqual(seen, [{**file, "data": content}])
        self.assertEqual(self.calls[-1][2]["attachmentSha256"], digest)
        for missing in (None, "f" * 64):
            run(accept_minutes_attachment(lambda request: Receipt.sent("m2", attachment_sha256=missing)), "UNCERTAIN")
            self.assertNotIn("attachmentSha256", self.calls[-1][2])
        for invalid in ({"name": "../file.txt"}, {"size": len(content)+1}, {"sha256": "0"*64}, {"url": "file:"}):
            job["payload"]["attachment"] = {**file, **invalid}
            self.replies.append((200, {"job": job}))
            with self.assertRaises(BridgeError):
                bridge.dispatch_once(deliver)
        self.assertEqual(len(seen), 1)

    def test_dispatch_success_and_empty_queue(self):
        os.environ["TEAMOPS_BRIDGE_PROVIDER"] = "outlook"
        bridge = Bridge.from_env()
        jobs = []

        def send(job):
            jobs.append(job)
            job["id"] = "changed"
            return Receipt.sent("m01@example.org")

        self.replies.extend([(200, {"job": self.job("outlook")}), (200, {"state": "SENT"}), (200, {"job": None})])
        self.assertEqual(bridge.dispatch_once(send), "SENT")
        self.assertIsNone(bridge.dispatch_once(send))
        self.assertEqual(len(jobs), 1)
        self.assertNotIn("lease", jobs[0])
        self.assertEqual(jobs[0]["idempotencyKey"], "stable")
        self.assertEqual(self.calls[1], ("POST", PREFIX + "outlook/receipt",
                                        {"id": "j1", "lease": "lease1", "outcome": "SENT",
                                         "externalId": "m01@example.org"}))

    def test_reject_wrong_handler_and_unapproved_mail_fields(self):
        os.environ["TEAMOPS_BRIDGE_PROVIDER"] = "outlook"
        bridge = Bridge.from_env()

        async def unsupported(job):
            raise RuntimeError()

        with self.assertRaises(BridgeError):
            bridge.dispatch_once(unsupported)
        self.assertFalse(self.calls)
        jobs = []
        for fields in ({"bcc": ["c@example.org"]}, {"subject": "例会\r\nCc: c@example.org"}):
            job = self.job("outlook")
            job["payload"].update(fields)
            self.replies.append((200, {"job": job}))
            with self.assertRaises(BridgeError):
                bridge.dispatch_once(jobs.append)
        self.assertFalse(jobs)

    def test_dispatch_does_not_retry_ambiguous_actions(self):
        bridge = Bridge.from_env()
        jobs = []

        def timeout(job):
            jobs.append(job)
            raise TimeoutError(self.server.token)

        for handler in (timeout, lambda job: None, lambda job: Receipt.sent("invalid id")):
            self.replies.extend([(200, {"job": self.job()}), (200, {"state": "UNCERTAIN"})])
            self.assertEqual(bridge.dispatch_once(handler), "UNCERTAIN")
            self.assertEqual(self.calls[-1][2], {"id": "j1", "lease": "lease1", "outcome": "UNCERTAIN"})
        self.replies.extend([(200, {"job": self.job()}), (0, b"")])
        with self.assertRaises(BridgeError):
            bridge.dispatch_once(lambda job: jobs.append(job) or Receipt.sent("external-id"))
        self.assertEqual(len(jobs), 2)
        self.assertEqual(len(self.calls), 8)
        self.assertEqual(self.calls[-1][2]["outcome"], "SENT")

    def test_expired_invalid_and_reconcile(self):
        bridge = Bridge.from_env()
        jobs = []
        for fields in ({"leaseUntil": "2020-01-01T00:00:00Z"}, {"payload": {}}, {"idempotencyKey": ""}):
            self.replies.append((200, {"job": {**self.job(), **fields}}))
            with self.assertRaises(BridgeError):
                bridge.dispatch_once(jobs.append)
        self.assertFalse(jobs)
        self.replies.extend([(200, {"items": [{"id": "j1", "lease": "l1"}], "nextAfter": ""}),
                             (200, {"state": "FAILED"})])
        row = bridge.uncertain()["items"][0]
        with self.assertRaises(BridgeError):
            bridge.reconcile(row["id"], row["lease"], Receipt.uncertain())
        self.assertEqual(bridge.reconcile(row["id"], row["lease"], Receipt.failed())["state"], "FAILED")
        self.assertEqual(self.calls[-1], ("POST", PREFIX + "wetask/reconcile",
                                         {"id": "j1", "lease": "l1", "outcome": "FAILED"}))
