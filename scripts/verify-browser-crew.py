"""Run on an isolated Linux desktop with Playwright, NSS certutil, Chromium, OpenSSL and the assistant dependencies.
Exercise a real sandboxed browser in a temporary employee profile. No credentials or network access required.
"""
import argparse
import asyncio
import http.server
import json
import io
import zipfile
import os
from pathlib import Path
import ssl
import subprocess
import sys
import tempfile
import threading

sys.path.insert(0, str(Path(__file__).resolve().parents[1]/"worker-python"))
from app.browser_desktop import workstation, configure
from app.browser_runner.crew_read import read_page
from app.browser_runner.crew_actions import CrewActions
from app.browser_runner.crew_files import TYPES
from app.browser_runner.sessions import Browsers, SessionRequest


def spreadsheet():
    data=io.BytesIO()
    with zipfile.ZipFile(data,"w") as book:
        book.writestr("[Content_Types].xml",'<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/><Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/></Types>')
        for name,kind,target in [("_rels/.rels","officeDocument","xl/workbook.xml"),("xl/_rels/workbook.xml.rels","worksheet","worksheets/sheet1.xml")]:
            book.writestr(name,f'<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/{kind}" Target="{target}"/></Relationships>')
        book.writestr("xl/workbook.xml",'<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="Q1" sheetId="1" r:id="rId1"/></sheets></workbook>')
        book.writestr("xl/worksheets/sheet1.xml",'<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData><row r="1"><c r="A1"><v>280</v></c></row></sheetData></worksheet>')
    return data.getvalue()


def report_pdf():
    from pypdf import PdfWriter
    from pypdf.generic import DictionaryObject,DecodedStreamObject,NameObject as N
    writer=PdfWriter()
    page=writer.add_blank_page(300,300)
    font=DictionaryObject({N("/Type"):N("/Font"),N("/Subtype"):N("/Type1"),N("/BaseFont"):N("/Helvetica")})
    page[N("/Resources")]=DictionaryObject({N("/Font"):DictionaryObject({N("/F1"):font})})
    stream=DecodedStreamObject()
    stream.set_data(b"BT /F1 16 Tf 10 120 Td (Delivery: 280) Tj ET")
    page[N("/Contents")]=writer._add_object(stream)
    data=io.BytesIO()
    writer.write(data)
    return data.getvalue()


