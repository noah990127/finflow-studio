"""Exercise HTTPS/WSS, the Java account, real desktop process and a visible, sandboxed Chromium.
Use desktop-browser requirements, OpenSSL and Java 21. Test only on an isolated Linux desktop.
"""
import argparse
from contextlib import contextmanager, ExitStack
import http.server
import json
import os
from pathlib import Path
import re
import runpy
import secrets
import shlex
import socket
import ssl
import subprocess
import sys
import tempfile
import threading
import time
import zipfile
from playwright.sync_api import sync_playwright, expect
import httpx

ROOT = Path(__file__).resolve().parents[1]
WORKER = ROOT/"worker-python"
helper = runpy.run_path(str(ROOT/"scripts/verify-teamops-enterprise.py"))


class LocalPage(http.server.BaseHTTPRequestHandler):
    def log_message(self,*args):
        pass

    def do_GET(self):
        self.send_response(200)
        if self.path in ("/progress.csv","/risks.csv"):
            self.send_header("Content-Type","text/csv")
            self.end_headers()
            self.wfile.write(b"category,total\nprogress,468\n" if self.path=="/progress.csv"
                             else b"category,total\nrisks,215\n")
            return
        if self.path=="/weekly.csv":
            self.send_header("Content-Type","text/csv")
            self.end_headers()
            self.wfile.write(b"month,total\nJan,280\n")
            return
        self.send_header("Content-Type","text/html; charset=utf-8")
        self.end_headers()
        if self.path=="/library":
            self.wfile.write("""<!doctype html><title>项目门户</title><main><h1>星云项目本周资料</h1>
                <a href="/progress.csv">下载进度表</a><a href="/risks.csv">下载风险清单</a></main>""".encode())
            return
        if self.path=="/budget":
            self.wfile.write("""<!doctype html><title>财务门户</title><main><h1>星云项目预算金额 325 万元</h1></main>""".encode())
            return
        if self.path=="/portal":
            self.wfile.write("""<!doctype html><title>项目门户</title><main><h1>请选择要核对的项目</h1>
                <button onclick="document.querySelector('main').innerHTML='<h1>星云项目</h1><button onclick=&quot;show()&quot;>本周进展详情</button>'">星云项目</button>
                <button onclick="this.remove()">其他项目</button></main>
                <script>function show(){document.querySelector('main').innerHTML='<h1>星云项目本周总量 782</h1>'}</script>""".encode())
            return
        self.wfile.write(b"""<!doctype html><title>Desktop attendance</title>
        <button onclick="document.querySelector('h1').textContent='Checked in'">Check in</button>
        <h1>Welcome</h1>""")
        if self.path=="/weekly":
            self.wfile.write("""<nav><a href="/weekly.csv">CSV</a>
                <button type="button" onclick="document.querySelector('h1').textContent='Weekly total 782'">下一页</button></nav>""".encode())


@contextmanager
def process(cmd, env, **kw):
    proc=subprocess.Popen(cmd,env=env,cwd=WORKER,**kw)
    try:
        yield proc
    finally:
        proc.terminate()
        try:
            proc.wait(8)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait()


def eventually(read):
    for _ in range(80):
        try:
            if read():
                return
        except httpx.TransportError:
            pass
        time.sleep(.2)
    raise AssertionError("Desktop did not reach expected state")


