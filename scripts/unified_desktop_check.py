"""Linux acceptance helpers for verify-browser-desktop.py --unified-zip."""
import asyncio
from contextlib import contextmanager
import json
import os
from pathlib import Path
import runpy
import subprocess
import sys
import time
from uuid import uuid4
import zipfile

from playwright.sync_api import expect, sync_playwright
import httpx

ROOT=Path(__file__).resolve().parents[1]


def gateway():
    # Loopback-only TLS edge. Both transports share one origin, just as in nginx.
    from app.browser_pool.service import create_app
    from starlette.routing import Route, WebSocketRoute
    from starlette.responses import Response
    from websockets.asyncio.client import connect

    app=create_app()
    host="127.0.0.1:"+os.environ["TEST_JAVA_PORT"]

    async def proxy(request):
        headers={k:v for k,v in request.headers.items() if k in {"authorization","content-type","x-databuddy-series"}}
        async with httpx.AsyncClient(trust_env=False) as client:
            result=await client.post("http://"+host+request.url.path,content=await request.body(),headers=headers)
            return Response(result.content,result.status_code,media_type="application/json")

    async def wake(ws):
        from websockets.exceptions import InvalidStatus
        try:
            await relay(ws)
        except InvalidStatus as exc:
            if exc.response.status_code not in (401,403):
                raise
            await ws.close(4403)

    async def relay(ws):
        async with connect("ws://"+host+ws.url.path,proxy=None,
                           additional_headers={"Authorization":ws.headers["authorization"]}) as upstream:
            await ws.accept()
            async def read():
                async for line in upstream:
                    await ws.send_text(line)
            async def watch():
                while (await ws.receive())["type"]!="websocket.disconnect":
                    pass
            tasks=[asyncio.create_task(f()) for f in (read,watch)]
            try:
                await asyncio.wait(tasks,return_when=asyncio.FIRST_COMPLETED)
            finally:
                for task in tasks:
                    task.cancel()
                await asyncio.gather(*tasks,return_exceptions=True)

    app.routes.extend([Route("/device/teamops/{op:path}",proxy,methods=["POST"]),
                       WebSocketRoute("/device/teamops/wake",wake)])
    return app