class Report(http.server.BaseHTTPRequestHandler):
    seen = []

    def log_message(self,*args):
        pass

    def do_POST(self):
        self.seen.append("POST "+self.path+" "+self.rfile.read(int(self.headers["Content-Length"])).decode())
        if self.path in {"/submit","/api/search","/attachment"} and self.headers.get("Cookie")=="test_access=authorized":
            self.send_response(204)
            self.end_headers()
            return
        if self.path in {"/privateform","/api/weekly/save"} and self.headers.get("Cookie")=="test_access=authorized":
            self.send_response(200)
            ack=b'{"success":true}'
            self.send_header("Content-Type","application/json")
            self.send_header("Content-Length",str(len(ack)))
            self.end_headers()
            self.wfile.write(ack)
            return
        self.send_response(204 if self.path == "/form" else 403)
        self.end_headers()

    def do_GET(self):
        self.seen.append(self.path)
        if self.path == "/jump":
            self.send_response(302)
            self.send_header("Location","/not-approved")
            self.end_headers()
            return
        if self.path=="/privateform" and self.headers.get("Cookie")!="test_access=authorized":
            self.send_error(401)
            return
        self.send_response(200)
        if self.path=="/start":
            self.send_header("Set-Cookie","test_access=authorized; Secure; HttpOnly; SameSite=Strict; Path=/")
        if self.path=="/page-two.csv":
            self.send_header("Content-Type",TYPES["csv"])
            self.end_headers()
            self.wfile.write(b"month,count\nFebruary,364\n")
            return
        if self.path.startswith("/report."):
            ext=self.path.split(".")[-1]
            self.send_header("Content-Type",TYPES[ext])
            self.end_headers()
            self.wfile.write({"csv":lambda:b"month,count\nJan,280\n","xlsx":spreadsheet,"pdf":report_pdf}[ext]())
            return
        self.send_header("Content-Type","text/html; charset=utf-8")
        self.end_headers()
        if self.path=="/start":
            self.wfile.write(b"<main>Corporate test user</main>")
            return
        if self.path=="/export":
            self.wfile.write(b"<script>fetch('/unapproved.js')</script>")
            return
        if self.path=="/work":
            self.wfile.write("""<!doctype html><title>Team</title><main>
                <section aria-label="进度"><p id="progress">January</p></section>
                <div hidden>Internal only</div><p>mail@example.org</p>
                <div aria-hidden="true">do not show</div>
                <span id="paging" aria-current="page">0</span>
                <button onclick="paging.textContent=progress.textContent=String(++pageNumber)">查看更多</button>
                <button onclick="window.location=pageNumber?'/page-two.csv':'/report.csv'">导出当前页</button>
                <button>确认支付</button><button onclick="this.remove()">删除</button>
                <button onclick="progress.textContent='February'">下一页</button>
                <button onclick="history.pushState({},'', '/work#/detail')">展开详情</button>
                <a href="https://other.localhost/report.csv">跨站资料</a>
                <input type=search aria-label="查询" id="query">
                <button onclick="window.location='/report.csv'">下载表格</button>
                <a href="/report.csv">直接下载</a>
                <button onclick="window.location='/export'">导出明细</button>
                <div tabindex="0" role="combobox" aria-label="城市" onclick="city.hidden=false">选择城市</div>
                <div hidden id="city" role="option" onclick="this.hidden=true;progress.textContent='Hangzhou'">杭州</div>
                <form action="/submit" method="post">
                    <input name="csrf" type="hidden" value="fixture001">
                    <input name="recordId" type="hidden" value="28">
                    <label>日期<input name="day" type="date"></label>
                    <label>标题<input id="headline" name="subject" oninput="fetch('/autosave',{method:'POST'}).catch(()=>{})"></label>
                    <label>说明<textarea name="details"></textarea></label>
                    <label>地区<select name="area"><option value="n">华北</option><option value="s">华南</option></select></label>
                    <label>完工<input name="done" type="checkbox"></label>
                    <button>提交</button>
                </form>
                <form action="/attachment" enctype="multipart/form-data" method="post">
                    <label>本机附件<input type="file" name="attachment"></label>
                    <button>提交报告</button>
                </form>
                <form action="/attachment" enctype="multipart/form-data" method="post">
                    <label>资料清单<input type="file" multiple name="files[]"></label>
                    <button>提交记录</button>
                </form>
                <form id="weekly">
                    <input type="hidden" name="recordId" value="28">
                    <label>进展<input name="report"></label>
                    <label>已复核<input type="checkbox" name="ready"></label>
                    <button id="save" type="button">保存</button>
                </form>
                <script>
                let pageNumber=0;
                document.querySelector('input[multiple]').onchange=e=>{
                    const name=e.target.files[0].name;
                    progress.innerText=name;
                    const extra=document.createElement('button');
                    extra.innerText=name;
                    document.body.appendChild(extra);
                };
                save.onclick=async ()=>{
                    const data={recordId:weekly.recordId.value,report:weekly.report.value,ready:weekly.ready.checked};
                    const post=(path,body)=>fetch(path,{method:'POST',headers:{'Content-Type':'application/json'},
                                                      body:JSON.stringify(body)}).catch(()=>null);
                    await post('/api/weekly/other',data);
                    await post('/api/weekly/save',{...data,unauthorized:true});
                    await post('/api/weekly/save',data);
                    await post('/api/weekly/save',data);
                };
                query.onkeydown=async e=>{
                    if(e.key==='Enter') {
                        let r=await fetch('/api/search',{method:'POST',headers:{'Content-Type':'application/json'},
                                                         body:JSON.stringify({q:query.value})});
                        if(r.ok)progress.textContent='Found';
                    }
                };
                </script></main>""".encode())
            return
        if self.path in {"/privateform","/scripted"}:
            self.wfile.write(b"""<html><title>Weekly</title><img src="/badge">
                 <form method="post"><label for="subject">Subject</label>
                 <input id="subject" name="subject"><button>Submit</button></form></html>""")
            if self.path=="/scripted":
                self.wfile.write(b'<script>document.querySelector("input").onchange=()=>fetch("/not-approved")</script>')
            return
        if self.path in {"/form","/uncertain"}:
            self.wfile.write(b"""<html><title>Weekly</title><form method="post">
                 <label for="subject">Subject</label><input id="subject" name="subject"><button>Submit</button></form></html>""")
            return
        if self.path == "/files":
            self.wfile.write(b'<a href="/report.csv">January</a> <a href="/report.xlsx">Q1</a> <a href="/report.pdf">Full</a><a href="https://other.localhost/report.csv">untrusted</a>')
            return
        if self.path == "/locked":
            self.wfile.write(b'<main>Login<input type="password" value="secret"></main>')
            return
        self.wfile.write(b"""<!doctype html><title>Approved report</title>
        <main><h1>Delivery</h1><table><tr><td>January</td><td>280</td></tr></table>
        <p style="display:none">private</p><p hidden>hidden</p>
        <form><input value="draft"><button>Confirm</button></form></main>
        <script>document.querySelector('td').textContent='February'</script>""")
        if self.path == "/signed":
            self.wfile.write(b'<nav><a href="/report.csv">CSV</a></nav>')
        if self.path == "/static":
            self.wfile.write(b'<img src="/not-approved"><script>fetch("/write",{method:"POST"})</script>')


