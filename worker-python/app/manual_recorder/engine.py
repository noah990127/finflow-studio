"""Official Codegen subprocess + deterministic Playwright replay.

One isolated profile per component. No model, no eval/exec of recorded code.
Only explicit user-started runs are executed; no automatic repeat on failure.
"""
import asyncio
from contextlib import asynccontextmanager
import json
import os
import re
import signal
import shlex
import subprocess
import sys
import tempfile
import time
import uuid
from pathlib import Path
from . import downloads
from .conditions import wait_until
from .program import origin, canonical_url, resolve, hash_program, SENSITIVE, editing_shortcut, compile_native
from .login_prepare import confirmed_entry, prepared_entry
from .icon_target import resolve_icon
from .click_intent import CLICK_INTENT
from .field_text import observed_text_matches
from .context_evidence import source_hash, DESCRIBE_JS, normalize_state, context_depth, relaxed_context_depth, observed_change


def persist(path, value):
    path.parent.mkdir(parents=True,exist_ok=True,mode=0o700)
    tmp=path.with_suffix(".tmp")
    tmp.write_text(json.dumps(value,ensure_ascii=False,indent=2))
    tmp.chmod(0o600);tmp.replace(path)


class Codegen:
    def __init__(self,folder,url):
        self.folder=folder;self.url=canonical_url(url);self.process=None
        self.raw=folder/"codegen-private.py";self.profile=folder/"profile"
        folder.mkdir(parents=True,exist_ok=True,mode=0o700)
    def start(self,record=True):
        if self.process and self.process.poll() is None:raise ValueError("浏览器窗口正在使用")
        self.profile.mkdir(exist_ok=True,mode=0o700)
        if self.raw.exists():raise ValueError("尚有未归档的录制，请先保留原始文件")
        if record:(self.folder/"context-private.json").unlink(missing_ok=True)
        launcher=shlex.split(os.environ["MANUAL_RECORDER_CLI"]) if os.environ.get("MANUAL_RECORDER_CLI") else [sys.executable,"-m","playwright"]
        if not record or not os.environ.get("MANUAL_RECORDER_CLI"):
            # Same browser through login preparation and later recording.
            for name in ("capture-status.json","capture-command.json"):(self.folder/name).unlink(missing_ok=True)
            args=[sys.executable,"-m","app.manual_recorder.capture_worker","--folder",str(self.folder),"--url",self.url]
            if not record:args.append("--prepare")
            self.process=subprocess.Popen(args,
                                          stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL,start_new_session=True,umask=0o077)
            return
        args=[*launcher,"codegen" if record else "open",
              "--browser","chromium","--user-data-dir",str(self.profile)]
        if record:args.extend(["--target","python","--output",str(self.raw)])
        channel=os.environ.get("MANUAL_RECORDER_CHANNEL")
        if channel:args.extend(["--channel",channel])
        args.append(self.url)
        self.process=subprocess.Popen(args,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL,start_new_session=True,umask=0o077)
    def preparation_status(self):
        try:return json.loads((self.folder/"capture-status.json").read_text())
        except (OSError,ValueError):return {}
    def begin_recording(self):
        if not self.process or self.process.poll() is not None:raise ValueError("业务浏览器未打开")
        state=self.preparation_status()
        if state.get("state")=="RECORDING":return state["businessUrl"]
        if state.get("state")!="PREPARE" or not state.get("ready"):raise ValueError("业务页面正在准备，请稍候")
        cid=str(uuid.uuid4())
        persist(self.folder/"capture-command.json",{"id":cid})
        deadline=time.monotonic()+12
        while time.monotonic()<deadline:
            if self.process.poll() is not None:raise ValueError("业务浏览器已关闭")
            state=self.preparation_status()
            if state.get("id")==cid:
                if state.get("state")=="RECORDING":return state["businessUrl"]
                if state.get("error"):raise ValueError(state["error"])
            time.sleep(.1)
        raise ValueError("开始录制尚未确认，请稍候再查看")
    def stop(self):
        if self.process and self.process.poll() is None:
            # Codegen writes generated source whenever its recorder changes;
            # never import a still-running file.
            try:os.killpg(self.process.pid,signal.SIGINT);self.process.wait(timeout=8)
            except ProcessLookupError:pass
            except subprocess.TimeoutExpired:
                try:os.killpg(self.process.pid,signal.SIGTERM);self.process.wait(timeout=5)
                except ProcessLookupError:pass
                except subprocess.TimeoutExpired:
                    os.killpg(self.process.pid,signal.SIGKILL);self.process.wait()
        self.process=None
    def take_source(self):
        if self.process and self.process.poll() is None:raise ValueError("请先结束录制")
        if not self.raw.exists() or not self.raw.stat().st_size:
            raise ValueError("Codegen 尚未产生录制文件，请确认浏览器与 Inspector 正常启动")
        # Reading is not destructive. The service archives the original bytes
        # before deleting the staging copy or invoking the converter.
        return self.raw.read_bytes().decode("utf-8")


