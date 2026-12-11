"""Real Chromium, real Codegen, isolated local rich editor and guided handoff."""
import asyncio
from unittest.mock import patch
import hashlib
import json
import os
import tempfile
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from playwright.async_api import async_playwright
from app.manual_recorder.capture_worker import Capture, install_guide, wait_for_recording_start
from app.manual_recorder.program import import_codegen
from app.manual_recorder.engine import replay
from app.manual_recorder.field_text import observed_text_matches
from app.manual_recorder.page_assist import PageAssist

class Site(BaseHTTPRequestHandler):
    receipts = []

    def do_GET(self):
        self.send_response(200)
        self.send_header("Content-Type","text/html; charset=utf-8")
        self.end_headers()
        self.wfile.write("""<!doctype html><meta charset="utf-8"><style>
          input,div{display:block;margin:14px;padding:10px;border:1px solid gray;width:320px}
          #editor{white-space:pre-wrap;min-height:80px}</style>
          <input id="to" aria-label="收件人">
          <input id="memo" aria-label="说明">
          <input id="keep" aria-label="主题" value="不要覆盖">
          <div id="editor" contenteditable="true" aria-label="输入正文"></div>
          <button id="extra" type="button">手工调整</button>
          <button id="send" type="button" aria-label="发送"><svg width="30" height="30"><rect width="30" height="30"/></svg></button>
          <button id="receipt" type="button">查看回执</button>
          <script>
          send.onclick=()=>fetch('/receipt',{method:'POST',body:JSON.stringify(
            [document.querySelector('#to').value,memo.value,Array.from(editor.childNodes,row=>row.textContent).join("\\n"),keep.value])})
          </script>""".encode())

    def do_POST(self):
        self.receipts.append(json.loads(self.rfile.read(int(self.headers["Content-Length"]))))
        self.send_response(200)
        self.end_headers()

    def log_message(self,*args):pass


async def button(ui, action):
    for _ in range(40):
        if ui.current in ui.contexts:
            res=await ui.cdp.send("Runtime.evaluate",{"contextId":ui.current,"returnByValue":True,
                "expression":"""(()=>{let b=__nexusUI.shadow.querySelector('[data-cmd="%s"]');
                    if(!b)return;let r=b.getBoundingClientRect();return [r.x+r.width/2,r.y+r.height/2]})()"""%action})
            pos=res["result"].get("value")
            if pos:
                await ui.page.mouse.click(*pos)
                await asyncio.sleep(.38)
                return
        await asyncio.sleep(.1)
    raise AssertionError((action,ui.mode,ui.message,ui.contexts,ui.current))