async def operations(base,desktop,browsers):
    import tkinter as tk
    async def approve(confirm,target):
        # Drive the real local trusted window, never a browser control or server acceptance field.
        while tk._default_root is None:
            await asyncio.sleep(.05)
        widgets=tk._default_root.winfo_children()
        assert target in widgets[0]["text"] and "January" in widgets[0]["text"]
        next(w for w in widgets if w["text"]==("确认提交" if confirm else "取消")).invoke()
    async def refused(action):
        try:
            await action
        except (ValueError,FileExistsError):
            return
        raise AssertionError("Operation should have been blocked")
    async def stage(cmd,confirm=None):
        if confirm is not None:
            click=asyncio.create_task(approve(confirm,cmd["url"]))
        try:
            result=await actions.prepare(cmd)
        finally:
            if confirm is not None:
                if not click.done():
                    click.cancel()
                await asyncio.gather(click,return_exceptions=True)
        return {**{k:v for k,v in cmd.items() if k!="task"},"nonce":result["nonce"]}
    actions=CrewActions(desktop,browsers)
    command=dict(desktop,sessions=[],url=base+"/files",tool="BROWSER_DOWNLOAD")
    try:
        for ext in ("csv","xlsx","pdf"):
            cmd=dict(command,task="Download report."+ext,operationId="read-"+ext)
            token=await stage(cmd)
            result=await actions.complete(token)
            assert "280" in result["text"] and len(list((Path.home()/"Downloads/Databuddy").glob("*."+ext)))==1
            await refused(actions.complete(token))
        print("PASS HTTPS CSV, XLSX and PDF selection, desktop file and verified excerpt",flush=True)
        cmd=dict(command,task="Fill and submit the form\nSubject: January",operationId="submit",tool="BROWSER_SUBMIT",url=base+"/form")
        await refused(stage(cmd,False))
        await refused(stage(dict(cmd,task="Submit form\nSubject: Approve payment")))
        token=await stage(cmd,True)
        await refused(actions.complete(dict(token,nonce="different")))
        token=await stage(cmd,True)
        await actions.pending[4].locator("input").fill("changed")
        await refused(actions.complete(token))
        assert not any(r.startswith("POST") for r in Report.seen)
        token=await stage(cmd,True)
        answer=await actions.complete(token)
        assert "成功回执" in answer["text"]
        await refused(actions.complete(token))
        await refused(stage(cmd))
        assert [r for r in Report.seen if r.startswith("POST")]==["POST /form subject=January"]
        print("PASS local native decline/confirm, challenge mismatch, field mutation, one real POST and replay rejection",flush=True)
        token=await stage(dict(cmd,tool="BROWSER_FORM",task="Fill form\nSubject: January"))
        page=actions.pending[4]
        assert await page.locator("input").input_value()=="January"
        assert "未提交" in (await actions.complete(token))["text"]
        assert not page.is_closed()
        await page.locator("button").click()
        assert [r for r in Report.seen if r.startswith("POST")]==["POST /form subject=January"]
        print("PASS visible form-only review, outbound writes blocked",flush=True)
        stale=dict(cmd,url=base+"/uncertain",operationId="unknown")
        await refused(actions.complete(await stage(stale,True)))
        await refused(stage(stale))
        assert Report.seen.count("POST /uncertain subject=January")==1
        print("PASS rejected ambiguous response and no replay after POST",flush=True)
        account=await browsers.open(SessionRequest(owner=desktop["owner"],site="start",user_authorized=True))
        sid=account["session"]
        main=browsers.sessions[sid].page
        verified=dict(cmd,url=base+"/privateform",operationId="signed-submit",sessions=[sid])
        await main.goto(base+"/scripted")
        await refused(stage(dict(verified,url=base+"/scripted")))
        await main.goto(verified["url"])
        await refused(stage(dict(verified,sessions=[])))
        await refused(stage(dict(verified,sessions=["someone-else"])))
        baseline=Report.seen.count("/badge")
        await refused(stage(verified,False))
        assert Report.seen.count("/badge")==baseline
        preview=await stage(dict(verified,tool="BROWSER_FORM"))
        tab=actions.pending[4]
        assert tab is not main and tab.context is main.context
        assert await tab.locator("input").input_value()=="January"
        assert "未提交" in (await actions.complete(preview))["text"]
        assert not await main.locator("input").input_value()
        await tab.close()
        staged=await stage(verified,True)
        await main.reload()
        await refused(actions.complete(staged))
        assert not [r for r in Report.seen if r.startswith("POST /privateform")]
        staged=await stage(verified,True)
        result=await actions.complete(staged)
        assert result["session"]==sid and "成功回执" in result["text"]
        assert not await main.locator("input").input_value()
        assert main.url==verified["url"] and Report.seen.count("POST /privateform subject=January")==1
        assert "test_access" not in json.dumps(result)
        await refused(actions.complete(staged))
        print("PASS existing signed-in session, isolated static form, no root changes, no secondary requests or stale submission",flush=True)
    finally:
        await actions.close()
        await browsers.reap(all_sessions=True)


