"""Run the real scheduler, Worker, office rendering and review in a disposable Studio with an isolated WeTask peer."""
import argparse
import base64
import hashlib
from http.client import HTTPConnection
import io
import json
from pathlib import Path
import runpy
import secrets
import tempfile
import time
from zipfile import ZipFile
from xml.etree import ElementTree

support = runpy.run_path(str(Path(__file__).with_name("verify-teamops-enterprise.py")))
Client = support["Client"]
inbox = "/api/teamops/my-wetask-inbox"


def browser(port, password, args, approve):
    from playwright.sync_api import sync_playwright, expect
    web = runpy.run_path(str(Path(__file__).with_name("verify-teamops-handoff.py")))
    button = web["button"]
    errors = []
    with sync_playwright() as pw, pw.chromium.launch(executable_path=args.chromium) as app:
        page = web["workbench"](app, f"http://127.0.0.1:{port}", args.dist.resolve(), "alice", password, 1280, errors)
        with page.expect_response(lambda r:r.url.endswith(inbox)) as loaded:
            page.goto("/#/")
        assert loaded.value.ok and loaded.value.json()["enabled"]
        entry = page.locator(".inbox-entry:visible").or_(button(page.locator(".project-manager-toolbar"), "我的待办"))
        entry.first.click()
        mine = page.get_by_role("dialog", name="我的待办", exact=True)
        feed = mine.get_by_role("region", name="WeTask 待办", exact=True)
        if approve:
            expect(feed).to_contain_text("成果待审核")
            button(feed,"成果待审核 · 1").click()
            expect(feed).to_contain_text("仅显示待审核成果")
            button(feed, args.title).click()
            detail = page.get_by_role("dialog", name="WeTask 工单", exact=True)
            preview = detail.get_by_role("region", name="审核 AI 成果")
            for label in args.labels:
                expect(preview.get_by_role("link",name="下载 "+label)).to_be_visible()
            page.set_viewport_size({"width":360,"height":820})
            web["fits"](page)
            with page.expect_response(lambda r:r.url.endswith(args.action)) as response:
                button(preview,"确认提交 2 份附件到 WeTask" if args.bundle else "确认提交到 WeTask").click()
            assert response.value.ok, response.value.status
            return response.value.request.post_data_json
        feed.locator("summary").filter(has_text="AI 自动分配").click()
        if args.materials:
            feed.locator("summary").filter(has_text="资料授权").click()
            for label in ("会议纪要","我的 Outlook 邮件","同项目的其他 WeTask 工单"):
                feed.get_by_role("checkbox", name=label, exact=True).check()
        with page.expect_response(lambda r:r.url.endswith(inbox+"/automation")) as response:
            button(feed,"开启自动分配").click()
        assert response.value.ok and response.value.json()["ok"]
        assert not errors, errors


def pair(owner,tenant,library=False):
    root="/api/teamops/"+tenant+"/devices"
    code=owner.call(root+"/pairing",dict(confirmed=True,meetingSource="CLI"))["code"]
    secret=secrets.token_urlsafe(32)
    result=Client(owner.port,"/device/teamops").call("/pair",dict(code=code,name="read-test",secret=secret,
                    meetingSource="CLI",capabilities=["LIST","IMPORT"],targets=[],unified=True))
    owner.call(root+"/"+result["deviceId"]+"/approve",dict(fingerprint=result["fingerprint"],confirmed=True,
               grants=dict(version=0,meetings=not library,browser=library,send=False)))
    if library:
        return result["deviceId"]
    return Client(owner.port,"/device/teamops",result["deviceId"]+"."+secret)