async def main(url,folder):
    fields={"recipient":"test@example.test","subject":"本周简报","body":"第一行\n\n第二行  有空格\n\n\n末行"}
    async with async_playwright() as pw:
        opts={"headless":True}
        if os.getenv("MANUAL_RECORDER_EXECUTABLE"):opts["executable_path"]=os.environ["MANUAL_RECORDER_EXECUTABLE"]
        ctx=await pw.chromium.launch_persistent_context(str(folder/"profile"),**opts)
        page=ctx.pages[0]
        stop=asyncio.Event()
        cap=Capture(folder)
        await install_guide(cap,page,url,stop)
        ui=cap.assist
        await page.goto(url)
        assert await page.evaluate("typeof window.__nexusDispatch==='undefined' && !document.querySelector('nexus-assist').shadowRoot")
        async def panel():
            res=await ui.cdp.send("Runtime.evaluate", {"contextId":ui.current,
                "expression":"__nexusUI.shadow.querySelector('.card').innerText","returnByValue":True})
            return res["result"]["value"]
        await asyncio.sleep(.35)
        assert "再点「写信」" in await panel()
        await button(ui,"start")
        assert json.loads((folder/"page-request.json").read_text())["action"]=="start"
        (folder/"guided-fields.json").write_text(json.dumps(fields))
        (folder/"capture-command.json").write_text('{"id":"local"}')
        assert await wait_for_recording_start(folder,ctx,page,url,stop,cap)
        await asyncio.sleep(.45)
        async def click(selector):
            box=await page.locator(selector).bounding_box()
            await page.mouse.click(box["x"]+10,box["y"]+10)
            await asyncio.sleep(.65)
        await button(ui,"finish")
        assert ui.mode=="incomplete" and "正文" in ui.message
        await button(ui,"back")
        await button(ui,"fold")
        await button(ui,"open")
        await click("#to")
        assert await page.input_value("#to")==fields["recipient"],(ui.message,cap.actions)
        await click("#memo")
        if os.getenv("GUIDE_SCREENSHOT"):
            await page.screenshot(path=os.environ["GUIDE_SCREENSHOT"])
        await button(ui,"fill:subject")
        assert await page.input_value("#memo")==fields["subject"],ui.message
        await click("#keep")
        assert await page.input_value("#keep")=="不要覆盖"
        assert "正文 待记录" in await panel() and "收件人 已记录" in await panel()
        # Pause the readback deliberately so a real pointer click arrives in
        # the gap between the browser mutation and asynchronous verification.
        entered,release=asyncio.Event(),asyncio.Event()
        async def delayed(target,text):
            entered.set()
            await asyncio.wait_for(release.wait(),4)
            return await observed_text_matches(target,text)
        with patch("app.manual_recorder.page_assist.observed_text_matches",delayed):
            await click("#editor")
            await asyncio.wait_for(entered.wait(),2)
            await click("#editor > div:nth-of-type(2)")
            assert cap.actions[-2].get("pending") and cap.actions[-1]["action"]=="click"
            release.set()
            await asyncio.sleep(.45)
        editor=page.locator("#editor")
        assert await observed_text_matches(editor,fields["body"]),ui.message
        assert not await observed_text_matches(editor,fields["body"].replace("\n\n","\n"))
        assert not await observed_text_matches(editor,fields["body"].replace("第二行",""))
        assert not await observed_text_matches(editor,fields["body"].replace("  "," "))
        await page.add_style_tag(content="#editor{white-space:normal}")
        assert await observed_text_matches(editor,fields["body"])
        assert "正文 已记录" in await panel() and "待记录" not in await panel()
        await click("#keep")
        await button(ui,"pause")
        await click("#extra")
        await button(ui,"resume")
        await click("#send rect")
        await click("#receipt")
        await button(ui,"finish")
        assert "已发送" in await panel(),(ui.message,cap.sidecar.read_text()[:220])
        await button(ui,"accept")
        assert stop.is_set()
        assert json.loads((folder/"page-request.json").read_text())["action"]=="accept"
        await ctx.close()
    raw=cap.raw.read_text()
    print(raw,flush=True)
    assert "手工调整" not in raw and "Nexus" not in raw and raw.count(".fill(")==3
    assert len(Site.receipts)==1
    program=import_codegen(raw,url,"本地示范",json.loads(cap.sidecar.read_text()),
        field_hashes={k:hashlib.sha256(v.encode()).hexdigest() for k,v in fields.items()})
    assert [p.get("workflowField") for p in program["parameters"]]==list(fields)
    assert program["submitStep"]==program["steps"][-2]["id"]
    assert program["steps"][-2]["submitKind"]=="send"
    assert "第二行" not in program["nativeBody"]
    assert "查看回执" in program["nativeBody"]
    pauses=[]
    async def assist(msg):pauses.append(msg)
    async def login(page):
        seen=[]
        async def handle(action,data):seen.append(action)
        ui=PageAssist(page,url,handle)
        ui.mode="loginReplay"
        await ui.install()
        await button(ui,"run")
        assert seen==["run"]
        await ui.show("running")
        await page.reload()
        await asyncio.sleep(.3)
        await ui.show("review")
        await button(ui,"accept")
        assert seen==["run","accept"]
        return True
    fresh=["fresh@example.test","新主题","新正文\n\n第二段  空格"]
    result=await replay(program,dict(zip([p["name"] for p in program["parameters"]],fresh)),{},
        folder/"profile",lambda state:None,headless=True,prepare_wait=login,assist=assist)
    assert result["status"]=="AWAITING_BUSINESS_REVIEW",result
    assert result["submission"]=="DISPATCHED"
    assert len(pauses)==1 and len(Site.receipts)==2 and Site.receipts[-1]==fresh+["不要覆盖"],(pauses,Site.receipts)
    # Keep a matching selector but replace the submit action during replay.
    from app.manual_recorder.context_evidence import source_hash
    changed=f"def run(playwright):\n    page.goto({url!r})\n    page.locator('#send').click()\n"
    proof={"guided":True,"sourceHash":source_hash(changed),"actions":[
        {"line":3,"action":"click","before":[{"chain":[]}],"submit":"send",
         "submitLabelHash":source_hash("立即发送")}]}
    mismatch=import_codegen(changed,url,"控件变化",proof)
    stopped=await replay(mismatch,{},{},folder/"profile",lambda state:None,headless=True)
    assert stopped["status"]=="FAILED" and stopped["submission"]=="NOT_STARTED",stopped
    assert "控件与示范不一致" in stopped["error"] and len(Site.receipts)==2
    print("PASS: changed control blocked before dispatch")
    print("PASS: isolated controls, typed bindings, native rich text, manual checkpoint, reload, exactly one submission per run")

if __name__=="__main__":
    with ThreadingHTTPServer(("127.0.0.1",0),Site) as server,tempfile.TemporaryDirectory() as tmp:
        threading.Thread(target=server.serve_forever,daemon=True).start()
        asyncio.run(main(f"http://127.0.0.1:{server.server_port}/",Path(tmp)))