async def interactive(base,desktop,browsers,upload_mib):
    import tkinter as tk
    actions=CrewActions(desktop,browsers)
    url=base+"/work#/projects/weekly"
    async def answer(button):
        while tk._default_root is None or getattr(tk._default_root,"picker",False):
            await asyncio.sleep(.02)
        widgets=tk._default_root.winfo_children()
        assert base in widgets[0]["text"] and "fixture001" not in widgets[0]["text"]
        next(w for w in widgets if w["text"]==button).invoke()
    async def upload(plan,many=False):
        path=Path.home()/"monthly.csv"
        with path.open("wb") as stream:
            stream.write(b"month,count\nApril,732\n")
            for _ in range(upload_mib*1024-1):
                stream.write(b"A"*1021+b",1\n")
            stream.write(b"B"*999+b",1\n")
        assert path.stat().st_size==upload_mib*1024**2
        extra=path.with_name("additional.csv")
        extra.write_text("month,count\nMay,427\n",encoding="ascii")
        original=tk.Tk
        def open_dialog(*args,**kw):
            root=original(*args,**kw)
            if threading.current_thread() is threading.main_thread():
                return root
            import weakref
            window=root
            root=weakref.proxy(window)
            root.picker=True
            # Drive the OS/Tk file picker itself. The request contains no path or filename.
            def controls(name):
                for child in root.tk.splitlist(root.tk.call("winfo","children",name)):
                    yield child
                    yield from controls(child)
            def choose():
                widgets=list(controls("."))
                fields=[w for w in widgets if root.tk.call("winfo","class",w) in {"Entry","TEntry"}]
                buttons=[w for w in widgets if root.tk.call("winfo","class",w) in {"Button","TButton"}
                         and root.tk.call(w,"cget","-text")=="Open"]
                if not fields or not buttons:
                    root.after(100,choose)
                    return
                root.tk.call(fields[-1],"delete","0","end")
                selection=f'"{path}" "{extra}"' if many else str(path)
                root.tk.call(fields[-1],"insert","0",selection)
                root.tk.call(buttons[0],"invoke")
            root.after(200,choose)
            root.after(6000,root.destroy)
            return window
        count=sum(r.startswith("POST /attachment") for r in Report.seen)
        tk.Tk=open_dialog
        try:
            if many:
                receipt=await turn("upload","资料清单",approval="确认上传")
            else:
                cmd=await stage(plan,0,"确认上传")
        finally:
            tk.Tk=original
        if not many:
            receipt=await actions.complete(cmd)
        public=receipt["text"]+" ".join(a["label"] for a in receipt.get("actions",[]))
        assert all(s not in public for s in ("monthly","additional.csv","732","427"))
        assert sum(r.startswith("POST /attachment") for r in Report.seen)==count
        if many:
            assert receipt["files"]==2 and not receipt["text"] and not receipt["evidence"]
            assert not any(a["action"]=="download" for a in receipt["actions"])
            assert await actions.goal.page.locator("#progress").inner_text() in {path.name,extra.name}
            result=await turn("submit","提交记录",approval="确认提交")
            assert result["outcome"]=="submitted"
        else:
            result=await actions.complete(await stage(plan,1,"确认提交"))
            assert "成功回执" in result["text"]
        records=[r for r in Report.seen if r.startswith("POST /attachment")]
        assert len(records)==count+1 and "April,732" in records[-1]
        assert str(path) not in records[-1] and path.name not in result["text"]
        if many:
            assert "May,427" in records[-1] and records[-1].count('name="files[]"')==2
    async def denied(coro):
        try:
            await coro
        except (ValueError,FileExistsError):
            return
        raise AssertionError("Unexpectedly authorized action")
    def command(key,plan,sessions):
        return dict(desktop,url=url,sessions=sessions,operationId=key,tool="BROWSER_INTERACT",
                    steps=[dict(action=a,target=t,value=v) for a,t,v in plan])
    async def stage(plan,index,approval=None):
        click=asyncio.create_task(answer(approval)) if approval else None
        try:
            reply=await actions.prepare(dict(plan,stepIndex=index))
        finally:
            if click:
                if not click.done():
                    click.cancel()
                await asyncio.gather(click,return_exceptions=True)
        assert reply["stepIndex"]==index and reply["url"]==url
        return {**{k:v for k,v in plan.items() if k!="steps"},"nonce":reply["nonce"],"stepIndex":index}
    verbs=sorted(["read","click","next","download","search","scroll","fill","check","select","wait","submit","upload"])
    state=None
    async def turn(action,label="",value="",*,approval=None,modify=None,review=False):
        nonlocal state
        if action=="start":
            state=dict(stepIndex=-1,operationId=label,actions=[])
        identifier=action
        if action not in {"start","finish","cancel"}:
            chosen=[o for o in state["actions"] if o["action"]==action and o["label"]==label]
            assert len(chosen)==1, (action,label,[(o["action"],o["label"]) for o in state["actions"]])
            identifier=chosen[0]["id"]
        params=dict(desktop,url=url,sessions=[sid],operationId=state["operationId"],
                    tool="BROWSER_GOAL",stepIndex=state["stepIndex"]+1)
        click=asyncio.create_task(answer(approval)) if approval else None
        try:
            choice=dict(id=identifier,value=value)
            if review:
                choice["review"]=True
            if action=="upload":
                choice["remainingFiles"]=2
            pending=await actions.prepare(dict(params,choice=choice,permissions=verbs))
        finally:
            if click:
                if not click.done():
                    click.cancel()
                await asyncio.gather(click,return_exceptions=True)
        assert pending["session"]==sid and pending["url"]==url
        if modify:
            await modify(actions.goal.page)
        result=await actions.complete(dict(params,nonce=pending["nonce"]))
        assert result["stepIndex"]==params["stepIndex"] and result["url"]==url
        previous={o["id"] for o in state["actions"]}
        assert previous.isdisjoint({o["id"] for o in result["actions"]})
        assert all(set(o)=={"id","label","action","options"} for o in result["actions"])
        for private in ("fixture001","test_access","mail@example.org","Internal only","do not show","/api/search",
                        "确认支付","删除","跨站资料"):
            assert private not in json.dumps(result,ensure_ascii=False),private
        state=result
        return result
    try:
        short=[("next","",""),("read","","")]
        public=command("anonymous",short,[])
        await actions.complete(await stage(public,0))
        assert "February" in (await actions.complete(await stage(public,1)))["text"]
        await denied(stage(public,0))
        print("PASS isolated signed-out SPA hash route, next/read, durable replay rejection",flush=True)
        opened=await browsers.open(SessionRequest(owner=desktop["owner"],site="start",user_authorized=True))
        sid=opened["session"]
        main=browsers.sessions[sid].page
        await main.goto(url)
        await denied(stage(command("unauthorized",short,[]),0))
        await denied(stage(command("external",[("click","跨站资料","")],[sid]),0))
        html=command("download-html",[("download","导出明细","")],[sid])
        await denied(actions.complete(await stage(html,0)))
        assert "/export" in Report.seen and "/unapproved.js" not in Report.seen
        direct=command("download-direct",[("download","直接下载","")],[sid])
        assert "280" in (await actions.complete(await stage(direct,0)))["text"]
        print("PASS HTML download destination denied before execution, isolated direct CSV GET allowed",flush=True)
        first=command("stale",short,[sid])
        await actions.complete(await stage(first,0))
        await denied(stage(command("stale",[short[0],("read","进度","")],[sid]),1))
        rejected=command("cancel",[("fill","标题","January")],[sid])
        await denied(stage(rejected,0,"取消"))
        modified=command("modified",[("fill","标题","January"),("submit","提交","")],[sid])
        await actions.complete(await stage(modified,0,"允许操作"))
        before=await stage(modified,1,"确认提交")
        await actions.dynamic.page.locator('form[action="/submit"] [name=recordId]').evaluate("el=>el.value='92'")
        await denied(actions.complete(before))
        assert not [r for r in Report.seen if r.startswith("POST /submit")]
        preview=command("review-only",[("fill","标题","Preview")],[sid])
        draft=await stage(preview,0,"允许操作")
        tab=actions.dynamic.page
        result=await actions.complete(draft)
        assert "仅预填，未提交" in result["text"] and "已拦截" in result["text"]
        assert not tab.is_closed() and await tab.locator("#headline").input_value()=="Preview"
        await tab.get_by_role("button",name="提交",exact=True).click(timeout=3000,no_wait_after=True)
        await asyncio.sleep(.15)
        assert not [r for r in Report.seen if r.startswith("POST /submit")]
        await tab.close()
        await asyncio.gather(*list(actions.jobs))
        print("PASS hidden field changes after review rejected; preview frozen against autosave and submit",flush=True)
        plan=command("dynamic",[
            ("search","查询","Weekly"),("wait","Found",""),("next","",""),("click","展开详情",""),
            ("scroll","","down"),("select","城市","杭州"),("read","进度",""),
            ("fill","标题","January"),("fill","日期","2026-01-01"),("fill","说明","Ready"),
            ("select","地区","华南"),("check","完工","true"),("download","下载表格",""),("submit","提交","")],[sid])
        for i in range(len(plan["steps"])):
            cmd=await stage(plan,i,{3:"允许操作",13:"确认提交"}.get(i))
            result=await actions.complete(cmd)
            assert result["stepIndex"]==i and result["session"]==sid and result["url"]==url
            assert "fixture001" not in json.dumps(result)
            if i==7:
                assert "已拦截" in result["text"]
            if i==6:
                assert "Hangzhou" in result["text"]
            if i==12:
                assert "280" in result["text"]
            if i==13:
                assert "成功回执" in result["text"]
        assert main.url==url and not await main.locator("#headline").input_value()
        assert not [r for r in Report.seen if "/autosave" in r]
        assert [r for r in Report.seen if r.startswith("POST /api/search")]==['POST /api/search {"q":"Weekly"}']
        assert [r for r in Report.seen if r.startswith("POST /submit")]==[
            "POST /submit csrf=fixture001&recordId=28&day=2026-01-01&subject=January&details=Ready&area=s&done=on"]
        await denied(actions.complete(cmd))
        no_config=command("no-config",[("submit","保存","")],[sid])
        await denied(stage(no_config,0))
        vue=base+"/work#/vue"
        await main.goto(vue)
        url=vue
        managed=command("managed",[("fill","进展","In progress"),("check","已复核","true"),("submit","保存","")],[sid])
        for i,approval in enumerate(("允许操作",None,"确认提交")):
            result=await actions.complete(await stage(managed,i,approval))
        assert "成功回执" in result["text"] and "已拦截" in result["text"]
        assert [r for r in Report.seen if r.startswith("POST /api/weekly/")]==[
            'POST /api/weekly/save {"recordId":"28","report":"In progress","ready":true}']
        assert not await main.locator('[name="report"]').input_value()
        print("PASS managed JS-only save, reviewed JSON POST, blocked alternate endpoint, extra keys and repeated writes",flush=True)
        url=base+"/work#/projects/weekly"
        await main.goto(url)
        await upload(command("attach",[("upload","本机附件",""),("submit","提交报告","")],[sid]))
        print("PASS native file picker, upload review, confirmed multipart POST, no path or content in receipts",flush=True)
        await turn("start","multi-upload")
        await upload(None,True)
        print("PASS one native multi-file approval, same-key multipart form submitted once, no file bytes in receipts",flush=True)
        first=await turn("start","goal")
        assert "January" in first["text"] and first["outcome"]=="ok"
        async def replace(page):
            await page.get_by_role("button",name="下一页").evaluate("el=>el.replaceWith(el.cloneNode(true))")
        stale=await turn("next","下一页",modify=replace)
        assert stale["outcome"]=="stale" and "January" in stale["text"]
        assert "Found" in (await turn("search","查询","Weekly"))["text"]
        assert "February" in (await turn("next","下一页"))["text"]
        assert "280" in (await turn("download","导出当前页"))["evidence"]
        for page in range(1,19):
            assert str(page) in (await turn("click","查看更多"))["text"]
        assert "364" in (await turn("download","导出当前页"))["evidence"]
        for button in ("直接下载","下载表格"):
            answer_file=await turn("download",button)
            assert "280" in answer_file["evidence"] and answer_file["files"]==1
            assert button not in [x["label"] for x in answer_file["actions"]]
        for a,t,v in [("fill","标题","Hello"),("fill","日期","2026-02-01"),("check","完工","true"),("select","地区","华南")]:
            assert (await turn(a,t,v))["outcome"]=="ok"
        assert not await main.locator("#headline").input_value()
        assert (await turn("submit","提交",approval="确认提交"))["outcome"]=="submitted"
        assert sum(r.startswith("POST /submit ") and "subject=Hello" in r for r in Report.seen)==1
        await denied(turn("start","goal"))
        # A replacement control cannot inherit the previous observation's choice ID.
        old=await turn("start","old-handle")
        await turn("next","下一页")
        old_key=next(o["id"] for o in old["actions"] if o["action"]=="next")
        await denied(actions.prepare(dict(desktop,url=url,sessions=[sid],operationId="old-handle",
            tool="BROWSER_GOAL",stepIndex=2,permissions=verbs,choice=dict(id=old_key,value=""))))
        await turn("start","changed-grant")
        verbs.remove("upload")
        await denied(turn("next","下一页"))
        verbs.append("upload")
        verbs.sort()
        await turn("start","credential-dialog")
        async def secret(page):
            await page.evaluate("""()=>{
                const challenge=document.createElement('input');
                challenge.setAttribute('autocomplete','one-time-code');
                document.body.appendChild(challenge);
            }""")
        await denied(turn("next","下一页",modify=secret))
        await turn("start","refuse-review-on-click")
        await denied(turn("next","下一页",review=True))
        await turn("start","draft-refused")
        await denied(turn("fill","标题","拟写进展",review=True,approval="取消"))
        await denied(turn("start","draft-refused"))
        await turn("start","draft-approved")
        await turn("fill","标题","拟写进展",review=True,approval="确认填写")
        form=actions.goal.page
        assert await form.locator("#headline").input_value()=="拟写进展"
        await turn("fill","标题","替换草稿",review=True,approval="确认填写")
        assert await form.locator("#headline").input_value()=="替换草稿"
        assert not any("拟写进展" in r or "替换草稿" in r or "/autosave" in r for r in Report.seen)
        await turn("cancel")
        print("PASS nonliteral draft requires native confirmation, refusal stops execution, approval does not submit",flush=True)
        await turn("start","cancel-goal")
        assert (await turn("cancel"))["outcome"]=="cancelled" and not actions.goal.active
        await turn("start","finish-goal")
        assert (await turn("finish"))["outcome"]=="finished" and not actions.goal.active
        print("PASS over 16 goal actions, DOM replacement replan, four downloads across SPA pages, protected form, grant change, OTP stop, cancel, finish, no replay",flush=True)
        print("PASS authorized personal SPA search, wait, pagination, click, scroll, dynamic select, scoped read,"
              " form/date/check, button download and one confirmed POST. Autosave, redirects, plan swaps and replay denied.",flush=True)
    finally:
        await actions.close()
        await browsers.reap(all_sessions=True)