def answer_sources(connectors,device,queried):
    for provider,bridge in connectors.items():
        if provider in queried:
            continue
        lease=bridge.call("/claim",{})
        if not lease:
            continue
        assert lease["keyword"]=="星云" and lease["employeeId"]=="E2"
        data=dict(leaseId=lease["leaseId"],state="READY",verifiedEmployeeId="E2",excerpt="星云项目复核金额为 51 元。")
        if provider=="wetask":
            assert lease["projectKey"]=="OTHER"
            data.update(projectKey="OTHER")
            bridge.call("/receipt",dict(data,projectKey="EXTRA"),expect=403)
        else:
            assert "projectKey" not in lease
        bridge.call("/receipt",dict(data,verifiedEmployeeId="E1"),expect=403)
        assert bridge.call("/receipt",data)["accepted"]
        queried.add(provider)
    if "minutes" not in queried:
        assert not device.call("/claim",{}).get("job")
        device.headers["X-Databuddy-Minutes"]="1"
        job=device.call("/claim",{}).get("job")
        device.headers.pop("X-Databuddy-Minutes")
        if job:
            assert job["kind"]=="MINUTES" and job["input"]=={"keyword":"星云"}
            result=device.call("/receipt",dict(id=job["id"],lease=job["lease"],outcome="SUCCESS",
                                                result={"text":"星云项目会议纪要，确认采购两项。"}))
            assert result["accepted"]
            queried.add("minutes")


