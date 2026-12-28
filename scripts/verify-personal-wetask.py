"""Exercise independent WeTask writes on a disposable Studio database. Optional real local model + Worker."""
import argparse
import base64
from concurrent.futures import ThreadPoolExecutor
from hashlib import sha256
from http.client import HTTPConnection
import io
import json
from pathlib import Path
import runpy
import secrets
import tempfile
import time
from uuid import uuid4
from zipfile import ZipFile

support = runpy.run_path(str(Path(__file__).with_name("verify-teamops-enterprise.py")))
Client, approved = support["Client"], support["approved"]
inbox = "/api/teamops/my-wetask-inbox"
actions = inbox + "/actions"
sessions = "/api/assistant/wetask-crew-session"
operations = ["CLAIM", "PROGRESS", "BLOCK", "RESUME", "SUBMIT"]


def upload(user, command, data, expect):
    boundary = uuid4().hex
    parts = [f'--{boundary}\r\nContent-Disposition: form-data; name="command"; filename="blob"\r\n'
             'Content-Type: application/json\r\n\r\n' + json.dumps(command),
             f'\r\n--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="review.csv"\r\n'
             'Content-Type: text/csv\r\n\r\n']
    conn = HTTPConnection("127.0.0.1", user.port, timeout=20)
    try:
        body = "".join(parts).encode() + data + f'\r\n--{boundary}--\r\n'.encode()
        conn.request("POST", actions, body, {**user.headers, "Content-Type": "multipart/form-data; boundary="+boundary})
        response = conn.getresponse()
        result = response.read()
        assert response.status == expect, (response.status, expect, result[:160])
        return json.loads(result)
    finally:
        conn.close()


def browser_submit(port, password, session, chromium, dist, claim):
    from playwright.sync_api import sync_playwright, expect
    web = runpy.run_path(str(Path(__file__).with_name("verify-teamops-handoff.py")))
    button = web["button"]
    errors = []
    with sync_playwright() as pw, pw.chromium.launch(executable_path=chromium) as browser:
        page = web["workbench"](browser, f"http://127.0.0.1:{port}", dist, "alice", password, 1280, errors)
        with page.expect_response(lambda r:r.url.endswith(inbox)) as loaded:
            page.goto("/#/")
        assert loaded.value.ok and loaded.value.json()["enabled"]
        button(page,"我的待办").first.click()
        mine = page.get_by_role("dialog",name="我的待办",exact=True)
        feed = mine.get_by_role("region",name="WeTask 待办",exact=True)
        # The employee has no team tasks. The temporary two-row preview expands once both feeds load.
        expect(mine.locator(".inbox > header")).to_contain_text("团队任务 0")
        expect(feed).to_contain_text("WT-A")
        record = feed.locator("article").filter(has_text="OTHER").filter(has_text="WT-A")
        button(record,"复核采购费用").click()
        detail = page.get_by_role("dialog",name="WeTask 工单",exact=True)
        button(detail,"委派 AI 成员").click()
        editor = page.get_by_role("dialog",name="AI 成员",exact=True)
        button(editor,"选择 复核员").click()
        button(editor,"使用所选成员").click()
        desk = page.get_by_role("dialog", name="AI 成员协作", exact=True)
        expect(desk.get_by_label("自动提交验收")).not_to_be_visible()
        with page.expect_response(lambda r:r.url.endswith("/crew-runs") and r.request.method=="POST") as submitted:
            button(desk,"开始协作").click()
        assert submitted.value.ok, submitted.value.status
        run = submitted.value.json()
        assert run["work"]["wetaskVersion"]==5 and run["work"].get("target") is None
        select = button(desk,"选用这份成果")
        expect(select).to_be_visible(timeout=125000)
        page.set_viewport_size({"width":360,"height":840})
        web["fits"](page)
        button(desk,"关闭协作").click()
        button(detail,"查看 AI 成果").click()
        select.click()
        expect(button(detail,"提交到 WeTask")).to_be_enabled()
        web["fits"](page)
        assert not claim()
        with page.expect_response(lambda r:r.url.endswith("/my-wetask-inbox/actions")) as saved:
            button(detail,"提交到 WeTask").click()
        assert saved.value.ok, saved.value.status
        payload = saved.value.request.post_data_json
        assert payload["sessionId"]==session and payload["runId"]==run["id"]
        assert "note" not in payload and "description" not in payload
        assert not errors, errors
        return run["id"]


