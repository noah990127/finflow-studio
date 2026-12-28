"""Run on an isolated Linux desktop with Playwright, NSS certutil, Chromium, OpenSSL and the assistant dependencies.
Exercise a real sandboxed browser in a temporary employee profile. No credentials or network access required.
"""
import argparse
import asyncio
import http.server
import json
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
from app.browser_runner.sessions import Browsers, SessionRequest


class Report(http.server.BaseHTTPRequestHandler):
    seen = []

    def log_message(self,*args):
        pass

    def do_POST(self):
        self.seen.append("POST")
        self.send_error(403)

    def do_GET(self):
        self.seen.append(self.path)
        if self.path == "/jump":
            self.send_response(302)
            self.send_header("Location","/not-approved")
            self.end_headers()
            return
        self.send_response(200)
        self.send_header("Content-Type","text/html; charset=utf-8")
        self.end_headers()
        if self.path == "/locked":
            self.wfile.write(b'<main>Login<input type="password" value="secret"></main>')
            return
        self.wfile.write(b"""<!doctype html><title>Approved report</title>
        <main><h1>Delivery</h1><table><tr><td>January</td><td>280</td></tr></table>
        <p style="display:none">private</p><p hidden>hidden</p>
        <form><input value="draft"><button>Confirm</button></form></main>
        <script>document.querySelector('td').textContent='February'</script>""")
        if self.path == "/static":
            self.wfile.write(b'<img src="/not-approved"><script>fetch("/write",{method:"POST"})</script>')


async def verify(base):
    browsers=Browsers()
    desktop=dict(owner="employee",device="desktop",tenant="team")
    static, signed, jump, locked = [base + x for x in ("/static","/signed","/jump","/locked")]
    os.environ["BROWSER_SITES_JSON"]=json.dumps({
        "read":{"url":static}, "signed":{"url":signed}, "jump":{"url":jump}, "locked":{"url":locked}})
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
    try:
        opened=await browsers.open(SessionRequest(owner=desktop["owner"],site="signed"))
        sid=opened["session"]
        seen=list(Report.seen)
        await refuse(url=signed)
        await refuse(url=static,sessions=[sid])
        result=await read(url=signed,sessions=[sid])
        assert result["text"]=="Delivery\nFebruary\t280" and result["session"]==sid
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
