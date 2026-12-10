"""A local human demonstration with a hidden picker, then a fresh workflow run."""
import asyncio
import hashlib
import json
import os
import tempfile
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from playwright.async_api import async_playwright
from app.manual_recorder.capture_worker import Capture, attach, attach_files
from app.manual_recorder.engine import replay
from app.manual_recorder.program import import_codegen, configure

class Fixture(BaseHTTPRequestHandler):
    receipts = []

    def do_GET(self):
        self.send_response(200)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.end_headers()
        self.wfile.write(b"""<textarea id="summary"></textarea>
        <button type="button" onclick="picker.click()">Upload</button>
        <input id="picker" type="file" hidden multiple>
        <button type="button" id="send">Submit</button>
        <script>
        picker.onchange=async()=>{window.files=await Promise.all([...picker.files].map(async f=>[f.name,await f.text()]))}
        send.onclick=()=>fetch('/save',{method:'POST',body:JSON.stringify([summary.value,window.files])})
        </script>""")

    def do_POST(self):
        self.receipts.append(json.loads(self.rfile.read(int(self.headers["Content-Length"]))))
        self.send_response(200)
        self.end_headers()

    def log_message(self,*a):pass

async def main(url, folder):
    async with async_playwright() as pw:
        launch={"headless":True}
        if os.environ.get("MANUAL_RECORDER_EXECUTABLE"):launch["executable_path"]=os.environ["MANUAL_RECORDER_EXECUTABLE"]
        ctx=await pw.chromium.launch_persistent_context(str(folder/"profile"),**launch)
        page=ctx.pages[0]
        cap=Capture(folder)
        await page.goto(url)
        cap.actions.append({"code":"    page.goto("+repr(url)+")","action":"navigate"})
        await attach_files(page,cap,[dict(name=x+".md",mimeType="text/markdown",buffer=x.encode()) for x in ("a","b")],url)
        await attach(ctx,cap,page)
        async def click(selector):
            box=await page.locator(selector).bounding_box()
            await page.mouse.click(box["x"]+6,box["y"]+6)
            await page.wait_for_timeout(450)
        await page.wait_for_timeout(500)
        await click("#summary")
        await page.keyboard.insert_text("First report")
        await page.wait_for_timeout(450)
        await click("button:first-of-type")
        await page.wait_for_function("window.files && window.files.length===2",timeout=4000)
        await click("#send")
        assert Fixture.receipts==[["First report",[["a.md","a"],["b.md","b"]]]],Fixture.receipts
        await ctx.close()
    raw=cap.raw.read_text()
    manifest=json.loads(cap.sidecar.read_text())
    program=import_codegen(raw,url,"报告交付",manifest,field_hashes={"body":hashlib.sha256(b"First report").hexdigest()})
    fields=program["parameters"]
    assert [p["kind"] for p in fields]==["text","file","file"],fields
    assert fields[0]["workflowField"]=="body"
    assert "First report" not in json.dumps(program) and "fakepath" not in json.dumps(program)
    program=configure(program,{},program["steps"][-1]["id"])
    receipt=await replay(program,{fields[0]["name"]:"Fresh report"},
        {p["name"]:(x+".md",x.encode()) for p,x in zip(fields[1:],("c","d"))},
        folder/"profile",lambda state:None,headless=True,review_wait=lambda:asyncio.sleep(.4))
    assert receipt["status"]=="AWAITING_BUSINESS_REVIEW",receipt
    assert len(Fixture.receipts)==2 and Fixture.receipts[-1]==["Fresh report",[["c.md","c"],["d.md","d"]]],Fixture.receipts
    print("PASS: Codegen, dynamic body, hidden file picker, fresh attachment names and bytes, one submission per run")

if __name__=="__main__":
    with ThreadingHTTPServer(("127.0.0.1",0),Fixture) as server,tempfile.TemporaryDirectory() as tmp:
        threading.Thread(target=server.serve_forever,daemon=True).start()
        asyncio.run(main(f"http://127.0.0.1:{server.server_port}/",Path(tmp)))
