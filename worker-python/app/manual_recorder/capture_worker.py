"""Official Playwright programmatic Codegen with a passive context observer.

The pinned Playwright recorder API emits its original generated Python actions.
The observer correlates trusted browser click events; unknown correlation stays
unbound. No remote debugging port, no model, no event-driven execution.
"""
import argparse
import ast
import base64
import asyncio
import json
import os
import secrets
import signal
import time
from pathlib import Path
from .context_evidence import DESCRIBE_JS, normalize_state, source_hash
from .login_prepare import ready_business_page
from .program import origin

INIT = """(() => {
 const describe = """+DESCRIBE_JS+""";
 const send=window.__nexusCaptureEvidence; const nonce=__NEXUS_NONCE__;
 let seq=0;
 window.addEventListener('click', e => {
   if (!e.isTrusted || ![1,2].includes(e.detail)) return;
   const path=e.composedPath().filter(x=>x instanceof Element).slice(0,6);
   if (!path.length || path.some(x=>x.matches('input[type=password],input[autocomplete=one-time-code]'))) return;
   const id=String(++seq)+':'+String(performance.timeOrigin);
   const before=path.map(describe);
   send({nonce,kind:'before',id,detail:e.detail,before}).catch(()=>{});
   setTimeout(()=>send({nonce,kind:'after',id,after:path.map(describe)}).catch(()=>{}),250);
 },true);
})()"""

class Capture:
    def __init__(self,folder):
        self.folder=folder
        self.raw=folder/"codegen-private.py"
        self.sidecar=folder/"context-private.json"
        self.actions=[]
        self.gaps=[]
        self.nonce=secrets.token_urlsafe(32)
        self.pending={}
        self.events={}
    def observer(self,source,data):
        if not isinstance(data,dict) or data.get("nonce")!=self.nonce or source["frame"]!=source["page"].main_frame:return
        guid=source["page"]._impl_obj._guid
        key=(guid,str(data.get("id",""))[:100])
        if data.get("kind")=="before" and len(self.events)<1000 and data.get("detail") in {1,2}:
            raw=data.get("before",[])
            if not isinstance(raw,list):return
            before=[s for v in raw[:6] if (s:=normalize_state(v))]
            if not before:return
            event={"key":key,"detail":data["detail"],"before":before,"after":None,"time":time.monotonic()}
            self.events[key]=event;self.pending.setdefault(guid,[]).append(event)
        elif data.get("kind")=="after" and key in self.events:
            raw=data.get("after",[])
            if not isinstance(raw,list):return
            self.events[key]["after"]=[s for v in raw[:6] if (s:=normalize_state(v))]
            self.flush()
    def on_recorder(self,event):
        if event.get("event")=="signalAdded":
            name=event.get("data",{}).get("signal",{}).get("name")
            if name and name!="navigation":
                self.gaps.append(name if name in {"popup","download","dialog"} else "other")
                self.flush()
            return
        if event.get("event") not in {"actionAdded","actionUpdated"}:return
        data=event.get("data",{});a=data.get("action",{});frame=data.get("frame",{})
        code=event.get("code")
        if not isinstance(code,str) or not code.strip():return
        proof=None
        if a.get("name")=="click" and not frame.get("framePath") and a.get("clickCount") in {1,2}:
            guid=frame.get("pageGuid")
            # Same page, event order, exact click detail, bounded arrival time.
            # If multiple plausible events remain, do not attach any proof.
            pending=self.pending.pop(guid,[])
            candidates=[x for x in pending if x["detail"]==a["clickCount"] and time.monotonic()-x["time"]<2]
            if len(candidates)==1:proof=candidates[0]
        entry={"code":code,"action":a.get("name"),"clickCount":a.get("clickCount"),"proof":proof}
        if event["event"]=="actionUpdated" and self.actions:
            old=self.actions[-1]
            if old["action"]=="click" and entry["action"]=="click" and entry["clickCount"]==2:
                first=old.get("proof")
                if first and proof and first["before"][0]["chain"]==proof["before"][0]["chain"]:
                    entry["firstProof"]=first
                else:entry["proof"]=None
            self.actions[-1]=entry
        else:self.actions.append(entry)
        self.flush()
    def flush(self):
        if not self.actions:return
        lines=["import re","from playwright.sync_api import Playwright, sync_playwright","",
               "def run(playwright: Playwright):","    browser = playwright.chromium.launch(headless=False)",
               "    context = browser.new_context()","    page = context.new_page()"]
        proofs=[]
        for entry in self.actions:
            code=entry["code"];line=len(lines)+1;lines.extend(code.splitlines())
            if entry.get("files"):
                proofs.append({"line":line,"action":"set_input_files","files":entry["files"]})
            proof=entry.get("proof")
            if proof and entry.get("action")=="click":
                first=entry.get("firstProof",proof)
                proofs.append({"line":line,"action":"dblclick" if entry["clickCount"]==2 else "click",
                               "before":first["before"],"after":proof.get("after")})
        source="\n".join(lines)+"\n"
        manifest={"version":1,"sourceHash":source_hash(source),"actions":proofs,"gaps":self.gaps}
        self._write(self.raw,source)
        self._write(self.sidecar,json.dumps(manifest,ensure_ascii=False))
    def _write(self,path,value):
        tmp=path.with_suffix(path.suffix+".tmp")
        tmp.write_text(value);tmp.chmod(0o600);tmp.replace(path)