# Loading a business page is not the same operation as submitting to a
# different business system. Permit ordinary browser subresource reads while
# preserving the recorded site's navigation and business-request scope.
READ_RESOURCES=frozenset({"script","stylesheet","image","font","media","fetch","xhr"})
CONTROL_TIMEOUT_MS=8000

def request_allowed(scope,url,method,resource_type,navigation=False,top_level=True):
    try:destination=origin(url)
    except ValueError:return False
    if destination==scope:return True
    if method.upper() not in {"GET","HEAD"} or (scope[0]=="https" and destination[0]!="https"):
        return False
    # Ordinary browser reads (including CORS-governed fetch/XHR) and embedded
    # documents may load. Never grant cross-site writes or top-level navigation.
    if navigation:return resource_type=="document" and not top_level
    return resource_type in READ_RESOURCES

async def install_resource_guard(context,scope,*,read_only=False):
    async def guard(route):
        request=route.request
        navigation=request.is_navigation_request()
        top_level=True
        if navigation:
            try:top_level=request.frame.parent_frame is None
            except Exception:pass  # uncertain frame: fail closed for cross-site document
        if read_only and request.method.upper() not in {"GET","HEAD"}:
            await route.abort()
            return
        if request_allowed(scope,request.url,request.method,request.resource_type,navigation,top_level):
            await route.continue_()
        else:
            await route.abort()
    await context.route("**/*",guard)

async def wait_for_unique(locator,timeout=CONTROL_TIMEOUT_MS):
    from playwright.async_api import expect
    # Unlike Locator.count(), the assertion retries until the page's async
    # rendering reaches a unique match. Do not guess or click an ambiguous node.
    try:await expect(locator).to_have_count(1,timeout=timeout)
    except AssertionError:
        count=await locator.count()
        if count==0:raise ValueError(f"等待 {timeout/1000:g} 秒后控件仍未出现") from None
        if count!=1:raise ValueError(f"等待 {timeout/1000:g} 秒后仍匹配 {count} 个控件，定位不唯一") from None
        # It appeared at the timeout boundary; actual Playwright action will
        # still enforce strictness and actionability.
    await locator.wait_for(state="attached",timeout=timeout)


async def resolve_recorded_control(locator,step,receipt,timeout=CONTROL_TIMEOUT_MS):
    proof=step.get("contextEvidence")
    if not proof or not proof.get("before"):
        try:await wait_for_unique(locator,timeout)
        except ValueError as exc:
            if "定位不唯一" in str(exc):raise ValueError(str(exc)+"；原录制没有可用的目标上下文，未点击") from None
            raise
        return locator
    # Every ambiguous candidate must match anchored observed ancestry. If the
    # original target is unique, still require evidence when it was captured.
    # Use an ElementHandle only after unique proof to avoid ordinal drift.
    import time
    from playwright.async_api import Error as PlaywrightError
    deadline=time.monotonic()+timeout/1000
    last_count=0;last_matches=0
    while time.monotonic()<deadline:
        try:handles=await locator.element_handles()
        except PlaywrightError as exc:
            if "Execution context was destroyed" not in str(exc) and "Cannot find context" not in str(exc):
                raise
            # A client-side navigation replaced the document mid-query.
            # Re-query within the same bounded control wait; no action occurred.
            await asyncio.sleep(.15)
            continue
        last_count=len(handles);matches=[];relaxed=[]
        try:
            for handle in handles[:100]:
                live=normalize_state(await handle.evaluate(DESCRIBE_JS))
                depth=context_depth(proof["before"],live)
                if depth is not None:matches.append((handle,depth))
                else:
                    weak=relaxed_context_depth(proof["before"],live)
                    if weak is not None:relaxed.append((handle,weak))
            resolution="RECORDED_CONTEXT"
            if not matches and relaxed:
                matches=relaxed
                resolution="RECORDED_STABLE_STRUCTURE"
            last_matches=len(matches)
            chosen=None
            if last_count<=100 and last_matches==1:
                chosen=matches[0][0]
            elif last_count<=100 and last_matches>1:
                # Broad locators may match a button AND several ancestors of
                # that same button. Choose the unique nearest recorded event
                # target only when *every* other match contains that element
                # in the actual DOM. Separate sibling targets remain ambiguous.
                closest=min(depth for _,depth in matches)
                nearest=[handle for handle,depth in matches if depth==closest]
                if len(nearest)==1:
                    candidate=nearest[0]
                    if all([await handle.evaluate("(el,child)=>el!==child&&el.contains(child)",candidate)
                            for handle,_ in matches if handle is not candidate]):
                        chosen=candidate
                        resolution="RECORDED_TARGET_PATH"
            if chosen is not None:
                receipt["contextResolution"]=resolution
                receipt["candidateCount"]=last_count
                receipt["contextMatchCount"]=last_matches
                for handle in handles:
                    if handle is not chosen:await handle.dispose()
                return chosen
        except Exception:
            pass
        for handle in handles:
            try:await handle.dispose()
            except Exception:pass
        await asyncio.sleep(.15)
    receipt["contextResolution"]="UNRESOLVED";receipt["candidateCount"]=last_count
    raise ValueError(f"原始操作上下文无法唯一确认目标（候选 {last_count}，上下文匹配 {last_matches}）；未点击")


