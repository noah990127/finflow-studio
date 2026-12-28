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
        if self.path=="/privateform" and self.headers.get("Cookie")=="test_access=authorized":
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
        for ext in TYPES:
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


async def verify(base):
    browsers=Browsers()
    desktop=dict(owner="employee",device="desktop",tenant="team")
    static, signed, jump, locked = [base + x for x in ("/static","/signed","/jump","/locked")]
    os.environ["BROWSER_SITES_JSON"]=json.dumps({
        "start":{"url":base+"/start"},"uncertain":{"url":base+"/uncertain"},"files":{"url":base+"/files"},"form":{"url":base+"/form"},"read":{"url":static}, "signed":{"url":signed}, "jump":{"url":jump}, "locked":{"url":locked}})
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
    args=parser.parse_args()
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
                asyncio.run(verify(f"https://reports.localhost:{site.server_port}"))
            finally:
                site.shutdown()


if __name__=="__main__":
    run()