async def attach(context,capture,existing_page=None):
    await context.expose_binding("__nexusCaptureEvidence",capture.observer)
    init=INIT.replace("__NEXUS_NONCE__",json.dumps(capture.nonce))
    await context.add_init_script(init)
    if existing_page is not None:
        await existing_page.evaluate(init)
    context._impl_obj._channel.on("recorderEvent",capture.on_recorder)
    await context._impl_obj._channel.send("enableRecorder",None,{"language":"python","mode":"recording","recorderMode":"api","handleSIGINT":False})

async def attach_files(page,capture,files,entry):
    """Bind the explicitly approved files only to this demonstration, after login."""
    remaining=list(files)
    lock=asyncio.Lock()
    async def choose(chooser):
        async with lock:
            try:
                frame=await chooser.element.owner_frame()
                if (not remaining or chooser.page!=page or frame is None
                    or origin(page.url)!=origin(entry) or origin(frame.url)!=origin(entry)):
                    raise ValueError("网页与本轮授权不一致，或附件已经选择")
                n=len(remaining) if chooser.is_multiple() else 1
                batch=remaining[:n]
                del remaining[:n]
                names=[item["name"] for item in batch]
                start=len(capture.actions)
                await chooser.set_files(batch,timeout=10000)
                # Codegen can emit fill(C:\fakepath\...) for FilePayload. Anchor
                # the conversion to the exact event observed during set_files.
                for _ in range(30):
                    candidates=[]
                    for action in capture.actions[start:]:
                        call=ast.parse(action["code"].strip()).body[0].value
                        if not isinstance(call,ast.Call) or not isinstance(call.func,ast.Attribute):continue
                        if call.func.attr=="set_input_files" or (call.func.attr=="fill" and call.args
                            and isinstance(call.args[0],ast.Constant) and call.args[0].value=="C:\\fakepath\\"+names[0]):
                            candidates.append(action)
                    if len(candidates)==1:break
                    await asyncio.sleep(.05)
                if len(candidates)!=1:raise ValueError("没有唯一的上传操作记录")
                candidates[0]["files"]=names
                capture.flush()
            except Exception:
                capture.gaps.append("unconfirmed-upload")
                capture.flush()
                capture._write(capture.folder/"upload-error.txt","未能核对附件操作。请检查网页上的文件，避免重复提交。")
    page.on("filechooser",choose)

async def wait_for_recording_start(folder,context,page,url,stop,cap):
    """No Codegen/observer is attached while the human prepares the session."""
    status=folder/"capture-status.json";command=folder/"capture-command.json"
    def report(value):cap._write(status,json.dumps(value,ensure_ascii=False))
    report({"state":"PREPARE","ready":True})
    while not stop.is_set():
        if command.exists():
            try:
                message=json.loads(command.read_text());command.unlink(missing_ok=True)
                cid=message["id"]
                business=await ready_business_page(page,url)
            except (OSError,ValueError,KeyError) as exc:
                report({"state":"PREPARE","ready":True,"id":locals().get("cid"),"error":str(exc) if isinstance(exc,ValueError) else "登录准备尚未完成"})
            else:
                try:
                    # Record the actual business URL, not authentication history.
                    cap.actions.append({"code":"    page.goto("+repr(business)+")","action":"navigate","proof":None})
                    pending=folder/"guided-files.json"
                    if pending.exists():
                        try:
                            batch=json.loads(pending.read_text())
                        finally:
                            pending.unlink(missing_ok=True)
                        for item in batch:item["buffer"]=base64.b64decode(item["buffer"],validate=True)
                        await attach_files(page,cap,batch,business)
                    await attach(context,cap,existing_page=page)
                    cap.flush()
                except Exception:
                    report({"state":"ERROR","ready":False,"id":cid,"error":"业务录制启动失败；请重新打开页面"})
                    return False
                report({"state":"RECORDING","ready":True,"id":cid,"businessUrl":business})
                return True
        try:await asyncio.wait_for(stop.wait(),.2)
        except asyncio.TimeoutError:pass
    return False

async def main(folder,url,prepare=False):
    from playwright.async_api import async_playwright
    stop=asyncio.Event();loop=asyncio.get_running_loop()
    for sig in (signal.SIGINT,signal.SIGTERM):loop.add_signal_handler(sig,stop.set)
    async with async_playwright() as pw:
        options={"headless":False,"no_viewport":True,"handle_sigint":False,"handle_sigterm":False}
        if os.environ.get("MANUAL_RECORDER_CHANNEL"):options["channel"]=os.environ["MANUAL_RECORDER_CHANNEL"]
        if os.environ.get("MANUAL_RECORDER_EXECUTABLE"):options["executable_path"]=os.environ["MANUAL_RECORDER_EXECUTABLE"]
        context=await pw.chromium.launch_persistent_context(str(folder/"profile"),**options)
        cap=Capture(folder)
        try:
            context.on("close",lambda *_:stop.set())
            page=context.pages[0] if context.pages else await context.new_page()
            page.on("close",lambda *_:stop.set())
            if prepare:
                try:await page.goto(url,wait_until="domcontentloaded")
                except Exception:pass
                if not await wait_for_recording_start(folder,context,page,url,stop,cap):return
            else:
                await attach(context,cap)
                await page.goto(url)
            await stop.wait()
        finally:
            cap.flush()
            try:await context.close()
            except Exception:pass

if __name__=="__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("--folder",required=True,type=Path);parser.add_argument("--url",required=True)
    parser.add_argument("--prepare",action="store_true")
    args=parser.parse_args();asyncio.run(main(args.folder,args.url,args.prepare))
