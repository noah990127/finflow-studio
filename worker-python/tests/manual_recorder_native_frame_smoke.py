"""Native source round-trip: iframe properties, nested locators, native options."""
import asyncio,json,os,tempfile,threading
from http.server import BaseHTTPRequestHandler,ThreadingHTTPServer
from pathlib import Path
from playwright.async_api import async_playwright
from app.manual_recorder.capture_worker import Capture,attach
from app.manual_recorder.program import import_codegen,configure
from app.manual_recorder.engine import replay

class Fixture(BaseHTTPRequestHandler):
    receipts=[]
    def do_GET(self):
        self.send_response(200);self.send_header("Content-Type","text/html; charset=utf-8");self.end_headers()
        if self.path=="/embedded":
            self.wfile.write(b'<html><label>Confirm<input type="checkbox" id="confirm"></label><label>Body<input id="body"></label></html>')
        else:
            self.wfile.write(b"""<!doctype html><iframe id="inner" src="/embedded"></iframe>
              <ul><li>Order A<button type="button">Select</button></li><li>Order B<button type="button">Select</button></li></ul>
              <button id="send" type="button">Submit</button><script>
              document.querySelectorAll('li button').forEach(b=>b.onclick=()=>window.selection=b.parentElement.textContent);
              send.onclick=()=>{const d=inner.contentDocument;fetch('/receipt',{method:'POST',body:JSON.stringify({
                checked:d.querySelector('#confirm').checked,body:d.querySelector('#body').value,selection:window.selection})})}</script>""")
    def do_POST(self):
        Fixture.receipts.append(json.loads(self.rfile.read(int(self.headers["Content-Length"]))))
        self.send_response(200);self.end_headers()
    def log_message(self,*a):pass

async def main():
    server=ThreadingHTTPServer(("127.0.0.1",0),Fixture);threading.Thread(target=server.serve_forever,daemon=True).start()
    url=f"http://127.0.0.1:{server.server_port}/"
    try:
      with tempfile.TemporaryDirectory() as d:
        folder=Path(d);cap=Capture(folder)
        async with async_playwright() as pw:
          options={"headless":True}
          if os.environ.get("MANUAL_RECORDER_EXECUTABLE"):options["executable_path"]=os.environ["MANUAL_RECORDER_EXECUTABLE"]
          ctx=await pw.chromium.launch_persistent_context(str(folder/"profile"),**options)
          try:
            await attach(ctx,cap);page=ctx.pages[0];await page.goto(url);await page.wait_for_timeout(400)
            for loc in [page.frame_locator("#inner").get_by_label("Confirm"),page.frame_locator("#inner").get_by_label("Body")]:
              box=await loc.bounding_box();assert box;await page.mouse.click(box["x"]+5,box["y"]+5);await page.wait_for_timeout(550)
            await page.keyboard.type("recorded text",delay=70);await page.wait_for_timeout(550)
            loc=page.get_by_role("listitem").filter(has_text="Order B").get_by_role("button")
            box=await loc.bounding_box();await page.mouse.click(box["x"]+5,box["y"]+5);await page.wait_for_timeout(550)
            box=await page.locator("#send").bounding_box();await page.mouse.click(box["x"]+5,box["y"]+5);await page.wait_for_timeout(800)
            assert Fixture.receipts==[{"checked":True,"body":"recorded text","selection":"Order BSelect"}],Fixture.receipts
          finally:cap.flush();await ctx.close()
        raw=cap.raw.read_text();manifest=json.loads(cap.sidecar.read_text())
        assert "content_frame" in raw or "frame_locator" in raw,raw
        p=import_codegen(raw,url,"Native iframe codegen",manifest)
        assert p["version"]==3 and "recorded text" not in p["nativeBody"]
        p=configure(p,{},p["steps"][-1]["id"])
        Fixture.receipts.clear()
        result=await replay(p,{x["name"]:"new body" for x in p["parameters"]},{},folder/"profile",lambda _:None,headless=True)
        assert result["status"]=="AWAITING_BUSINESS_REVIEW",result
        assert Fixture.receipts==[{"checked":True,"body":"new body","selection":"Order BSelect"}],Fixture.receipts
        print("OFFICIAL_IFRAME_CODEGEN_NATIVE_BODY_REPLAY_PASSED",flush=True)
        # Also exercise native nested filter and native positional option,
        # not an adapter for individual locator names.
        src=f"""def run(playwright):
    page.goto({url!r}, wait_until="domcontentloaded")
    page.locator("#inner").content_frame.get_by_label("Confirm").check()
    page.frame_locator("#inner").get_by_label("Body").fill("old")
    page.frame_locator("#inner").get_by_label("Body").press("ControlOrMeta+a")
    page.frame_locator("#inner").get_by_label("Body").press("ControlOrMeta+c")
    page.get_by_role("listitem").filter(has=page.get_by_text("Order B",exact=False)).get_by_role("button").click(position={{"x": 3, "y": 3}})
    page.get_by_role("button", name="Submit").click()
"""
        p=import_codegen(src,url,"Native API shapes");p=configure(p,{},p["steps"][-1]["id"])
        Fixture.receipts.clear()
        result=await replay(p,{"field_001":"native value"},{},folder/"profile",lambda _:None,headless=True)
        assert result["status"]=="AWAITING_BUSINESS_REVIEW",result
        assert Fixture.receipts==[{"checked":True,"body":"native value","selection":"Order BSelect"}],Fixture.receipts
        print("NATIVE_FRAME_NESTED_FILTER_POSITION_AND_COPY_PASSED",flush=True)
    finally:server.shutdown()
if __name__=="__main__":asyncio.run(main())
