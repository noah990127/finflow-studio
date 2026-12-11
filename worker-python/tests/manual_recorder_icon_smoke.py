"""Fresh Chromium demonstration -> persisted component -> fresh-profile native runs."""
import asyncio
import hashlib
import json
import os
from pathlib import Path
import tempfile
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from playwright.async_api import async_playwright
from app.manual_recorder import service
from app.manual_recorder.capture_worker import Capture, install_guide, wait_for_recording_start
from app.manual_recorder.program import guided_hashes, hash_program
from app.manual_recorder.engine import replay
from manual_recorder_page_assist_smoke import button


class Mail(BaseHTTPRequestHandler):
    receipts = []
    extra = 0
    obstruct = False
    duplicate = False

    def do_GET(self):
        self.send_response(200)
        self.send_header("Content-Type","text/html; charset=utf-8")
        self.end_headers()
        # Path has a hole at the center; the neighboring paths share the same
        # parent. The user clicks a painted pixel, not the bounding-box center.
        icon = '<svg width="48" height="48"><path fill-rule="evenodd" d="M2 2H46V46H2Z M10 10V38H38V10Z"/><path d="M12 12H16V16Z"/><path d="M30 30H34V34Z"/></svg>'
        extra = '<svg width="10" height="10"><path d="M0 0H10V10Z"/></svg>'*(5+self.extra)
        overlay = '<div style="position:absolute;left:0;top:45px;width:600px;height:130px;background:#fff4"></div>' if self.obstruct else ''
        if self.duplicate:
            overlay+='<div class="tool" onclick="compose.hidden=false">'+icon+'写信</div>'
        self.wfile.write(('''<!doctype html><style>.tool{cursor:pointer;width:110px}input,textarea{display:block;margin:12px}</style>
          <button type="button" id="mail">邮箱</button>
          <section hidden id="inbox">'''+extra+'''<div class="tool" onclick="compose.hidden=false">'''+icon+'''写信</div></section>
          <form id="compose" hidden><input aria-label="收件人"><input aria-label="主题">
          <textarea aria-label="输入正文"></textarea><button type="button" id="send">发送</button></form>
          <script>
          mail.onclick=()=>inbox.hidden=false
          send.onclick=()=>fetch('/receipt',{method:'POST',body:JSON.stringify(
             Array.from(document.querySelectorAll('input,textarea'), e=>e.value))})
          </script>'''+overlay).encode())

    def do_POST(self):
        self.receipts.append(json.loads(self.rfile.read(int(self.headers["Content-Length"]))))
        self.send_response(200)
        self.end_headers()

    def log_message(self,*args):pass


async def test_flow(url,root):
    service.ROOT=root
    fields=dict(recipient="local@example.test",subject="第一次",body="第一段\n\n末段")
    record=dict(id="new-demo",url=url,title="写信",status="RECORDING",guidedTask="new",
                fieldHashes=guided_hashes(fields),runs=[],published=[],binding={"workflowId":"test","stepId":"mail"})
    folder=service.folder(record)
    folder.mkdir(parents=True)
    cap=Capture(folder)
    stop=asyncio.Event()
    async with async_playwright() as pw:
        opts={"headless":True}
        if os.getenv("MANUAL_RECORDER_EXECUTABLE"):opts["executable_path"]=os.environ["MANUAL_RECORDER_EXECUTABLE"]
        ctx=await pw.chromium.launch_persistent_context(str(folder/"demo-profile"),**opts)
        try:
            page=ctx.pages[0]
            await install_guide(cap,page,url,stop)
            await page.goto(url)
            await button(cap.assist,"start")
            (folder/"guided-fields.json").write_text(json.dumps(fields))
            (folder/"capture-command.json").write_text('{"id":"fresh"}')
            assert await wait_for_recording_start(folder,ctx,page,url,stop,cap)
            await asyncio.sleep(.45)
            for selector in ["#mail",".tool svg","input:first-child","input:nth-child(2)","textarea","#send"]:
                await page.locator(selector).wait_for(timeout=3000)
                box=await page.locator(selector).bounding_box()
                await page.mouse.click(box["x"]+5,box["y"]+6)
                await asyncio.sleep(.55)
            assert Mail.receipts==[list(fields.values())],Mail.receipts
            await button(cap.assist,"finish")
            assert cap.assist.mode=="confirm",cap.assist.message
            await button(cap.assist,"accept")
            assert stop.is_set()
        finally:
            await ctx.close()
    service.archive_staging(record)
    service.adapt_capture(record)
    assert record["status"]=="DRAFT",record.get("error")
    key=record["recording"]["componentHash"]
    archive=root/"recordings"
    script=archive/(key+".py")
    stored=archive/(key+".json")
    digest=hashlib.sha256(script.read_bytes()).hexdigest()
    print("saved",key[:12],record["program"]["steps"][2]["targetSource"],flush=True)
    for i in range(3):
        Mail.extra=i
        restored=json.loads(stored.read_text())
        assert restored["hash"]==hash_program(restored)==key
        assert restored["nativeSource"] in script.read_text()
        values=dict(recipient="new@example.test",subject=f"新主题{i}",body=f"新正文{i}")
        params={p["name"]:values[p["workflowField"]] for p in restored["parameters"]}
        async def ready(page):return page.url==url
        result=await replay(restored,params,{},root/f"new-profile-{i}",lambda _:None,
                            headless=True,prepare_wait=ready)
        print("run",i,result["status"],result.get("error"),result["entries"][2].get("contextResolution"),flush=True)
        assert result["status"]=="AWAITING_BUSINESS_REVIEW" and result["submission"]=="DISPATCHED"
        assert len(Mail.receipts)==i+2 and Mail.receipts[-1]==list(values.values())
        assert hashlib.sha256(script.read_bytes()).hexdigest()==digest and hash_program(restored)==key
    for scenario,reason in [("duplicate","多个相同"),("obstruct","遮挡")]:
        setattr(Mail,scenario,True)
        try:
            result=await replay(json.loads(stored.read_text()),params,{},root/scenario,lambda _:None,
                                headless=True,prepare_wait=ready)
            assert result["submission"]=="NOT_STARTED" and result["status"]=="FAILED",result
            assert reason in result["error"] and len(Mail.receipts)==4,result["error"]
            print("PASS: blocked before click",scenario,flush=True)
        finally:
            setattr(Mail,scenario,False)
    print("PASS: fresh demonstration, persisted native script unchanged, three independent replays",flush=True)


if __name__=="__main__":
    with ThreadingHTTPServer(("127.0.0.1",0),Mail) as server,tempfile.TemporaryDirectory() as tmp:
        threading.Thread(target=server.serve_forever,daemon=True).start()
        asyncio.run(test_flow(f"http://127.0.0.1:{server.server_port}/",Path(tmp)))
