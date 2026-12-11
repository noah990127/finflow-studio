"""Real browser: human login outside recorder, then same-session business replay."""
import asyncio,json,os,tempfile,threading
from http.server import BaseHTTPRequestHandler,ThreadingHTTPServer
from pathlib import Path
from playwright.async_api import async_playwright
from app.manual_recorder.capture_worker import Capture,wait_for_recording_start
from app.manual_recorder.engine import replay
from app.manual_recorder.login_prepare import ready_business_page
from app.manual_recorder.program import import_codegen,configure

class Fixture(BaseHTTPRequestHandler):
    receipts=[]
    visits=[]
    def do_GET(self):
        Fixture.visits.append(self.path)
        if self.path=="/business" and "session=ok" not in self.headers.get("Cookie",""):
            self.send_response(302);self.send_header("Location","/login");self.end_headers();return
        self.send_response(200);self.send_header("Content-Type","text/html");self.end_headers()
        if self.path=="/login":
            self.wfile.write(b'<label>Account<input id="account"></label><label>Password<input type="password" id="pw"></label><button onclick="document.cookie=\'session=ok;path=/\';location.href=\'/business\'">Login</button>')
        else:
            self.wfile.write(b'<label>Body<input id="body"></label><button id="send">Submit</button><script>send.onclick=()=>fetch("/receipt",{method:"POST",body:JSON.stringify({body:document.querySelector("#body").value})})</script>')
    def do_POST(self):
        Fixture.receipts.append(json.loads(self.rfile.read(int(self.headers["Content-Length"]))))
        self.send_response(200);self.end_headers()
    def log_message(self,*a):pass

async def login(page,base):
    await page.get_by_label("Account").fill("private-test-account")
    await page.get_by_label("Password").fill("private-test-password")
    await page.get_by_role("button",name="Login").click()
    await page.wait_for_url(base+"/business")

async def main():
    srv=ThreadingHTTPServer(("127.0.0.1",0),Fixture);threading.Thread(target=srv.serve_forever,daemon=True).start()
    base=f"http://127.0.0.1:{srv.server_port}";url=base+"/business"
    try:
      with tempfile.TemporaryDirectory() as d:
        folder=Path(d);cap=Capture(folder);stop=asyncio.Event()
        async with async_playwright() as pw:
          launch={"headless":True}
          if os.environ.get("MANUAL_RECORDER_EXECUTABLE"):launch["executable_path"]=os.environ["MANUAL_RECORDER_EXECUTABLE"]
          ctx=await pw.chromium.launch_persistent_context(str(folder/"initial-profile"),**launch)
          try:
            page=ctx.pages[0];await page.goto(url)
            task=asyncio.create_task(wait_for_recording_start(folder,ctx,page,url,stop,cap))
            while not (folder/"capture-status.json").exists():await asyncio.sleep(.05)
            (folder/"capture-command.json").write_text(json.dumps({"id":"too-early"}))
            for i in range(100):
              state=json.loads((folder/"capture-status.json").read_text())
              if state.get("id")=="too-early":break
              await asyncio.sleep(.05)
            assert state["state"]=="PREPARE" and "登录" in state["error"] and not cap.raw.exists()
            await login(page,base)
            assert not cap.raw.exists()
            (folder/"capture-command.json").write_text(json.dumps({"id":"confirmed"}))
            assert await asyncio.wait_for(task,8)
            assert json.loads((folder/"capture-status.json").read_text())["businessUrl"]==url
            await page.wait_for_timeout(450)
            loc=page.get_by_label("Body");box=await loc.bounding_box()
            await page.mouse.click(box["x"]+5,box["y"]+5);await page.keyboard.type("recorded body",delay=70)
            await page.wait_for_timeout(600)
            box=await page.locator("#send").bounding_box();await page.mouse.click(box["x"]+5,box["y"]+5);await page.wait_for_timeout(750)
            assert Fixture.receipts==[{"body":"recorded body"}]
          finally:cap.flush();await ctx.close()
        raw=cap.raw.read_text()
        assert "private-test-account" not in raw and "private-test-password" not in raw and "/login" not in raw
        p=import_codegen(raw,url,"Business only",json.loads(cap.sidecar.read_text()))
        assert len(p["parameters"])==1
        p=configure(p,{},p["steps"][-1]["id"])
        Fixture.receipts.clear();Fixture.visits.clear();events=[]
        async def prepare(page):
            # Fresh profile has expired/no session; nothing has been replayed.
            assert page.url==base+"/login" and not Fixture.receipts
            try:await ready_business_page(page,url)
            except ValueError:pass
            else:raise AssertionError("login page incorrectly considered ready")
            await login(page,base)
            assert await ready_business_page(page,url)==url
            return True
        result=await replay(p,{"field_001":"fresh business"},{},folder/"expired-profile",lambda r:events.append(json.loads(json.dumps(r))),headless=True,prepare_wait=prepare)
        assert result["status"]=="AWAITING_BUSINESS_REVIEW" and Fixture.receipts==[{"body":"fresh business"}],result
        assert Fixture.visits.count("/business")==2,Fixture.visits
        assert result["entries"][0]["navigation"]=="REUSED_LOGIN_PAGE"
        waiting=next(e for e in events if e["status"]=="AWAITING_LOGIN")
        assert waiting["completed"]==0 and waiting["submission"]=="NOT_STARTED"
        print("LOGIN_NOT_RECORDED_SAME_SESSION_BUSINESS_REPLAY_PASSED",flush=True)
        Fixture.receipts.clear()
        # Simulate a historical script that captured the login cancellation
        # redirect before the inbox. No request may go back to that redirect.
        transit=base+"/?cancel_login=1&from=qr"
        source=(f"def run(playwright):\n    page.goto({transit!r})\n    page.goto({url!r})\n"
                f"    page.get_by_label('Body').fill('placeholder')\n    page.goto({base+'/next'!r})\n")
        legacy=import_codegen(source,transit,"QR login")
        original=json.dumps(legacy,sort_keys=True)
        Fixture.visits.clear()
        result=await replay(legacy,{"field_001":"current"},{},folder/"qr-profile",lambda _:None,
                            headless=True,prepare_wait=prepare)
        assert result["status"]=="AWAITING_BUSINESS_REVIEW",result
        assert not any("cancel_login" in path for path in Fixture.visits),Fixture.visits
        assert Fixture.visits.count("/business")==2 and Fixture.visits.count("/next")==1,Fixture.visits
        assert json.dumps(legacy,sort_keys=True)==original and not Fixture.receipts
        print("QR_REDIRECT_NOT_OPENED_AND_LATER_NAVIGATION_PRESERVED",flush=True)
        async def cancel(page):return False
        result=await replay(p,{"field_001":"unused"},{},folder/"cancel-profile",lambda _:None,headless=True,prepare_wait=cancel)
        assert result["status"]=="CANCELLED_BEFORE_ACTION" and result["completed"]==0 and not Fixture.receipts
        print("PREPARE_CANCELLED_BEFORE_ANY_BUSINESS_ACTION",flush=True)
    finally:srv.shutdown()
if __name__=="__main__":asyncio.run(main())