async def verify(base,upload_mib):
    browsers=Browsers()
    desktop=dict(owner="employee",device="desktop",tenant="personal")
    static, signed, jump, locked = [base + x for x in ("/static","/signed","/jump","/locked")]
    os.environ["BROWSER_SITES_JSON"]=json.dumps({
        "vue":{"url":base+"/work#/vue","crewSubmitPath":"/api/weekly/save"},
        "work":{"url":base+"/work#/projects/weekly"},"start":{"url":base+"/start"},"uncertain":{"url":base+"/uncertain"},"files":{"url":base+"/files"},"form":{"url":base+"/form"},"read":{"url":static}, "signed":{"url":signed}, "jump":{"url":jump}, "locked":{"url":locked}})
    params=dict(desktop,url=static,sessions=[])
    async def read(**change):
        return await read_page(dict(params,**change), desktop, browsers)

    async def refuse(**change):
        try:
            await read(**change)
        except Exception:
            return
        raise AssertionError("Unexpectedly authorized read")

    await refuse(tenant="another")
    await refuse(owner="another")
    await refuse(device="another")
    await refuse(action="click")
    assert not Report.seen
    result=await read()
    assert result["text"]=="Delivery\nJanuary\t280" and not result["session"]
    assert Report.seen==["/static"]
    await refuse(url=jump)
    await refuse(url=locked)
    assert Report.seen==["/static","/jump","/locked"]
    print("PASS visible desktop, exact HTTPS GET, no script/form/redirect/secondary request or credential extraction",flush=True)
    await operations(base,desktop,browsers)
    await interactive(base,desktop,browsers,upload_mib)
    try:
        opened=await browsers.open(SessionRequest(owner=desktop["owner"],site="signed"))
        sid=opened["session"]
        seen=list(Report.seen)
        await refuse(url=signed)
        await refuse(url=static,sessions=[sid])
        result=await read(url=signed,sessions=[sid])
        assert result["text"]=="Delivery\nFebruary\t280" and result["session"]==sid
        signed_actions=CrewActions(desktop,browsers)
        cmd=dict(params,url=signed,tool="BROWSER_DOWNLOAD",task="Download report.csv",sessions=[sid],operationId="authorized")
        pending=await signed_actions.prepare(cmd)
        assert pending["session"]==sid
        reply=await signed_actions.complete({**{k:v for k,v in cmd.items() if k!="task"},"nonce":pending["nonce"]})
        assert "280" in reply["text"] and reply["session"]==sid
        await signed_actions.close()
        seen.append("/report.csv")
        browsers.begin_takeover(browsers.sessions[sid])
        await refuse(url=signed,sessions=[sid])
        assert Report.seen==seen
        print("PASS authorized active page, no cross-page access or navigation, owner takeover blocks further reads")
    finally:
        await browsers.reap(all_sessions=True)


