"""Official programmatic Codegen, real pointer capture, deterministic conflict replay."""
import asyncio
import json
import os
import tempfile
import threading
from http.server import BaseHTTPRequestHandler,ThreadingHTTPServer
from pathlib import Path
from playwright.async_api import async_playwright
from app.manual_recorder.capture_worker import Capture,attach
from app.manual_recorder.program import import_codegen
from app.manual_recorder.engine import replay

class Fixture(BaseHTTPRequestHandler):
    mode="record"
    receipts=[]
    def do_GET(self):
        self.send_response(200);self.send_header("Content-Type","text/html");self.end_headers()
        mode=json.dumps(Fixture.mode)
        self.wfile.write(f"""<!doctype html><style>span{{display:inline-block;padding:20px;border:1px solid black}}</style>
          <main><section id="initial"><span>Shared</span></section></main>
          <script>const mode={mode};const main=document.querySelector('main');
          function region(id){{let s=document.createElement('section');s.id=id;let n=document.createElement('span');n.textContent='Shared';s.append(n);return s}}
          document.querySelector('#initial span').ondblclick=()=>{{
            main.innerHTML='';if(mode!=='record'){{let d=region(mode==='ambiguous'?'intended':'decoy');d.querySelector('span').ondblclick=()=>fetch('/wrong',{{method:'POST'}});main.append(d)}}
            let intended=region('intended');intended.querySelector('span').ondblclick=()=>fetch('/right',{{method:'POST'}});main.append(intended);
          }};</script>""".encode())
    def do_POST(self):
        Fixture.receipts.append(self.path)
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
          context=await pw.chromium.launch_persistent_context(str(folder/"profile"),**options)
          try:
            await attach(context,cap);page=context.pages[0];await page.goto(url)
            await page.wait_for_timeout(400)
            for target in ("#initial span","#intended span"):
              box=await page.locator(target).bounding_box();assert box
              await page.mouse.dblclick(box["x"]+10,box["y"]+10)
              await page.wait_for_timeout(800)
            assert Fixture.receipts==["/right"],Fixture.receipts
          finally:cap.flush();await context.close()
        raw=cap.raw.read_text();manifest=json.loads(cap.sidecar.read_text())
        program=import_codegen(raw,url,"Context fixture",manifest)
        print("CAPTURED",[(s["action"],bool(s.get("contextEvidence"))) for s in program["steps"]],flush=True)
        dbl=[s for s in program["steps"] if s["action"]=="dblclick"]
        assert len(dbl)==2 and all(s.get("contextEvidence") for s in dbl),manifest
        assert all(s["contextEvidence"]["after"] is not None for s in dbl)
        Fixture.mode="replay";Fixture.receipts.clear()
        result=await replay(program,{}, {},folder/"profile",lambda _:None,headless=True)
        assert result["status"]=="AWAITING_BUSINESS_REVIEW",result
        assert Fixture.receipts==["/right"],Fixture.receipts
        assert result["entries"][-1]["candidateCount"]==2,result
        assert result["entries"][-1]["contextResolution"]=="RECORDED_CONTEXT"
        assert result["entries"][-1]["beforeContext"] and result["entries"][-1]["afterContext"]
        print("REAL_CODEGEN_CONTEXT_DISAMBIGUATED_TWO_CANDIDATES",flush=True)
        Fixture.mode="ambiguous";Fixture.receipts.clear()
        result=await replay(program,{}, {},folder/"profile",lambda _:None,headless=True)
        assert result["status"]=="FAILED" and Fixture.receipts==[],result
        assert result["entries"][-1]["contextResolution"]=="UNRESOLVED"
        print("IDENTICAL_CONTEXT_CONFLICT_BLOCKED_NO_WRONG_CLICK",flush=True)
    finally:server.shutdown()
if __name__=="__main__":asyncio.run(main())
