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
from . import downloads
from .icon_target import CAPTURE_ICON, recorded_icon
from .click_intent import CLICK_INTENT
from .context_evidence import DESCRIBE_JS, normalize_state, source_hash
from .login_prepare import ready_business_page
from .program import origin, import_codegen, guided_hashes, check_guided_inputs

INIT = """(() => {
 const describe = """+DESCRIBE_JS+""";
 const icon = """+CAPTURE_ICON+""";
 const intent = """+CLICK_INTENT+""";
 const send=window.__nexusCaptureEvidence; const nonce=__NEXUS_NONCE__;
 let seq=0;
 window.addEventListener('contextmenu',e=>{
   if (!e.isTrusted) return;
   const el=e.composedPath()[0];
   if(el instanceof HTMLImageElement) send({nonce,kind:'image-menu',url:el.currentSrc,key:("""+downloads.IMAGE_KEY+""")(el)}).catch(()=>{});
 },true);
 window.addEventListener('click', e => {
   if (!e.isTrusted || ![1,2].includes(e.detail)) return;
   const path=e.composedPath().filter(x=>x instanceof Element).slice(0,6);
   if (!path.length || path[0].localName==='nexus-assist' || path.some(x=>x.matches('input[type=password],input[autocomplete=one-time-code]'))) return;
   const id=String(++seq)+':'+String(performance.timeOrigin);
   const before=path.map(describe);
   const evidence = e.detail===1 && !e.shiftKey && !e.ctrlKey && !e.altKey && !e.metaKey
       && e.button===0 ? intent(path[0]) : {}
   send({nonce,kind:'before',id,detail:e.detail,before,icon:icon(e,path[0]),...evidence}).catch(()=>{});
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
        self.paused=False
        self.writing=None
        self.assist=None
        self.nonce=secrets.token_urlsafe(32)
        self.pending={}
        self.events={}
        self.download_signals=[]
        self.download_events=[]
        self.download_jobs=set()
        self.menu_images={}
        self.download_page=None

    def download_started(self, download):
        if self.paused or download.page != self.download_page:
            return
        page=download.page
        guid=page._impl_obj._guid
        try:
            if origin(page.url) != self.download_scope:
                raise ValueError("下载页面已离开授权网站")
        except ValueError:
            self.gaps.append("download-origin")
            self.flush()
            return
        menu=self.menu_images.pop(guid, {})
        event={"guid":guid, "image":menu.get("url")==download.url, "imageKey":menu.get("key")}
        self.download_events.append(event)
        async def store():
            try:
                batch=downloads.current_batch(self.folder) or downloads.new_batch(self.folder)
                event["item"]=await downloads.save_download(batch,download)
            except Exception:
                event["failed"]=True
            self.flush()
        job=asyncio.create_task(store())
        self.download_jobs.add(job)
        job.add_done_callback(self.download_jobs.discard)
        self.flush()

    def download_proofs(self):
        proofs={}
        gaps=[]
        for index in range(max(len(self.download_events),len(self.download_signals))):
            if index>=len(self.download_events) or index>=len(self.download_signals):
                gaps.append("download-unmatched")
                continue
            event=self.download_events[index]
            signal=self.download_signals[index]
            candidates=[a for a in self.actions if a.get("time",float("inf"))<=signal["time"]]
            action=candidates[-1] if candidates else {}
            right=action.get("button")=="right"
            valid=(action.get("guid")==signal["guid"]==event["guid"] and action.get("frame")==signal["frame"] and
                   action.get("action") in {"click","press","dblclick"} and
                   signal["time"]-action["time"] <= (60000 if right else 5000) and
                   (not right or event["image"]) and event.get("item"))
            if not valid or id(action) in proofs:
                gaps.append("download-failed" if event.get("failed") else "download-unmatched")
                continue
            proofs[id(action)]={"mode":"image" if right else "event","name":event["item"]["name"]}
            if right and event.get("imageKey"):
                proofs[id(action)]["imageKey"]=event["imageKey"]
        return proofs,gaps
    def observer(self,source,data):
        if not isinstance(data,dict) or data.get("nonce")!=self.nonce or source["frame"]!=source["page"].main_frame:return
        guid=source["page"]._impl_obj._guid
        if data.get("kind")=="image-menu" and not self.paused:
            self.menu_images[guid]={"url":data.get("url"),"key":downloads.image_fingerprint(data.get("key"))}
            return
        key=(guid,str(data.get("id",""))[:100])
        if data.get("kind")=="before" and len(self.events)<1000 and data.get("detail") in {1,2}:
            raw=data.get("before",[])
            if not isinstance(raw,list):return
            before=[s for v in raw[:6] if (s:=normalize_state(v))]
            if not before:return
            event={"key":key,"detail":data["detail"],"before":before,"after":None,"time":time.monotonic()}
            point=recorded_icon(data.get("icon"))
            if point:event["icon"]=point
            depth=data.get("editorDepth")
            if type(depth) is int and 0<=depth<len(before) and before[depth].get("active"):
                event["editor"]=before[depth]["chain"]
            if data.get("submit") in ("form","submit","send"):
                event["submit"]=data["submit"]
                # Only the digest of the short control label leaves this handler.
                event["submitLabelHash"]=source_hash(data.get("action",""))
            self.events[key]=event;self.pending.setdefault(guid,[]).append(event)
        elif data.get("kind")=="after" and key in self.events:
            raw=data.get("after",[])
            if not isinstance(raw,list):return
            self.events[key]["after"]=[s for v in raw[:6] if (s:=normalize_state(v))]
            self.flush()
    def begin_fill(self, key, selector, text, editor):
        # Reserve the position before Playwright dispatches DOM events. Keep
        # the unverified action out of the archived Python until readback.
        slot={"action":"fill","field":key,"editor":editor,"pending":True,
              "code":f"    page.locator({selector!r}).fill({text!r})"}
        self.actions.append(slot)
        self.writing=(slot,text)
        return slot

    def end_fill(self,slot,verified):
        self.writing=None
        if verified:
            del slot["pending"]
        else:
            self.actions.remove(slot)
        self.flush()

    def on_recorder(self,event):
        if self.paused:return
        if event.get("event")=="signalAdded":
            name=event.get("data",{}).get("signal",{}).get("name")
            if name=="download":
                data=event["data"]
                self.download_signals.append({"guid":data["frame"]["pageGuid"],"frame":data["frame"].get("framePath"),"time":data["timestamp"]})
                self.flush()
            elif name and name!="navigation":
                self.gaps.append(name if name in {"popup","download","dialog"} else "other")
                self.flush()
            return
        if event.get("event") not in {"actionAdded","actionUpdated"}:return
        data=event.get("data",{});a=data.get("action",{});frame=data.get("frame",{})
        if self.writing and a.get("name")=="fill":
            slot, expected = self.writing
            # Codegen reads rendered innerText, including extra BR line breaks.
            # Deduplicate only the immediate echo. The verified slot retains
            # the exact input and later user actions keep their own positions.
            if (self.actions[-1] is slot and isinstance(a.get("text"),str)
                    and a["text"].split()==expected.split()):
                return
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
        entry={"guid":frame.get("pageGuid"),"frame":frame.get("framePath"),"time":data.get("startTime",0),"button":a.get("button"),"code":code,"action":a.get("name"),"clickCount":a.get("clickCount"),"proof":proof}
        if event["event"]=="actionUpdated" and self.actions and not self.actions[-1].get("manualAfter") and not self.actions[-1].get("field"):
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
        proofs=[];manual=[];fields={};editors={}
        # A crash during a fill must never publish the suffix without its input.
        incomplete=False
        download_actions,download_gaps=self.download_proofs()
        download_lines={}
        for entry in self.actions:
            if entry.get("pending"):
                incomplete=True
                break
            code=entry["code"];line=len(lines)+1;lines.extend(code.splitlines())
            if id(entry) in download_actions:download_lines[str(line)]=download_actions[id(entry)]
            if entry.get("manualAfter"):manual.append(line)
            if entry.get("field"):fields[str(line)]=entry["field"]
            if entry.get("editor"):editors[str(line)]=entry["editor"]
            if entry.get("files"):
                proofs.append({"line":line,"action":"set_input_files","files":entry["files"]})
            proof=entry.get("proof")
            if proof and entry.get("action")=="click":
                first=entry.get("firstProof",proof)
                proofs.append({"line":line,"action":"dblclick" if entry["clickCount"]==2 else "click",
                               "before":first["before"],"after":proof.get("after")})
                if entry["clickCount"]==1 and proof.get("icon"):
                    proofs[-1]["icon"]=proof["icon"]
                if self.assist and entry["clickCount"]==1:
                    for key in ("editor","submit","submitLabelHash"):
                        if key in proof:proofs[-1][key]=proof[key]
        source="\n".join(lines)+"\n"
        manifest={"version":1,"sourceHash":source_hash(source),"actions":proofs,"gaps":[*self.gaps,*download_gaps]}
        if download_lines:manifest["downloads"]=download_lines
        if self.assist:manifest["guided"]=True
        if incomplete:manifest["gaps"]=[*self.gaps,"pending-fill"]
        if editors:manifest["editors"]=editors
        if manual:manifest["manualAfter"]=manual
        if fields:manifest["fields"]=fields
        self._write(self.raw,source)
        self._write(self.sidecar,json.dumps(manifest,ensure_ascii=False))
    def _write(self,path,value):
        tmp=path.with_suffix(path.suffix+".tmp")
        tmp.write_text(value);tmp.chmod(0o600);tmp.replace(path)

async def attach(context,capture,existing_page=None):
    if existing_page is not None:
        capture.download_page=existing_page
        capture.download_scope=origin(existing_page.url) if existing_page.url!="about:blank" else None
        existing_page.on("download",capture.download_started)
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
                if capture.paused:
                    if capture.assist:await capture.assist.show(capture.assist.mode,"请先继续示范，再选择附件。",True)
                    return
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
                if capture.assist:
                    capture.assist.files_recorded += len(names)
                    capture.assist.note = (f"还有 {len(remaining)} 个文件，请继续点网页上的添加附件。"
                                           if remaining else f"已记录 {len(files)} 个附件，请核对文件名并等上传完成。")
                    await capture.assist.render()
                capture.flush()
            except Exception:
                if capture.assist:
                    await capture.assist.show("record","未能核对附件，请检查页面，避免重复提交。",True)
                capture.gaps.append("unconfirmed-upload")
                capture.flush()
                capture._write(capture.folder/"upload-error.txt","未能核对附件操作。请检查网页上的文件，避免重复提交。")
    page.on("filechooser",choose)

async def install_guide(cap,page,url,stop):
    from .page_assist import PageAssist
    request=cap.folder/"page-request.json"
    async def handle(action,data):
        if action=="start":
            await ready_business_page(page,url)
            await ui.show("starting")
            cap._write(request,json.dumps({"action":"start"}))
        elif action=="fill":
            await ui.fill(cap,data)
        elif action=="ambiguous":
            await ui.show("record","有多个相似输入框，助手无法确定填在哪一栏。请点具体的空白输入框，暂不要提交。",True)
        elif action=="pause":
            cap.paused=True
            await ui.show("manual")
        elif action=="resume":
            cap.actions[-1]["manualAfter"]=True
            cap.flush()
            cap.pending.clear()
            cap.paused=False
            await ui.show("record","已保留手动步骤。请继续示范。")
        elif action=="finish":
            cap.paused=True
            cap.flush()
            try:
                manifest=json.loads(cap.sidecar.read_text())
                hashes=guided_hashes(ui.fields)
                program=import_codegen(cap.raw.read_text(),url,"示范",manifest,field_hashes=hashes)
                check_guided_inputs(program,manifest,ui.file_count,hashes)
                if not any(s["action"]!="goto" or s.get("manualAfter") for s in program["steps"]):
                    raise ValueError("还没有记录操作，请继续示范。")
            except (ValueError,SyntaxError) as exc:
                reason=str(exc) if isinstance(exc,ValueError) else "录制脚本不完整，请核对实际结果。"
                await ui.show("incomplete",reason,True)
            else:
                await ui.show("confirm")
        elif action=="back":
            cap.paused=False
            await ui.show("record")
        elif action in {"accept","reject"}:
            cap.flush()
            await ui.show("saving")
            cap._write(request,json.dumps({"action":action}))
            stop.set()
    ui=PageAssist(page,url,handle,download_batch=downloads.current_batch(cap.folder))
    await ui.install()
    cap.assist=ui


async def wait_for_recording_start(folder,context,page,url,stop,cap):
    """No Codegen/observer is attached while the human prepares the session."""
    status=folder/"capture-status.json";command=folder/"capture-command.json"
    def report(value):cap._write(status,json.dumps(value,ensure_ascii=False))
    report({"state":"PREPARE","ready":True})
    while not stop.is_set():
        if cap.assist and (folder/"guide-error").exists():
            (folder/"guide-error").unlink(missing_ok=True)
            await cap.assist.show("login","本轮资料未就绪，请检查 Studio 提示。",True)
        if command.exists():
            try:
                message=json.loads(command.read_text());command.unlink(missing_ok=True)
                cid=message["id"]
                business=await ready_business_page(page,url)
            except (OSError,ValueError,KeyError) as exc:
                if cap.assist:await cap.assist.show("login","请确认已登录并返回业务页面。",True)
                report({"state":"PREPARE","ready":True,"id":locals().get("cid"),"error":str(exc) if isinstance(exc,ValueError) else "登录准备尚未完成"})
            else:
                try:
                    # Record the actual business URL, not authentication history.
                    cap.actions.append({"code":"    page.goto("+repr(business)+")","action":"navigate","proof":None})
                    values=folder/"guided-fields.json"
                    if cap.assist and values.exists():
                        cap.assist.fields=json.loads(values.read_text())
                        values.unlink(missing_ok=True)
                    pending=folder/"guided-files.json"
                    if pending.exists():
                        try:
                            batch=json.loads(pending.read_text())
                        finally:
                            pending.unlink(missing_ok=True)
                        for item in batch:item["buffer"]=base64.b64decode(item["buffer"],validate=True)
                        await attach_files(page,cap,batch,business)
                        if cap.assist:
                            cap.assist.file_count=len(batch)
                            cap.assist.note=f"点击网页添加附件，自动选择本轮 {len(batch)} 个文件。"
                    await attach(context,cap,existing_page=page)
                    if cap.assist:await cap.assist.show("record")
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
                if (folder/"guided-ui").exists():
                    await install_guide(cap,page,url,stop)
                try:await page.goto(url,wait_until="domcontentloaded")
                except Exception:pass
                if not await wait_for_recording_start(folder,context,page,url,stop,cap):return
            else:
                await attach(context,cap,existing_page=page)
                cap.download_scope=origin(url)
                await page.goto(url)
            await stop.wait()
        finally:
            if cap.download_jobs:await asyncio.gather(*list(cap.download_jobs),return_exceptions=True)
            cap.flush()
            try:await context.close()
            except Exception:pass

if __name__=="__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("--folder",required=True,type=Path);parser.add_argument("--url",required=True)
    parser.add_argument("--prepare",action="store_true")
    args=parser.parse_args();asyncio.run(main(args.folder,args.url,args.prepare))