def run():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--chromium",default="/usr/bin/chromium")
    parser.add_argument("--upload-mib",type=int,default=4,help="Real CSV file size for the final upload (1-64 MiB)")
    args=parser.parse_args()
    if not 1<=args.upload_mib<=64:
        parser.error("Please use --upload-mib between 1 and 64")
    if not __debug__ or not workstation() or not sys.platform.startswith("linux"):
        parser.error("Run in an isolated Linux employee graphical session without -O")
    with tempfile.TemporaryDirectory(prefix="crew-browser-") as folder:
        root=Path(folder)
        os.environ.update(HOME=folder,BROWSER_EXECUTABLE_PATH=args.chromium,XDG_CONFIG_HOME=str(root/".config"),
                          XDG_DATA_HOME=str(root/".local/share"))
        configure(root/"desktop")
        cert,key=root/"report.pem",root/"report.key"
        subprocess.run(["openssl","req","-x509","-newkey","rsa:2048","-nodes","-days","1",
                        "-subj","/CN=reports.localhost","-addext","subjectAltName=DNS:reports.localhost",
                        "-keyout",key,"-out",cert],check=True,stderr=subprocess.DEVNULL)
        # Local TLS trust lives exclusively in this temporary profile and disappears on exit.
        for path in (root/".pki/nssdb",root/".local/share/pki/nssdb"):
            path.mkdir(parents=True)
            db="sql:"+str(path)
            subprocess.run(["certutil","-N","--empty-password","-d",db],check=True)
            subprocess.run(["certutil","-A","-d",db,"-t","C,,","-n","local-report","-i",cert],check=True)
        with http.server.ThreadingHTTPServer(("127.0.0.1",0),Report) as site:
            tls=ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            tls.load_cert_chain(cert,key)
            site.socket=tls.wrap_socket(site.socket,server_side=True)
            threading.Thread(target=site.serve_forever,daemon=True).start()
            try:
                asyncio.run(verify(f"https://reports.localhost:{site.server_port}",args.upload_mib))
            finally:
                site.shutdown()


if __name__=="__main__":
    run()