def verify(root,args,stack):
    with socket.socket() as sock:
        sock.bind(("127.0.0.1",0))
        port=sock.getsockname()[1]
    origin="https://127.0.0.1:"+str(port)
    cert,key=root/"test.pem",root/"key.pem"
    subprocess.run(["openssl","req","-x509","-newkey","rsa:2048","-nodes","-days","1",
                    "-subj","/CN=localhost","-addext","subjectAltName=IP:127.0.0.1,DNS:reports.localhost",
                    "-keyout",key,"-out",cert],check=True,stderr=subprocess.DEVNULL)
    token=secrets.token_urlsafe(48)
    password=secrets.token_urlsafe(28)
    trust=root/"store"
    subprocess.run([args.keytool,"-importcert","-noprompt","-file",cert,"-keystore",trust,
                    "-storepass","changeit"],check=True,stderr=subprocess.DEVNULL)
    java=root/"java"
    java.write_text("#!/bin/sh\nexec "+shlex.quote(args.java)+" -Djavax.net.ssl.trustStore="+
                    shlex.quote(str(trust))+' -Djavax.net.ssl.trustStorePassword=changeit "$@"\n')
    java.chmod(0o700)
    (root/"application.properties").write_text(
        f"BROWSER_AGENT_URL={origin}\nBROWSER_AGENT_TOKEN={token}\nBROWSER_EXECUTION_MODE=desktop\n")
    env=dict(PATH=os.environ["PATH"],LANG="C.UTF-8",HOME=str(root),PYTHONUNBUFFERED="1")
    pool=dict(env,BROWSER_POOL_SLOTS="disabled=http://127.0.0.1:1",BROWSER_AGENT_TOKEN=token,
              DATABUDDY_SERVER="browser-pool",BROWSER_POOL_ROUTE_FILE=str(root/"routes.db"))
    gateway=[sys.executable,"-B","-m","uvicorn","app.browser_pool.service:create_app","--factory",
             "--port",str(port),"--ssl-keyfile",key,"--ssl-certfile",cert,"--no-access-log"]
    if args.crew_model_port:
        if not args.crew or not args.crew_worker_port:
            raise ValueError("--crew-model-port requires --crew and --crew-worker-port")
        with (root/"application.properties").open("a") as settings:
            settings.write(f"finflow.crew.model-base-url=http://127.0.0.1:{args.crew_model_port}/v1\n")
    api=stack.enter_context(helper["backend"](str(java),args.jar.resolve(),root,password,worker_port=args.crew_worker_port or 1))
    if args.unified_zip:
        from unified_desktop_check import unified
        pool.update(TEST_JAVA_PORT=str(api),BROWSER_DESKTOP_GRANT_URL=f"http://127.0.0.1:{api}/internal/desktop/browser")
        gateway[gateway.index("app.browser_pool.service:create_app")]="unified_desktop_check:gateway"
        gateway.extend(["--app-dir",str(ROOT/"scripts")])
    with http.server.ThreadingHTTPServer(("127.0.0.1",0),LocalPage) as target, process(gateway,pool), \
            httpx.Client(base_url=origin,verify=str(cert),trust_env=False,timeout=30) as service:
        threading.Thread(target=target.serve_forever,daemon=True).start()
        eventually(lambda: service.get("/desktop-route/health").is_success)
        env.update({k:os.environ[k] for k in ["DISPLAY","XAUTHORITY","WAYLAND_DISPLAY","XDG_RUNTIME_DIR"] if k in os.environ})
        # The login handoff must precede all inference. No model service or credentials.
        env.update(SSL_CERT_FILE=str(cert),BROWSER_EXECUTABLE_PATH=args.chromium,
                   BROWSER_MODEL_BASE_URL="https://127.0.0.1:1",BROWSER_MODEL_NAME="local-only",
                   BROWSER_MODEL_API_KEY=secrets.token_urlsafe(32),
                   BROWSER_SITES_JSON=json.dumps({"desk":{"url":f"http://127.0.0.1:{target.server_port}/"}}))
        if args.crew:
            if not args.unified_zip:
                raise ValueError("--crew requires --unified-zip")
            reports=stack.enter_context(http.server.ThreadingHTTPServer(("127.0.0.1",0),LocalPage))
            tls=ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            tls.load_cert_chain(cert,key)
            reports.socket=tls.wrap_socket(reports.socket,server_side=True)
            threading.Thread(target=reports.serve_forever,daemon=True).start()
            stack.callback(reports.shutdown)
            finance=stack.enter_context(http.server.ThreadingHTTPServer(("127.0.0.1",0),LocalPage))
            finance.socket=tls.wrap_socket(finance.socket,server_side=True)
            threading.Thread(target=finance.serve_forever,daemon=True).start()
            stack.callback(finance.shutdown)
            args.budget_url=f"https://reports.localhost:{finance.server_port}/budget"
            args.crew_url=f"https://reports.localhost:{reports.server_port}/weekly"
            args.goal_url=f"https://reports.localhost:{reports.server_port}/portal"
            args.library_url=f"https://reports.localhost:{reports.server_port}/library"
            env["BROWSER_SITES_JSON"]=json.dumps({**json.loads(env["BROWSER_SITES_JSON"]),
                                                   "weekly":{"url":args.crew_url},"portal":{"url":args.goal_url},
                                                   "library":{"url":args.library_url},"finance":{"url":args.budget_url}})
        def post(path,data,owner="organizer",status=200):
            r=service.post("/desktop-route/"+path,json=data,headers={
                "X-Finflow-Owner":owner,"Authorization":"Bearer "+token})
            assert r.status_code==status,(path,r.status_code,r.text[:180])
            return r.json()
        with ExitStack() as clients:
            actor=helper["Client"](api).login("organizer",password)
            def manage(operation="status",code=""):
                return actor.call("/api/browser/agent-tasks/desktop",dict(operation=operation,code=code))
            assert not manage()["paired"]
            post("runner/sites",{},status=503)
            if args.unified_zip:
                clients.enter_context(unified(root,args,env,api,actor,password,origin,cert,post,manage,eventually))
                post("desktop/manage",dict(operation="pair",code="A"*16),"bob",409)
            else:
                archive=root/"desktop.zip"
                subprocess.run([sys.executable,ROOT/"scripts/package-desktop-browser.py",archive,"--studio",origin],check=True)
                with zipfile.ZipFile(archive) as bundle:
                    bundle.extractall(root/"client")
                cli=[sys.executable,"-B","-I",str(root/"client/desktop_start.py")]
                desktop=clients.enter_context(process(cli+["pair","--studio",origin,"--autostart"],env,stdin=subprocess.PIPE,
                         stdout=subprocess.PIPE,text=True))
                code=desktop.stdout.readline().strip().split()[-1]
                assert re.fullmatch("[A-Za-z0-9_-]{16}",code)
                web=runpy.run_path(str(ROOT/"scripts/verify-teamops-handoff.py"))
                errors=[]
                with sync_playwright() as pw:
                    browser=pw.chromium.launch(executable_path=args.chromium,chromium_sandbox=True)
                    page=web["workbench"](browser,f"http://127.0.0.1:{api}",ROOT/"frontend/dist","organizer",password,1280,errors)
                    page.goto("/#/")
                    panel=page.locator(".project-shell.is-landing")
                    panel.get_by_label("个人工作目标",exact=True).fill("浏览器连接验收")
                    web["button"](panel,"准备草稿").click()
                    page.get_by_role("button",name="网站授权与审计").first.click()
                    card=page.get_by_label("本机浏览器",exact=True)
                    card.get_by_label("浏览器配对码").fill(code)
                    web["button"](card,"连接电脑").click()
                    expect(card).to_contain_text("待确认")
                    assert desktop.stdout.readline().strip().endswith("organizer")
                    desktop.stdin.write("YES\n")
                    desktop.stdin.flush()
                    expect(card).to_contain_text("已连接",timeout=13000)
                    page.set_viewport_size({"width":360,"height":760})
                    assert card.evaluate("el=>el.scrollWidth <= el.clientWidth+1")
                    assert not errors,errors
                    browser.close()
                eventually(lambda: manage()["online"])
                startup=root/".config/autostart/databuddy-browser.desktop"
                assert "desktop_start.py" in startup.read_text()
                print("PASS built Vue pairing dialog and packaged client login startup",flush=True)
                post("desktop/manage",dict(operation="pair",code=code),"bob",409)
            post("runner/sites",{},"bob",503)
            post("runner/session/open",dict(owner="bob",site="desk"),status=403)
            post("",dict(method="shell"),status=403)
            print("PASS Java owner, desktop approval, no server fallback or cross-owner route",flush=True)
            opened=post("runner/session/open",dict(owner="organizer",site="desk"))
            session=dict(owner="organizer",session=opened["session"])
            assert "Welcome" in str(opened)
            clicked=post("runner/session/act",dict(session,action="click",
                target=dict(by="role",role="button",name="Check in")))
            if clicked.get("pending"):
                post("runner/session/commit",dict(session,pending=clicked["pending"]))
            assert "Checked in" in str(post("runner/session/observe",session))
            post("runner/session/close",session)
            print("PASS local headed Chromium opened, clicked and read the changed page",flush=True)
            def rpc(method,params):
                data=post("",dict(jsonrpc="2.0",id=secrets.token_hex(8),method=method,params=params))
                assert "result" in data, data.get("error",{}).get("code")
                return data["result"]
            job=secrets.token_hex(16)
            goal=dict(url=f"http://127.0.0.1:{target.server_port}/login",goal="Open sign-in and wait")
            task=rpc("message/send",dict(message=dict(kind="message",role="user",messageId=job,
                parts=[dict(kind="text",text=goal["goal"])],
                metadata=dict(approved=True,requestKey=job,browserGoal=goal))))
            def paused():
                current=rpc("tasks/get",dict(id=task["id"]))
                assert current["status"]["state"]!="failed",current["status"]
                return (current["status"]["state"]=="input-required" and current["metadata"]["desktop"]
                        and current["metadata"]["interaction"]["kind"]=="LOGIN")
            eventually(paused)
            rpc("tasks/cancel",dict(id=task["id"]))
            print("PASS native browser-use A2A login handoff and cancellation before inference",flush=True)
        if not args.unified_zip:
            eventually(lambda: not manage()["online"])
            post("runner/sites",{},status=503)
            with process(cli+["run"],env):
                eventually(lambda: manage()["online"])
                assert not manage("revoke")["paired"]
                post("runner/sites",{},status=503)
                print("PASS restart, disconnect, revocation and no re-dispatch",flush=True)
        target.shutdown()


if __name__=="__main__":
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java",default="java")
    parser.add_argument("--keytool",default="keytool")
    parser.add_argument("--chromium",default="/usr/bin/chromium")
    parser.add_argument("--unified-zip",type=Path)
    parser.add_argument("--crew",action="store_true",help="Also test unified desktop report reads with temporary NSS trust")
    parser.add_argument("--dist",type=Path,default=ROOT/"frontend/dist")
    parser.add_argument("--crew-model-port",type=int,help="Also run a real AI member against a loopback model and check delivery")
    parser.add_argument("--crew-worker-port",type=int)
    parser.add_argument("--jar",type=Path,default=helper["DEFAULT_JAR"])
    if not __debug__:
        parser.error("Do not disable assertions")
    with tempfile.TemporaryDirectory() as tmp, ExitStack() as stack:
        verify(Path(tmp),parser.parse_args(),stack)
