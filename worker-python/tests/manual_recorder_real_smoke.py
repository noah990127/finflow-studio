"""Official Codegen capture + model-free replays on an isolated local fixture.

The test-only browser exposes CDP on isolated loopback to simulate physical
mouse/keyboard input. The recording is really produced by Codegen's own UI.
No external site, credentials, or genuine communication is involved.
"""
import asyncio,json,tempfile,threading,urllib.request
from pathlib import Path
from http.server import BaseHTTPRequestHandler,ThreadingHTTPServer
from app.manual_recorder.engine import Codegen,replay
from app.manual_recorder.program import import_codegen,configure,as_python

class Fixture(BaseHTTPRequestHandler):
    receipts=[]
    def do_GET(self):
        self.send_response(200);self.send_header("Content-Type","text/html; charset=utf-8");self.end_headers()
        self.wfile.write(b"""<!doctype html><title>Nexus Manual Codegen Fixture</title>
        <input id="name" aria-label="Name"><button id="send" type="button">Submit</button><div id="result"></div>
        <script>send.onclick=async()=>{await fetch('/submit',{method:'POST',body:JSON.stringify({name:document.getElementById('name').value})});document.getElementById('result').textContent='Recorded'}</script>""")
    def do_POST(self):
        self.receipts.append(json.loads(self.rfile.read(int(self.headers["Content-Length"]))))
        self.send_response(200);self.end_headers()
    def log_message(self,*a):pass

async def main():
    from playwright.async_api import async_playwright
    server=ThreadingHTTPServer(("127.0.0.1",0),Fixture);threading.Thread(target=server.serve_forever,daemon=True).start()
    url=f"http://127.0.0.1:{server.server_port}/"
    with tempfile.TemporaryDirectory() as d:
        folder=Path(d)/"recording";b=Codegen(folder,url);b.start()
        try:
            async with async_playwright() as pw:
                for _ in range(80):
                    try:browser=await pw.chromium.connect_over_cdp("http://127.0.0.1:9222",timeout=1000);break
                    except Exception:await asyncio.sleep(.2)
                else:raise AssertionError("Test-only CDP adapter unavailable")
                page=None
                for _ in range(80):
                    page=next((p for ctx in browser.contexts for p in ctx.pages if p.url==url),None)
                    if page:break
                    await asyncio.sleep(.2)
                assert page
                await page.locator("#name").wait_for()
                await page.wait_for_timeout(500)
                box=await page.locator("#name").bounding_box()
                await page.mouse.click(box["x"]+10,box["y"]+10)
                await page.wait_for_function("document.activeElement?.id === 'name'",timeout=5000)
                await page.wait_for_timeout(1000)
                await page.keyboard.type("recordedvalue",delay=100)
                await page.wait_for_timeout(800)
                assert await page.locator("#name").input_value()=="recordedvalue"
                box=await page.locator("#send").bounding_box()
                await page.mouse.click(box["x"]+10,box["y"]+10)
                for _ in range(30):
                    if Fixture.receipts:break
                    await asyncio.sleep(.1)
                assert Fixture.receipts==[{"name":"recordedvalue"}],Fixture.receipts
                await page.wait_for_timeout(500)
                # Don't close browser through the second connection: Codegen
                # owns it and flushes the file when its process is stopped.
        finally:b.stop()
        source=b.take_source()
        print("CODEGEN_ACTIONS", [l.strip().split(".")[-1].split("(")[0] for l in source.splitlines() if "page." in l],flush=True)
        program=import_codegen(source,url,"人工录制")
        assert any(s["action"]=="fill" for s in program["steps"])
        assert program["steps"][-1]["action"]=="click"
        assert "recordedvalue" not in as_python(program) and "recordedvalue" not in json.dumps(program)
        program=configure(program,{},program["steps"][-1]["id"])
        print("REAL_CODEGEN_IMPORTED",len(program["steps"]),flush=True)
        for value in ("freshone","freshtwo"):
            receipt=await replay(program,{p["name"]:value for p in program["parameters"]},{},folder/"profile",lambda v:None,headless=True)
            assert receipt["status"]=="AWAITING_BUSINESS_REVIEW",receipt
            assert receipt["submission"]=="DISPATCHED",receipt
            assert Fixture.receipts[-1]=={"name":value},Fixture.receipts
            assert all(s["state"]=="RETURNED" for s in receipt["entries"])
            print("MODEL_FREE_REPLAY",value,receipt["completed"],flush=True)
        assert len(Fixture.receipts)==3
        print("OFFICIAL_CODEGEN_AND_TWO_INDEPENDENT_REPLAYS_PASSED",flush=True)
    server.shutdown()
if __name__=="__main__":asyncio.run(main())