def verify(port, tenant, tokens, passwords, with_model=False, chromium=None, dist=None):
    admin = Client(port).login("organizer", passwords[0])
    user = Client(port).login("alice", passwords[1])
    adapter = Client(port, "/internal/teamops/"+tenant+"/wetask/todos", tokens["wetask"])
    key = dict(tenantId=tenant, projectKey="OTHER", externalId="WT-A")
    row = dict(employeeId="E2", projectKey="OTHER", externalId="WT-A", title="复核采购费用",
               status="待办理", description="请核对两笔支出并提交核查报告。", actions=operations)
    assert user.call(inbox, {})["sources"][0]["state"] == "CHECKING"

    def refresh(version):
        read = adapter.call("/claim", {})
        assert read["employeeId"] == "E2"
        adapter.call("/receipt", dict(leaseId=read["leaseId"], page=1, state="READY", verifiedEmployeeId="E2",
                                     items=[dict(row, version=version), dict(row, externalId="WT-B", version=1, actions=["SUBMIT"]),
                                            dict(row, projectKey="EXTRA", version=1, actions=[])] if version else []))
        assert user.call(inbox, {})["total"] == (3 if version else 0)

    def claim():
        return adapter.call("/actions/claim", {})

    def sent(j, **extra):
        return dict(dict(leaseId=j["leaseId"], outcome="SENT", verifiedEmployeeId="E2", projectKey="OTHER",
                         externalId="WT-A", remoteVersion=j["expectedVersion"]+1), **extra)

    def complete(j):
        receipt = sent(j)
        for _ in range(2):
            assert adapter.call("/actions/receipt", receipt) == {"state":"SENT"}
        assert user.call(inbox+"/status", key)["remoteVersion"] == receipt["remoteVersion"]
        assert admin.call(inbox+"/status", key)["state"] == "NONE"

    def download(j):
        data = b""
        while len(data) < j["attachment"]["size"]:
            page = adapter.call("/actions/file", dict(leaseId=j["leaseId"], offset=len(data)))
            assert page["offset"] == len(data)
            data += base64.b64decode(page["content"], validate=True)
        assert sha256(data).hexdigest() == j["attachment"]["sha256"]
        return data

    refresh(1)
    command = approved(**key, version=1, action="CLAIM")
    user.call(actions, dict(command, action="ACCEPT"), expect=400)
    user.call(actions, dict(command, action="PROGRESS", progress=100.2), expect=400)
    user.call(actions, dict(command, action="BLOCK"), expect=400)
    user.call(actions, dict(command, action="SUBMIT"), expect=400)
    user.call(actions, dict(command, confirmed=False), expect=400)
    user.call(actions, dict(command, projectKey="EXTRA"), expect=403)
    user.call(actions, dict(command, version=2), expect=409)
    admin.call(actions, command, expect=403)
    admin.call(sessions, dict(key, version=1), expect=403)
    user.call(actions, dict(command, externalId="WT-B"), expect=403)
    assert not claim()
    with ThreadPoolExecutor(max_workers=4) as pool:
        ids = list(pool.map(lambda _: user.call(actions, command)["id"], range(4)))
    assert len(set(ids)) == 1
    user.call(actions, dict(command, note="修改原请求"), expect=409)
    user.call(actions, dict(command, requestId=str(uuid4())), expect=409)
    j = claim()
    assert j["idempotencyKey"] == ids[0] and j["action"] == "CLAIM" and j["employeeId"] == "E2" and not claim()
    assert not j["verifyOnly"] and "description" not in j and "note" not in j
    adapter.call("/actions/receipt", sent(j, verifiedEmployeeId="E1"), expect=403)
    adapter.call("/actions/receipt", sent(j, projectKey="EXTRA"), expect=403)
    adapter.call("/actions/receipt", sent(j, remoteVersion=1), expect=409)
    complete(j)
    assert user.call(actions, command)["state"] == "SENT"
    user.call(actions, dict(command, requestId=str(uuid4())), expect=409)
    print("PASS caller isolation, same-number projects, strict permissions, concurrent replay and verified receipts", flush=True)

    for version, op in enumerate(["PROGRESS","BLOCK","RESUME"], 2):
        refresh(version)
        inputs = {"progress":54} if op=="PROGRESS" else {}
        user.call(actions, approved(**key, version=version, action=op, note="已核对", **inputs))
        j = claim()
        assert j["action"]==op and j["expectedVersion"]==version and j["note"]=="已核对"
        assert j.get("progress")==inputs.get("progress")
        complete(j)
    refresh(5)
    attachment = approved(**key, version=5, action="SUBMIT")
    upload(user, attachment, b"a,b\n1,=A1\n", 400)
    data = b"first,second\n"+b"123456,123456\n"*31000
    first = upload(user, attachment, data, 200)
    assert first["id"] == upload(user, attachment, data, 200)["id"]
    upload(user, attachment, b"first,second\na,b", 409)
    j = claim()
    assert j["attachment"]["name"]=="review.csv" and download(j)==data
    adapter.call("/actions/file", dict(leaseId=j["leaseId"],offset=1), expect=403)
    adapter.call("/actions/receipt", dict(leaseId=j["leaseId"], outcome="FAILED"))
    adapter.call("/actions/file", dict(leaseId=j["leaseId"],offset=0), expect=403)
    assert user.call(inbox+"/status", key)["state"]=="FAILED"
    print("PASS owner progress, block/resume, manual multipart file, chunk verification and content purge", flush=True)
    attachment = approved(**key, version=5, action="SUBMIT")
    request = dict(key, version=5)
    private = user.call(sessions, request)
    assert private["sessionId"] == user.call(sessions, request)["sessionId"]
    assert not private["latest"]
    runs = "/api/assistant/sessions/"+private["sessionId"]+"/crew-runs"
    admin.call(runs,expect=403)
    if with_model:
        crew = user.call("/api/assistant/crews", dict(name="复核员", version=0,
                         roles=[dict(name="复核员", instructions="用中文核对两笔数据并撰写一段简洁的采购复核结论。")]))
        body = dict(members=[dict(id=crew["id"],version=crew["version"])], requestId=str(uuid4()),
                    input="请核对采购费用 23 元和 28 元，并以 Word 报告交付。", work=dict(wetaskVersion=5))
        if chromium:
            run_id = browser_submit(port, passwords[1], private["sessionId"], chromium, dist, claim)
            run = user.call(runs+"/"+run_id)
        else:
            run = user.call(runs, body)
            assert user.call(runs, body)["id"]==run["id"]
        end = time.monotonic()+125
        while run["status"]=="RUNNING" and time.monotonic()<end:
            time.sleep(.4)
            run = user.call(runs+"/"+run["id"])
        assert run["status"]=="SUCCEEDED" and run["work"]["output"], (run["status"],run.get("error"))
        assert user.call(sessions,request)["latest"]["hasArtifact"]
        result = dict(sessionId=private["sessionId"],runId=run["id"])
        user.call(actions, dict(attachment, externalId="WT-B",version=1,**result), expect=403)
        if not chromium:
            assert not claim()
            user.call(actions, dict(attachment, **result))
        j = claim()
        assert j["attachment"]["name"].endswith(".docx") and not j.get("note")
        with ZipFile(io.BytesIO(download(j))) as doc:
            assert "word/document.xml" in doc.namelist() and doc.testzip() is None
        print("PASS real model, private run, reusable history and selected versioned Word delivery", flush=True)
    else:
        user.call(actions, dict(attachment,note="核对结论共 51 元"))
        j = claim()
        assert j["note"]=="核对结论共 51 元"
    assert j["action"]=="SUBMIT" and not claim()
    complete(j)
    refresh(0)
    user.call(actions, dict(command,requestId=str(uuid4())), expect=403)
    user.call(runs,expect=403)
    assert not claim()
    assert admin.call("/api/teamops/"+tenant+"/tasks")["total"]==0
    print("PASS final receipt, automatic reread, removal, access revocation and no team copy", flush=True)


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java",default="java")
    parser.add_argument("--jar",type=Path,default=support["DEFAULT_JAR"])
    parser.add_argument("--worker-port",type=int)
    parser.add_argument("--model-port",type=int)
    parser.add_argument("--chromium", help="Also delegate and submit through the deployed frontend")
    parser.add_argument("--dist",type=Path,default=Path(__file__).resolve().parents[1]/"frontend/dist")
    args=parser.parse_args()
    if not __debug__ or bool(args.worker_port)!=bool(args.model_port) or (args.chromium and not args.worker_port):
        parser.error("Run without -O. Supply both loopback ports for the AI test.")
    with tempfile.TemporaryDirectory(prefix="private-wetask-") as directory:
        folder=Path(directory)
        if args.model_port:
            (folder/"application.properties").write_text(f"finflow.crew.model-base-url=http://127.0.0.1:{args.model_port}/v1\n")
        passwords=[secrets.token_urlsafe(28) for _ in range(2)]
        backend=(args.java,args.jar.resolve(),folder,passwords[0])
        with support["backend"](*backend) as port:
            tenant,project=support["bootstrap"](port,*passwords)
        tokens={p:secrets.token_hex(32) for p in support["PROVIDERS"]}
        policy=support["write_policy"](folder,tenant,project,tokens)
        config=json.loads(policy.read_text())
        config["tenants"][tenant].update(wetaskWorkspace=True)
        policy.write_text(json.dumps(config))
        with support["backend"](*backend,policy,worker_port=args.worker_port or 1) as port:
            verify(port,tenant,tokens,passwords,bool(args.worker_port),args.chromium,args.dist.resolve())


if __name__=="__main__":
    main()