def verify(port, tenant, tokens, passwords, args):
    alice = Client(port).login("alice", passwords[1])
    admin = Client(port).login("organizer", passwords[0])
    peer = Client(port,"/internal/teamops/"+tenant+"/wetask/todos",tokens["wetask"])
    key = dict(tenantId=tenant,projectKey="OTHER",externalId="WT-A")
    control = dict(tenantId=tenant,enabled=True,confirmed=True)
    path = inbox+"/automation"
    alice.call(path,dict(control,confirmed=False),expect=403)
    alice.call(path,control,expect=409)
    if args.bundle:
        args.format="xlsx"
    args.action=inbox+("/actions/files" if args.bundle else "/actions")
    args.label={"xlsx":"Excel","pptx":"PPT","docx":"Word","pdf":"PDF"}[args.format]
    args.labels=[args.label,"PPT"] if args.bundle else [args.label]
    args.formats=[args.format,"pptx"] if args.bundle else [args.format]
    tools=["MINUTES","MAIL","WETASK"] if args.materials else []
    if args.saved_systems:
        device_id=pair(alice,tenant,True)
        catalog="/api/teamops/"+tenant+"/crew-systems"
        saved=alice.call(catalog+"/save",dict(revision=alice.call(catalog)["revision"],confirmed=True,
            deviceId=device_id,grantVersion=1,name="个人工单",purpose="其他项目的待办",
            kind="WETASK",tools=["WETASK"],url=""))
        tools=["BROWSER_MEMORY"]
        control["browserUrl"]=saved["revision"]
    control.update(tools=tools)
    if args.materials:
        device = pair(alice,tenant)
        connectors = {name:Client(port,"/internal/teamops/"+tenant+"/"+name+"/evidence",tokens[name])
                      for name in ("wetask","outlook")}
    if args.semantic:
        args.title="起草新人培训大纲"
        description="面向新入职同事写一份演讲技巧培训大纲。"
        specialist="培训撰稿人"
        another=(specialist,"擅长企业培训资料撰写")
    else:
        args.title="复核采购费用"
        description="请核对采购费用 23 元和 28 元的合计，撰写一份 Word 核查报告。"
        specialist="采购复核员"
        another=("翻译员","翻译英文采访稿。")
    if args.format!="docx":
        description=description.replace("Word",args.label)
        description+="请交付 "+args.label+"。"
    if args.bundle:
        description+="另做一份 PPT 管理层汇报。"
    if args.materials:
        description+="查《星云》会议纪要、邮件、WeTask 工单，列明三方核对结论。"
    if args.saved_systems:
        description+="查《星云》WeTask 工单，列出核对结论。"
    for name, duties in (("采购复核员","核对采购费用、计算金额并撰写核查报告"),another):
        alice.call("/api/assistant/crews", dict(name=name,version=0,roles=[dict(name=name,instructions=duties)]))
    initial=alice.call(inbox,{})["sources"][0]
    assert not initial["automatic"] and initial["grantRevision"]
    control["grantRevision"]=initial["grantRevision"]
    version, progress = 1, 0

    def refresh(lease, removed=False):
        assert lease["employeeId"] == "E2"
        # A different project has the same external ID. Only the last page has an actionable ticket.
        other = dict(employeeId="E2",projectKey="EXTRA",externalId="WT-A",title="查阅记录",actions=[],
                     status="只读",version=8)
        if args.saved_systems:
            other["title"]="星云采购复核金额为 51 元"
        peer.call("/receipt",dict(leaseId=lease["leaseId"],state="PAGE",verifiedEmployeeId="E2",page=1,items=[other]))
        ticket = dict(employeeId="E2",projectKey="OTHER",externalId="WT-A",title=args.title,
                      actions=["PROGRESS","SUBMIT"],status="进行中",progress=progress,version=version,
                      description=description)
        peer.call("/receipt",dict(leaseId=lease["leaseId"],state="READY",verifiedEmployeeId="E2",page=2,
                                  items=[] if removed else [ticket]))

    refresh(peer.call("/claim",{}))
    assert not peer.call("/actions/claim",{})
    if args.chromium:
        browser(port,passwords[1],args,False)
    else:
        alice.call(path,control)
    # A stale tab cannot replay the original grant. Retrying with the current revision is idempotent.
    alice.call(path,control,expect=409)
    control["grantRevision"]=alice.call(inbox,{})["sources"][0]["grantRevision"]
    # Close every browser. No personal page, assistant session API or user refresh drives execution.
    alice.call(path,control)
    history = []
    queried = set()
    deadline = time.monotonic()+(245 if args.bundle else 155)
    inspect_at = time.monotonic()+80
    while time.monotonic()<deadline:
        lease = peer.call("/claim",{})
        if lease:
            refresh(lease)
        if args.materials and len(queried)<3:
            answer_sources(connectors,device,queried)
        job = peer.call("/actions/claim",{})
        if job:
            assert job["action"]=="PROGRESS" and job["employeeId"]=="E2" and job["projectKey"]=="OTHER"
            assert job["expectedVersion"]==version and not job["verifyOnly"] and job["externalId"]=="WT-A"
            assert "attachment" not in job and args.title not in job["note"] and description not in job["note"]
            progress = job["progress"]
            history.append(progress)
            assert history == [10,80][:len(history)], history
            print("PASS automatic progress",progress,flush=True)
            version += 1
            for _ in range(2):
                peer.call("/actions/receipt", dict(leaseId=job["leaseId"],outcome="SENT",
                          verifiedEmployeeId="E2",projectKey="OTHER",externalId="WT-A",remoteVersion=version))
        if version==3 and lease and not job:
            break
        if time.monotonic()>=inspect_at:
            inspect_at=time.monotonic()+30
            for item in alice.call(inbox,{})["items"]:
                state=item.get("automation") or {}
                if state.get("state") in ("MANUAL","STOPPED"):
                    if state.get("sessionId") and state.get("runId"):
                        run=alice.call("/api/assistant/sessions/"+state["sessionId"]+"/crew-runs/"+state["runId"])
                        print("Stopped at",run["status"],run["work"]["phase"],flush=True)
                    raise AssertionError("unexpected terminal status "+state["state"])
        time.sleep(.45)
    if history!=[10,80]:
        print("Last status",[(i.get("automation") or {}).get("state") for i in alice.call(inbox,{})["items"]])
        raise AssertionError(history)
    for _ in range(40):
        snapshot=alice.call(inbox,{"reviewOnly":True})
        if snapshot["reviews"]==1:
            break
        time.sleep(.4)
    assert snapshot["reviews"]==snapshot["total"]==1 and snapshot["allTotal"]==2
    review=snapshot["items"][0]["automation"]
    assert review["memberName"]==specialist and review["state"]=="REVIEW"
    assert review["format"]==args.format and review["formats"]==args.formats and set(review["sources"])==set(tools)
    if args.materials:
        assert queried=={"outlook","wetask","minutes"}, queried
        print("PASS strictly attributed WeLink, Outlook and WeTask read leases",flush=True)
    if args.saved_systems:
        learned=alice.call(catalog)["skills"]
        assert len(learned)==1 and learned[0]["uses"]==1 and learned[0]["systems"]==[saved["systems"][0]["id"]]
        print("PASS real model, one private skill after verified automatic cross-project evidence",flush=True)
    runs="/api/assistant/sessions/"+review["sessionId"]+"/crew-runs"
    assert len(alice.call(runs))==1
    detail=alice.call(runs+"/"+review["runId"])
    files=detail["work"]["artifacts"]
    assert [f["format"] for f in files]==args.formats
    manifest=[{k:f[k] for k in ("resourceId","version","checksum")} for f in files]
    assert len(set(f["resourceId"] for f in files))==len(files)
    if args.bundle:
        for caller,status in ((admin,403),(alice,200)):
            conn=HTTPConnection("127.0.0.1",port,timeout=15)
            conn.request("GET",runs+"/"+review["runId"]+"/artifacts.zip",headers=caller.headers)
            response=conn.getresponse()
            archive=response.read()
            conn.close()
            assert response.status==status, response.status
            if status==200:
                with ZipFile(io.BytesIO(archive)) as bundle:
                    assert ["sha256:"+hashlib.sha256(bundle.read(f)).hexdigest() for f in bundle.namelist()]==[f["checksum"] for f in manifest]
        print("PASS ordered archive, pinned versions, owner-only access",flush=True)
    admin.call(runs,expect=403)
    assert not peer.call("/actions/files-claim",{})
    assert not peer.call("/actions/claim",{})
    print("PASS closed browser, automatic specialist selection, one private run, human review required",flush=True)
    alice.call(path,dict(control,enabled=False))
    alice.call(path,control,expect=409)
    assert alice.call(inbox,{})["reviews"]==1
    if args.chromium:
        command=browser(port,passwords[1],args,True)
    else:
        command=dict(key,version=version,confirmed=True,action="SUBMIT",requestId=secrets.token_hex(14),
                     runId=review["runId"],sessionId=review["sessionId"])
        if args.bundle:
            command["reviewedArtifacts"]=manifest
        alice.call(args.action,command)
    assert command["runId"]==review["runId"] and command["sessionId"]==review["sessionId"]
    alice.call(args.action,command)
    if args.bundle:
        assert command["reviewedArtifacts"]==manifest
        assert not peer.call("/actions/claim",{})
    job=peer.call("/actions/files-claim" if args.bundle else "/actions/claim",{})
    assert job["action"]=="SUBMIT" and job["externalId"]=="WT-A" and job["expectedVersion"]==3
    attachments=job["attachments"] if args.bundle else [job["attachment"]]
    assert len(attachments)==len(args.formats)
    for index,(attachment,fmt) in enumerate(zip(attachments,args.formats)):
        data=b""
        while len(data)<attachment["size"]:
            body=dict(leaseId=job["leaseId"],offset=len(data))
            if args.bundle:
                body["fileIndex"]=index
            part=peer.call("/actions/files-read" if args.bundle else "/actions/file",body)
            assert part.get("fileIndex",index)==index and part["content"]
            data+=base64.b64decode(part["content"],validate=True)
        assert hashlib.sha256(data).hexdigest()==attachment["sha256"]
        assert "sha256:"+attachment["sha256"]==manifest[index]["checksum"]
        assert attachment["name"].endswith("."+fmt)
        if fmt=="pdf":
            assert data.startswith(b"%PDF-")
        else:
            with ZipFile(io.BytesIO(data)) as file:
                assert file.read({"xlsx":"xl/worksheets/sheet1.xml","pptx":"ppt/slides/slide1.xml",
                                  "docx":"word/document.xml"}[fmt])
                if args.bundle and not args.semantic:
                    paths = [p for p in file.namelist() if p.startswith(("ppt/slides/slide","xl/worksheets/sheet","xl/sharedStrings.")) and p.endswith(".xml")]
                    content = " ".join(node.text or "" for p in paths for node in ElementTree.fromstring(file.read(p)).iter())
                    assert all(value in content for value in ("23", "28", "51")), "Missing calculation breakdown in "+fmt
                    assert "2023年1月1日" not in content and "123456" not in content, "Unverified date or number in "+fmt
    receipt=dict(leaseId=job["leaseId"],outcome="SENT",verifiedEmployeeId="E2",
                 projectKey="OTHER",externalId="WT-A",remoteVersion=4)
    if args.bundle:
        receipt["attachmentSha256"]=[a["sha256"] for a in attachments]
        assert job["attachmentSha256"]==receipt["attachmentSha256"]
    peer.call("/actions/files-receipt" if args.bundle else "/actions/receipt",receipt)
    assert not peer.call("/actions/files-claim",{})
    refresh(peer.call("/claim",{}),True)
    assert alice.call(inbox,{})["reviews"]==0 and not peer.call("/actions/claim",{})
    assert admin.call("/api/teamops/"+tenant+"/tasks")["total"]==0
    print("PASS pause preserves review, pinned",args.formats,"delivery, no duplicate or team record")


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java",default="java")
    parser.add_argument("--jar",type=Path,default=support["DEFAULT_JAR"])
    parser.add_argument("--worker-port",type=int,required=True)
    parser.add_argument("--model-port",type=int,required=True)
    parser.add_argument("--chromium")
    parser.add_argument("--bundle",action="store_true",help="Require Excel and PowerPoint in the same reviewed submission")
    parser.add_argument("--format",choices=["docx","xlsx","pptx","pdf"],default="docx")
    parser.add_argument("--materials",action="store_true",help="Require all three enterprise read paths")
    parser.add_argument("--saved-systems",action="store_true",help="Read an explicitly saved personal WeTask source during automatic dispatch")
    parser.add_argument("--semantic",action="store_true",help="Route a writing assignment through the configured model")
    parser.add_argument("--dist",type=Path,default=Path(__file__).resolve().parents[1]/"frontend/dist")
    args=parser.parse_args()
    if args.saved_systems and (args.chromium or args.semantic or args.materials):
        parser.error("--saved-systems uses the authenticated API and a separate private source grant")
    if not __debug__:
        parser.error("Do not run with -O")
    with tempfile.TemporaryDirectory(prefix="wetask-auto-") as directory:
        folder=Path(directory)
        (folder/"application.properties").write_text(f"finflow.crew.model-base-url=http://127.0.0.1:{args.model_port}/v1\n"
                                                      "finflow.teamops.scan-start-ms=500\n")
        passwords=[secrets.token_urlsafe(28) for _ in range(2)]
        backend=(args.java,args.jar.resolve(),folder,passwords[0])
        with support["backend"](*backend) as port:
            tenant,project=support["bootstrap"](port,*passwords)
        tokens={p:secrets.token_hex(32) for p in support["PROVIDERS"]}
        policy=support["write_policy"](folder,tenant,project,tokens)
        config=json.loads(policy.read_text())
        config["tenants"][tenant].update(wetaskWorkspace=True)
        policy.write_text(json.dumps(config))
        with support["backend"](*backend,policy,worker_port=args.worker_port) as port:
            verify(port,tenant,tokens,passwords,args)


if __name__=="__main__":
    main()