async def native_target(locator,step,record):
    """Prefer the exact recorded locator. Context is only an ambiguity fallback."""
    proof=step.get("contextEvidence")
    try:
        await wait_for_unique(locator,1800 if proof else CONTROL_TIMEOUT_MS)
    except ValueError as error:
        if not proof:raise
        if "定位不唯一" not in str(error):
            try:await wait_for_unique(locator,CONTROL_TIMEOUT_MS-1800)
            except ValueError as later:
                if "定位不唯一" not in str(later):raise
            else:
                record["contextResolution"]="NATIVE_LOCATOR";return locator
        # A recorded pointer action can only target a visible element.
        # If the exact native query includes hidden copies, use its native
        # visibility filter rather than inventing a selector or ordinal.
        if step.get("action") in {"click","dblclick"}:
            visible=locator.filter(visible=True)
            if await visible.count()==1:
                record["contextResolution"]="UNIQUE_VISIBLE_LOCATOR";return visible
        return await resolve_recorded_control(locator,step,record,timeout=CONTROL_TIMEOUT_MS-1800)
    record["contextResolution"]="NATIVE_LOCATOR"
    return locator

class NativeStep:
    """Execution receipts and explicit-submit boundary around native statements."""
    def __init__(self,runner,step,record):
        self.runner=runner;self.step=step;self.record=record;self.loc=None
        self.final=step["id"]==runner.program.get("submitStep")
    async def prepared_navigation(self):
        if getattr(self.runner, "meeting_entry", None):
            await check_meeting_page(self.runner.page, self.runner.meeting_entry)
        else:
            await confirmed_entry(self.runner.page, self.runner.program)
        self.record["navigation"]="REUSED_LOGIN_PAGE"

    async def before_navigation(self,url):
        if origin(url)!=self.runner.scope:raise ValueError("导航超出授权站点")
        self.record["state"]="DISPATCHING";self.runner.report(self.runner.receipt)
    async def resolve(self,locator):
        if self.step.get("iconPoint"):
            handle,self.position=await resolve_icon(self.runner.page,self.step["iconPoint"],CONTROL_TIMEOUT_MS)
            self.record["contextResolution"]="RECORDED_ICON_POINT"
            return handle
        return await native_target(locator,self.step,self.record)

    async def target(self,locator):
        run=self.runner
        if origin(run.page.url)!=run.scope:raise ValueError("页面已离开授权站点")
        try:
            loc=await self.resolve(locator)
        except ValueError as reason:
            if not run.assist or run.receipt["submission"]!="NOT_STARTED":raise
            hint=str(reason) if self.step.get("iconPoint") else "未找到唯一的操作位置"
            run.receipt["actionStarted"]=True
            await run.assist(hint+"。请恢复到原页面，不要手动提交。继续后只会重新定位一次。")
            loc=await self.resolve(locator)
        if origin(run.page.url)!=run.scope:raise ValueError("等待控件时页面已离开授权站点")
        if self.step.get("submitKind") and hasattr(loc, "element_handle"):
            # Bind the semantic check, trial and click to one DOM node.
            loc = await loc.element_handle(timeout=CONTROL_TIMEOUT_MS)
        self.loc=loc
        try:self.record["beforeContext"]=normalize_state(await asyncio.wait_for(loc.evaluate(DESCRIBE_JS),.7))
        except Exception:pass
        return loc
    async def before_action(self):
        run=self.runner;s=self.step;loc=self.loc
        if getattr(run,"meeting_entry",None):
            await check_meeting_page(run.page,run.meeting_entry)
        # A narrow business-write/credential guard, not an alternate
        # Playwright action implementation.
        info=await loc.evaluate("""el=>({type:el.type||'',auto:el.autocomplete||'',name:[el.id,el.name,el.getAttribute('aria-label'),el.getAttribute('placeholder')].filter(Boolean).join(' '),label:(el.getAttribute('aria-label')||el.title||el.innerText||'').trim(),form:!!el.form||!!el.closest('form'),editable:el.isContentEditable||el.tagName==='TEXTAREA'||(el.tagName==='INPUT'&&['text','search','email','tel','url','number'].includes(el.type))})""")
        if info["type"]=="password" or SENSITIVE.search(info["auto"]+" "+info["name"]):raise ValueError("拒绝录制或重复执行登录凭据操作")
        action=s["action"]
        if action in {"click","dblclick"}:
            intent = await loc.evaluate(CLICK_INTENT)
            if s.get("submitKind") and (
                not self.final or intent.get("submit") != s["submitKind"]
                or (s.get("submitLabelHash") and source_hash(intent.get("action","")) != s["submitLabelHash"])
            ):
                raise ValueError("网页提交控件与示范不一致，已停止，未点击")
            if not self.final and (intent.get("submit") or (info["type"]=="submit" and (info["form"] or not getattr(run,"meeting_entry",None))) or re.fullmatch(r"(?i)(发送|投递|提交|付款|删除|send|submit|delete)",info["label"])):
                raise ValueError("检测到可能的外部提交，请在程序中明确标注最终提交节点")
        if action=="press":
            if editing_shortcut(s["args"][0]) and not info["editable"]:raise ValueError("文本编辑快捷键的目标不是可编辑控件")
            if s["args"][0]=="Enter" and info["form"]:raise ValueError("表单回车可能提交，试验版要求录制明确提交按钮")
        if action=="set_input_files":
            if info["type"]!="file":raise ValueError("附件控件不匹配")
            run.receipt["attachmentUncertain"]=True
        if self.final:
            # Native trial actionability check only at the explicit final
            # business write. Never retry the actual click.
            await loc.click(trial=True,timeout=CONTROL_TIMEOUT_MS,position=getattr(self,"position",None))
        if origin(run.page.url)!=run.scope:raise ValueError("执行前页面已离开授权站点")
        if self.final:
            self.feedback_url=run.page.url
            self.feedback=None
            if self.step is run.program["steps"][-1]:
                try:self.feedback=await self.visible_feedback()
                except Exception:pass
            run.receipt["submission"]="DISPATCHING"
        run.receipt["actionStarted"]=True
        self.record["state"]="DISPATCHING";run.report(run.receipt)
    async def visible_feedback(self):
        # Compare visible live-region text only in memory. A changed message
        # might report rejection; business acceptance remains a separate state.
        return await self.runner.page.locator('[role="status"]:visible,[role="alert"]:visible').all_inner_texts()

    async def save_download(self, download):
        item=await downloads.save_download(self.runner.download_batch,download)
        self.record["download"]=item
        self.runner.report(self.runner.receipt)

    async def save_target_image(self):
        item=await downloads.save_image(self.runner.download_batch,self.runner.page,self.loc,self.step["download"].get("name","image"),
                                        image_key=self.step["download"].get("imageKey"))
        self.record["download"]=item
        self.runner.report(self.runner.receipt)

    async def returned(self):
        run=self.runner;s=self.step;loc=self.loc
        # Persist a returned submit immediately; later observations cannot
        # turn it back into a retryable failure.
        if self.final:
            run.receipt["submission"]="DISPATCHED";run.report(run.receipt)
        if s["action"]=="fill":
            expected = resolve(s["args"],run.values)[0]
            required = any(p.get("workflowField") and {"param":p["name"]} in s["args"]
                           for p in run.program["parameters"])
            if required:
                self.record["inputObserved"]=False
                self.record["inputObserved"]=await wait_until(
                    lambda: observed_text_matches(loc, expected), seconds=CONTROL_TIMEOUT_MS/1000,
                    message="等待填写结果超时，页面未保留本轮填写内容")
            else:
                try:self.record["inputObserved"]=await asyncio.wait_for(observed_text_matches(loc, expected),1)
                except Exception:self.record["inputObserved"]=None
        if s["action"]=="set_input_files":
            args=resolve(s["args"],run.values)
            requested=args[0] if isinstance(args[0],list) else [args[0]]
            names=sorted(Path(x).name for x in requested)
            async def selected():
                actual=await loc.evaluate("el=>Array.from(el.files||[]).map(f=>f.name)")
                return sorted(actual)==names
            await wait_until(selected,seconds=CONTROL_TIMEOUT_MS/1000,message="等待附件选择超时，文件清单未与本轮一致")
            run.receipt["attachmentUncertain"]=False;run.receipt["attachmentSelected"]=True
        try:self.record["afterContext"]=normalize_state(await asyncio.wait_for(loc.evaluate(DESCRIBE_JS),.7))
        except Exception:self.record["afterContext"]=None
        self.record["observedContextChange"]=observed_change(self.record.get("beforeContext"),self.record.get("afterContext"))
        if self.final and self.step is run.program["steps"][-1]:
            async def feedback_changed():
                if run.page.url!=self.feedback_url:
                    return "NAVIGATED"
                if self.feedback is not None:
                    messages=await self.visible_feedback()
                    if any(text.strip() and text not in self.feedback for text in messages):
                        return "MESSAGE_CHANGED"
                return None
            try:
                self.record["pageFeedback"]=await wait_until(feedback_changed,
                    seconds=CONTROL_TIMEOUT_MS/1000,message="页面反馈尚未出现")
            except Exception:
                self.record["pageFeedback"]="UNCONFIRMED"
            run.report(run.receipt)