@contextmanager
def unified(root,args,env,api,actor,password,origin,cert,post,manage,eventually):
    auto=runpy.run_path(str(ROOT/"scripts/verify-teamops-autostart.py"))
    web,button=auto["web"],auto["button"]
    tenant=actor.call("/api/teamops/tenants",web["helpers"]["approved"](name="设备验收"))["id"]
    devices="/api/teamops/personal/devices"
    release=root/"release"
    with zipfile.ZipFile(args.unified_zip) as archive:
        archive.extractall(release)
    for name in ["Start.sh","local-agent"]:
        (release/name).chmod(0o700)
    desk=auto["Desktop"](root,release/"local-agent",cert)
    desk.env.update({k:v for k,v in env.items() if k!="HOME"})
    desk.env["DATABUDDY_DESKTOP_PYTHON"]=sys.executable
    desk.agent=release/"Start.sh"
    if args.crew:
        # Only this disposable Linux account profile trusts the local report server.
        for path in (desk.home/".pki/nssdb",desk.home/".local/share/pki/nssdb"):
            path.mkdir(parents=True,exist_ok=True)
            db="sql:"+str(path)
            subprocess.run(["certutil","-N","--empty-password","-d",db],check=True)
            subprocess.run(["certutil","-A","-d",db,"-t","C,,","-n","local-report","-i",cert],check=True)
    errors=[]
    try:
        with sync_playwright() as pw:
            browser=pw.chromium.launch(executable_path=args.chromium,chromium_sandbox=True)
            page=web["workbench"](browser,f"http://127.0.0.1:{api}",args.dist.resolve(),"organizer",password,1280,errors)
            page.goto("/#/")
            panel=page.locator(".project-manager-panel")
            panel.get_by_label("个人工作目标",exact=True).fill("统一桌面助手验收")
            button(panel,"准备草稿").click()
            page.get_by_role("button",name="网站授权与审计").first.click()
            card=page.get_by_label("本机浏览器",exact=True)
            expect(card.get_by_label("浏览器配对码")).to_have_count(0)
            card.get_by_text("管理桌面助手").click()
            drawer=page.locator(".welink-assistant")
            drawer.get_by_role("radio",name="转写文件夹",exact=True).check()
            button(drawer,"生成配对码").click()
            code=drawer.locator(".pairing-code").inner_text().strip()
            with auto["start"](desk) as (child,prompt,output):
                prompt("HTTPS 地址",origin)
                prompt("设备名称","")
                prompt("一次性配对码",code)
                prompt("YES","YES")
                prompt("等待网页确认配对")
                state=json.loads((desk.profile/"device.dat").read_text())
                assert code.encode() not in output and state["secret"].encode() not in output
                button(drawer,"刷新助手状态").click()
                pending,=actor.call(devices)["devices"]
                path=devices+"/"+pending["id"]
                assert pending["fingerprint"].encode() in output and pending["grants"]["version"]==0
                meetings=drawer.get_by_label("读取专用文件夹中的会议转写")
                browser_grant=drawer.get_by_label("在本机独立浏览器操作网页")
                expect(meetings).not_to_be_checked()
                expect(browser_grant).not_to_be_checked()
                browser_grant.check()
                drawer.get_by_label("我已核对设备指纹").check()
                auto["click_post"](page,button(drawer,"确认配对"),path+"/approve")
                prompt("已在后台运行")
                assert child.wait(timeout=12)==0
            desk.agent=release/"local-agent"
            desk.check_entry(code,state["secret"])
            assert not list(desk.home.rglob("browser.json"))
            eventually(lambda: manage()["online"])
            assert actor.call(devices)["devices"][0]["capabilities"]==[]
            for width in (1280,360):
                page.set_viewport_size({"width":width,"height":780})
                web["fits"](page)
                assert drawer.evaluate("el=>el.scrollWidth <= el.clientWidth+1")
            meetings.check()
            browser_grant.uncheck()
            auto["click_post"](page,button(drawer,"保存权限"),path+"/permissions")
            assert not manage()["paired"]
            post("runner/sites",{},status=503)
            job=actor.call(path+"/jobs",web["helpers"]["approved"](kind="LIST",date="2026-05-13"))["id"]
            eventually(lambda:any(j["id"]==job and j["state"]=="SUCCEEDED" for j in actor.call(devices)["jobs"]))
            browser_grant.check()
            auto["click_post"](page,button(drawer,"保存权限"),path+"/permissions")
            eventually(lambda:manage()["online"])
            assert not errors,errors
            browser.close()
        print("PASS one ZIP / one code / independent revocation / real folder LIST / 360px",flush=True)
        desk.command("pause")
        eventually(lambda:not manage()["online"])
        desk.login()
        eventually(lambda:manage()["online"])
        print("PASS single XDG entry resumed browser after login without a code",flush=True)
        if args.crew:
            read=dict(owner="organizer",tenant="personal",device=pending["id"],url=args.crew_url,sessions=[])
            # Only the Java service authorizes real team scopes. The desktop
            # transport identifies the employee and must refuse a team identifier.
            post("runner/crew/read",dict(read,tenant=tenant),status=403)
            post("runner/crew/read",dict(read,tenant="other"),status=403)
            post("runner/crew/read",dict(read,device="other"),status=403)
            post("runner/crew/read",dict(read,script="untrusted"),status=502)
            answer=post("runner/crew/read",read)
            assert answer==dict(tenant="personal",device=pending["id"],url=args.crew_url,session="",text="Welcome")
            command=dict(read,tool="BROWSER_DOWNLOAD",operationId="weekly")
            pending=post("runner/crew/prepare",dict(command,task="Download weekly.csv"))
            assert pending["operationId"]=="weekly" and len(pending["nonce"])==43
            commit=dict(command,nonce=pending["nonce"])
            post("runner/crew/complete",dict(commit,device="other"),status=403)
            reply=post("runner/crew/complete",commit)
            assert "Jan\t280" in reply["text"] and len(list((desk.home/"Downloads/Databuddy").glob("*.csv")))==1
            post("runner/crew/complete",commit,status=502)
            print("PASS packaged assistant, unified WSS, cross-org/device refusal, read and one-shot download",flush=True)
            steps=[dict(action=kind,target="",value="") for kind in ("next","read")]
            dynamic=dict(read,tool="BROWSER_INTERACT",operationId=str(uuid4()))
            for index in range(len(steps)):
                op=dict(dynamic,stepIndex=index)
                challenge=post("runner/crew/prepare",dict(op,steps=steps))
                assert challenge["stepIndex"]==index and challenge["operationId"]==op["operationId"]
                command=dict(op,nonce=challenge["nonce"])
                reply=post("runner/crew/complete",command)
                assert reply["stepIndex"]==index and reply["session"]==""
            assert "Weekly total 782" in reply["text"]
            post("runner/crew/complete",command,status=502)
            post("runner/crew/prepare",dict(dynamic,stepIndex=0,steps=steps),status=502)
            print("PASS desktop JS pagination, live page read, step receipt and replay refusal",flush=True)
            goal=dict(read,tool="BROWSER_GOAL",url=args.goal_url,operationId=str(uuid4()))
            verbs=sorted(["click","read","search","next","wait","scroll"])
            for index,action in enumerate(["start","cancel"]):
                op=dict(goal,stepIndex=index)
                packet=dict(op,permissions=verbs,choice=dict(id=action,value=""))
                challenge=post("runner/crew/prepare",packet)
                reply=post("runner/crew/complete",dict(op,nonce=challenge["nonce"]))
                if index==0:
                    assert "请选择" in reply["text"] and [e["label"] for e in reply["actions"] if e["action"]=="click"]==["星云项目","其他项目"], reply
                    assert "782" not in str(reply)
                else:
                    assert reply["outcome"]=="cancelled"
            print("PASS goal observation, live controls only, no hidden page content and clean cancellation",flush=True)
            if args.crew_model_port:
                current,=actor.call(devices)["devices"]
                grant=dict(tenantId=tenant,deviceId=read["device"],grantVersion=current["grants"]["version"],
                           tools=["BROWSER_INTERACT","BROWSER"],confirmed=True,url=args.crew_url)
                project=actor.call("/api/projects",dict(name="员工本机取数验收",description=""),201)
                session=actor.call("/api/assistant/sessions",dict(title="周报",projectId=project["id"]),201)
                runs="/api/assistant/sessions/"+session["id"]+"/crew-runs"
                member=actor.call("/api/assistant/crews",dict(name="数据复核员",version=0,roles=[
                    dict(name="数据复核员",instructions="核实资料中的数字，用中文简短回答周报的总量，保留阿拉伯数字。")]))
                request=dict(requestId=str(uuid4()),members=[dict(id=member["id"],version=member["version"])],
                             input="下一页\n读取页面\n根据网页标题回答周报总量，交付 Word。",work=dict(browser=grant))
                run=actor.call(runs,request)
                stop=time.monotonic()+145
                while run["status"]=="RUNNING" and time.monotonic()<stop:
                    time.sleep(.6)
                    run=actor.call(runs+"/"+run["id"])
                assert run["status"]=="SUCCEEDED" and run["work"]["output"]["format"]=="docx", (run["status"],run.get("error"))
                assert "782" in run["outputs"][-1]
                assert actor.call(runs,request)["id"]==run["id"]
                print("PASS authenticated Studio AI member, employee device, live JS navigation, model and Word delivery",flush=True)
                # No procedure, labels, URLs or expected figure in the user's goal. Only the final
                # page has the number. Build a fresh session to exclude the prior answer.
                session=actor.call("/api/assistant/sessions",dict(title="网页目标",projectId=project["id"]),201)
                runs="/api/assistant/sessions/"+session["id"]+"/crew-runs"
                request=dict(requestId=str(uuid4()),members=request["members"],
                             input="查清星云项目本周的总量是多少，给我一份 Word 简报。",
                             work=dict(browser=dict(grant,tools=["BROWSER_GOAL"],url=args.goal_url)))
                run=actor.call(runs,request)
                stop=time.monotonic()+210
                while run["status"]=="RUNNING" and time.monotonic()<stop:
                    time.sleep(.6)
                    run=actor.call(runs+"/"+run["id"])
                assert run["status"]=="SUCCEEDED", (run["status"],run.get("error"),run["work"]["log"])
                assert run["work"]["output"]["format"]=="docx" and "782" in run["outputs"][-1]
                assert sum("打开相关内容" in line for line in run["work"]["log"])>=2
                assert actor.call(runs,request)["id"]==run["id"]
                print("PASS goal only, tool-free workspace planner, live choices, verified figure and Word delivery",flush=True)
                session=actor.call("/api/assistant/sessions",dict(title="下载资料",projectId=project["id"]),201)
                runs="/api/assistant/sessions/"+session["id"]+"/crew-runs"
                request=dict(requestId=str(uuid4()),members=request["members"],
                             input="下载星云项目的两份资料，分别是进度表和风险清单，核对后给我一份简报。",
                             work=dict(browser=dict(grant,tools=["BROWSER_GOAL","BROWSER_DOWNLOAD"],url=args.library_url)))
                run=actor.call(runs,request)
                stop=time.monotonic()+210
                while run["status"]=="RUNNING" and time.monotonic()<stop:
                    time.sleep(.6)
                    run=actor.call(runs+"/"+run["id"])
                assert run["status"]=="SUCCEEDED", (run["status"],run.get("error"),run["work"]["log"])
                files=[file.read_bytes() for file in (desk.home/"Downloads/Databuddy").glob("*.csv")]
                assert len(files)==3 and b"category,total\nprogress,468\n" in files and b"category,total\nrisks,215\n" in files
                assert sum("下载文件" in line for line in run["work"]["log"])==2
                print("PASS result-only file request, workspace model selected two different links, both bytes verified",flush=True)
                # Independent TLS origins. Only the private system registry ever receives the URLs.
                catalog=f"/api/teamops/{tenant}/crew-systems"
                saved=actor.call(catalog)
                for name,purpose,url in (("交付台","本周总量",args.goal_url),("成本台","预算金额",args.budget_url)):
                    saved=actor.call(catalog+"/save",dict(name=name,purpose=purpose,url=url,kind="WEB",
                        tools=["BROWSER_GOAL"],deviceId=grant["deviceId"],grantVersion=grant["grantVersion"],
                        revision=saved["revision"],confirmed=True))
                assert len(saved["systems"])==2 and not saved["skills"]
                for count in (1,2):
                    session=actor.call("/api/assistant/sessions",dict(title="跨系统核对",projectId=project["id"]),201)
                    runs="/api/assistant/sessions/"+session["id"]+"/crew-runs"
                    request=dict(requestId=str(uuid4()),members=request["members"],
                        input="查清星云项目本周总量和预算金额，分别列出两个数字，给我一份 Word 简报。",
                        work=dict(browser=dict(grant,tools=["BROWSER_MEMORY"],url=saved["revision"])))
                    run=actor.call(runs,request)
                    stop=time.monotonic()+260
                    while run["status"]=="RUNNING" and time.monotonic()<stop:
                        time.sleep(.6)
                        run=actor.call(runs+"/"+run["id"])
                    assert run["status"]=="SUCCEEDED",(run["status"],run.get("error"),run["work"]["log"])
                    assert run["work"]["output"]["format"]=="docx"
                    assert all(n in run["outputs"][-1] for n in ("782","325")),run["outputs"][-1][:500]
                    learned=actor.call(catalog)
                    assert learned["revision"]==saved["revision"] and len(learned["skills"])==1
                    skill=learned["skills"][0]
                    assert len(skill["systems"])==2 and skill["uses"]==count and skill["steps"]>=2
                    assert set(skill)=={"id","label","systems","steps","uses","updatedAt"}
                    assert skill["label"] in ("查询","核对","跨系统协作")
                    if count==2:
                        assert sum("已重新核对当前页面" in line for line in run["work"]["log"])>=2
                    print(f"PASS cross-origin, goal-only, verified Word figures and private skill use {count}",flush=True)
                saved=actor.call(catalog+"/forget",dict(id=skill["id"],revision=saved["revision"],confirmed=True))
                assert not saved["skills"] and learned["revision"]!=saved["revision"]
                # This wording matches neither an alias nor a URL. The real workspace model
                # must choose a single candidate, with no previous skill or dialog history.
                session=actor.call("/api/assistant/sessions",dict(title="预算核对",projectId=project["id"]),201)
                runs="/api/assistant/sessions/"+session["id"]+"/crew-runs"
                request=dict(requestId=str(uuid4()),members=request["members"],
                    input="查询星云项目的预算是多少钱，给我一份 Word 简报。",
                    work=dict(browser=dict(grant,tools=["BROWSER_MEMORY"],url=saved["revision"])))
                run=actor.call(runs,request)
                stop=time.monotonic()+150
                while run["status"]=="RUNNING" and time.monotonic()<stop:
                    time.sleep(.6)
                    run=actor.call(runs+"/"+run["id"])
                assert run["status"]=="SUCCEEDED",(run["status"],run.get("error"),run["work"]["log"])
                assert "325" in run["outputs"][-1] and "782" not in run["outputs"][-1]
                finance=next(s for s in saved["systems"] if s["name"]=="成本台")
                assert actor.call(catalog)["skills"][0]["systems"]==[finance["id"]]
                print("PASS semantic selection using the real workspace model with no URL or matching alias",flush=True)
                for site in saved["systems"]:
                    saved=actor.call(catalog+"/remove",dict(id=site["id"],revision=saved["revision"],confirmed=True))
                assert not actor.call(catalog)["systems"]
        yield
        actor.call(path+"/revoke",dict(confirmed=True))
        assert not manage()["paired"]
        post("runner/sites",{},status=503)
        if args.crew:
            post("runner/crew/read",read,status=503)
        eventually(lambda:not desk.worker())
        print("PASS full revocation and no fallback",flush=True)
    finally:
        if desk.worker():
            subprocess.run([release/"local-agent","pause"],env=desk.env,timeout=20,capture_output=True)