class NativeRun:
    def __init__(self,program,page,values,receipt,report,assist=None):
        self.assist=assist
        self.program=program;self.page=page;self.values=values;self.receipt=receipt;self.report=report
        self.scope=origin(program["entry"]);self.by_id={s["id"]:s for s in program["steps"]}
    @asynccontextmanager
    async def step(self,sid):
        s=self.by_id[sid];record={"id":sid,"action":s["action"],"state":"STAGED"}
        self.receipt["entries"].append(record);self.report(self.receipt)
        try:
            yield NativeStep(self,s,record)
            if s.get("manualAfter"):
                if not self.assist:raise ValueError("此步骤需要人工协助")
                self.receipt["actionStarted"]=True
                await self.assist("请完成示范时保留的手动步骤，完成后继续。")
                record["manualConfirmed"]=True
            if origin(self.page.url)!=self.scope:raise ValueError("页面已离开授权站点")
            record["state"]="RETURNED";self.receipt["completed"]+=1;self.report(self.receipt)
        except asyncio.CancelledError:
            if self.receipt["submission"]=="DISPATCHING":self.receipt["submission"]="UNKNOWN"
            record["state"]="UNCERTAIN" if self.receipt["submission"] in {"UNKNOWN","DISPATCHED"} else "FAILED"
            self.receipt["status"]="STOPPED";self.report(self.receipt);raise
        except Exception as exc:
            if self.receipt["submission"]=="DISPATCHING":self.receipt["submission"]="UNKNOWN"
            record["state"]="UNCERTAIN" if self.receipt["submission"] in {"UNKNOWN","DISPATCHED"} else "FAILED"
            detail=str(exc) if isinstance(exc,ValueError) else type(exc).__name__
            if detail=="TimeoutError" and s["action"] in {"click","dblclick"}:
                # Do not expose Playwright's DOM dump or page data in receipts.
                if s.get("download",{}).get("mode")=="event" and 'event "download"' in str(exc):
                    detail="等待下载事件超时，未收到网站返回的文件"
                elif "intercepts pointer events" in str(exc):
                    detail="点击位置被其他元素遮挡，等待超时"
                elif "not visible" in str(exc):
                    detail="目标仍不可见，等待超时"
                else:
                    detail="等待控件可点击超时"
                if not s.get("iconPoint") and record.get("beforeContext"):
                    chain=record["beforeContext"].get("chain",[])
                    if chain and chain[0].get("tag")=="path":
                        detail+="。旧录制没有保存图标点击位置，请重新示范"
            self.receipt.update(status="FAILED",error=f"第 {sid} 步 {s['action']} 未完成："+detail)
            self.report(self.receipt);raise

async def check_meeting_page(page, entry):
    from .login_prepare import ready_business_page
    if await ready_business_page(page,entry) != canonical_url(entry):
        raise ValueError("网页跳转后无法核对会议，请重新示范")


async def replay(program,params,files,profile,report,*,headless=False,review_wait=None,prepare_wait=None,assist=None,meeting_entry=None):
    from playwright.async_api import async_playwright
    if hash_program(program)!=program.get("hash"):raise ValueError("脚本哈希校验失败")
    procedure=compile_native(program)
    expected={x["name"]:x["kind"] for x in program["parameters"]}
    if set(params)!={k for k,v in expected.items() if v=="text"} or set(files)!={k for k,v in expected.items() if v=="file"}:
        raise ValueError("参数或附件项未完整提供")
    if any(not isinstance(v,str) or len(v)>50000 for v in params.values()):raise ValueError("文本参数不合法")
    scope=origin(program["entry"]);receipt={"actionStarted":False,"attachmentUncertain":False,"attachmentSelected":False,"executionMode":"NATIVE_PLAYWRIGHT","status":"RUNNING","completed":0,"total":len(program["steps"]),"submission":"NOT_STARTED","entries":[]}
    report(receipt)
    with tempfile.TemporaryDirectory(prefix="manual-run-") as tmp:
        values=dict(params)
        for key,(name,content) in files.items():
            if not name or Path(name).name!=name or "/" in name or "\\" in name or len(content)>10*1024*1024:raise ValueError("附件名或大小不合法")
            target=Path(tmp)/key/name;target.parent.mkdir();target.write_bytes(content);values[key]=str(target)
        async with async_playwright() as pw:
            profile.mkdir(parents=True,exist_ok=True,mode=0o700)
            launch={"headless":headless,"service_workers":"block"}
            if os.environ.get("MANUAL_RECORDER_CHANNEL"):launch["channel"]=os.environ["MANUAL_RECORDER_CHANNEL"]
            if os.environ.get("MANUAL_RECORDER_EXECUTABLE"):launch["executable_path"]=os.environ["MANUAL_RECORDER_EXECUTABLE"]
            context=await pw.chromium.launch_persistent_context(str(profile),**launch)
            try:
                page=context.pages[0] if context.pages else await context.new_page()
                page.set_default_timeout(CONTROL_TIMEOUT_MS)
                if prepare_wait is not None:
                    # The browser is not recording or running business steps
                    # while the user completes login (including SSO redirects).
                    prepared = program.get("version",1)>=3
                    entry = prepared_entry(program)[0] if prepared else program["entry"]
                    try:await page.goto(entry,wait_until="domcontentloaded")
                    except Exception:pass
                    receipt["status"]="AWAITING_LOGIN";report(receipt)
                    if not await prepare_wait(page):
                        receipt.update(status="CANCELLED_BEFORE_ACTION",submission="NOT_STARTED");report(receipt)
                        return receipt
                    if prepared:
                        count = await confirmed_entry(page,program)
                        procedure = compile_native(program,prepared_count=count)
                    receipt["status"]="RUNNING";report(receipt)
                # Codegen may retain the button click that opened the picker.
                # Keep the native dialog closed until set_input_files runs.
                if files:page.on("filechooser",lambda chooser:None)
                await install_resource_guard(context,scope,read_only=bool(meeting_entry))
                run=NativeRun(program,page,values,receipt,report,assist)
                if meeting_entry:
                    from .meeting_export import check_program
                    check_program(program,meeting_entry)
                    run.meeting_entry=meeting_entry
                    await page.goto(meeting_entry,wait_until="domcontentloaded",timeout=20000)
                    procedure=compile_native(program,prepared_count=1)
                run.download_batch=downloads.current_batch(profile.parent) or downloads.new_batch(profile.parent)
                try:
                    # This is a single compiled native Playwright function,
                    # not a loop interpreting action or locator opcodes.
                    await procedure(page,values,run)
                except asyncio.CancelledError:raise
                except Exception:
                    if receipt["status"]=="FAILED":return receipt
                    raise
                receipt["status"]="AWAITING_BUSINESS_REVIEW";report(receipt)
                if review_wait is not None:await review_wait()
                return receipt
            finally:await context.close()
