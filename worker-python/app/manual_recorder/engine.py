"""Official Codegen subprocess + deterministic Playwright replay.

One isolated profile per component. No model, no eval/exec of recorded code.
Only explicit user-started runs are executed; no automatic repeat on failure.
"""
import asyncio
import json
import os
import re
import signal
import shlex
import subprocess
import sys
import tempfile
from pathlib import Path
from .program import origin, canonical_url, resolve, hash_program, SENSITIVE, editing_shortcut
from .context_evidence import DESCRIBE_JS, normalize_state, context_depth, candidate_chain, observed_change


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
        if record and self.raw.exists():raise ValueError("尚有未归档的录制，请先保留原始文件")
        if record:(self.folder/"context-private.json").unlink(missing_ok=True)
        launcher=shlex.split(os.environ["MANUAL_RECORDER_CLI"]) if os.environ.get("MANUAL_RECORDER_CLI") else [sys.executable,"-m","playwright"]
        if record and not os.environ.get("MANUAL_RECORDER_CLI"):
            # Uses the same official Codegen generator, plus private structural evidence.
            self.process=subprocess.Popen([sys.executable,"-m","app.manual_recorder.capture_worker","--folder",str(self.folder),"--url",self.url],
                                          stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL,start_new_session=True,umask=0o077)
            return
        args=[*launcher,"codegen" if record else "open",
              "--browser","chromium","--user-data-dir",str(self.profile)]
        if record:args.extend(["--target","python","--output",str(self.raw)])
        channel=os.environ.get("MANUAL_RECORDER_CHANNEL")
        if channel:args.extend(["--channel",channel])
        args.append(self.url)
        self.process=subprocess.Popen(args,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL,start_new_session=True,umask=0o077)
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

async def install_resource_guard(context,scope):
    async def guard(route):
        request=route.request
        navigation=request.is_navigation_request()
        top_level=True
        if navigation:
            try:top_level=request.frame.parent_frame is None
            except Exception:pass  # uncertain frame: fail closed for cross-site document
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
        last_count=len(handles);matches=[]
        try:
            for handle in handles[:100]:
                live=normalize_state(await handle.evaluate(DESCRIBE_JS))
                depth=context_depth(proof["before"],live)
                if depth is not None:matches.append((handle,depth))
            last_matches=len(matches)
            chosen=None
            resolution="RECORDED_CONTEXT"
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


async def replay(program,params,files,profile,report,*,headless=False,review_wait=None):
    from playwright.async_api import async_playwright
    if hash_program(program)!=program.get("hash"):raise ValueError("脚本哈希校验失败")
    expected={x["name"]:x["kind"] for x in program["parameters"]}
    if set(params)!={k for k,v in expected.items() if v=="text"} or set(files)!={k for k,v in expected.items() if v=="file"}:
        raise ValueError("参数或附件项未完整提供")
    if any(not isinstance(v,str) or len(v)>50000 for v in params.values()):raise ValueError("文本参数不合法")
    scope=origin(program["entry"]);receipt={"status":"RUNNING","completed":0,"total":len(program["steps"]),"submission":"NOT_STARTED","entries":[]}
    report(receipt)
    with tempfile.TemporaryDirectory(prefix="manual-run-") as tmp:
        values=dict(params)
        for key,(name,content) in files.items():
            if not name or Path(name).name!=name or "/" in name or "\\" in name or len(content)>10*1024*1024:
                raise ValueError("附件名或大小不合法")
            target=Path(tmp)/key/name;target.parent.mkdir();target.write_bytes(content);values[key]=str(target)
        async with async_playwright() as pw:
            profile.mkdir(parents=True,exist_ok=True,mode=0o700)
            launch={"headless":headless,"service_workers":"block"}
            if os.environ.get("MANUAL_RECORDER_CHANNEL"):launch["channel"]=os.environ["MANUAL_RECORDER_CHANNEL"]
            if os.environ.get("MANUAL_RECORDER_EXECUTABLE"):launch["executable_path"]=os.environ["MANUAL_RECORDER_EXECUTABLE"]
            context=await pw.chromium.launch_persistent_context(str(profile),**launch)
            try:
                await install_resource_guard(context,scope)
                page=context.pages[0] if context.pages else await context.new_page()
                page.set_default_timeout(CONTROL_TIMEOUT_MS)
                fields=[]
                for s in program["steps"]:
                    record={"id":s["id"],"action":s["action"],"state":"STAGED"};receipt["entries"].append(record);report(receipt)
                    final=s["id"]==program.get("submitStep")
                    try:
                        if s["action"]=="goto":
                            url=resolve(s["args"],values)[0]
                            if origin(url)!=scope:raise ValueError("导航超出授权站点")
                            record["state"]="DISPATCHING";report(receipt)
                            await page.goto(url,wait_until="domcontentloaded")
                        else:
                            if origin(page.url)!=scope:raise ValueError("页面已离开授权站点")
                            loc=page
                            for link in candidate_chain(s):
                                method=link["method"]
                                if method in {"first","last"}:loc=getattr(loc,method)
                                else:loc=getattr(loc,method)(*resolve(link["args"],values),**resolve(link["kwargs"],values))
                            loc=await resolve_recorded_control(loc,s,record)
                            if origin(page.url)!=scope:raise ValueError("等待控件时页面已离开授权站点")
                            try:record["beforeContext"]=normalize_state(await loc.evaluate(DESCRIBE_JS))
                            except Exception:pass
                            info=await loc.evaluate("""el=>({type:el.type||'',auto:el.autocomplete||'',name:[el.id,el.name,el.getAttribute('aria-label'),el.getAttribute('placeholder')].filter(Boolean).join(' '),label:[el.getAttribute('aria-label'),el.title,el.innerText].filter(Boolean).join(' '),form:!!el.closest('form'),editable:el.isContentEditable||el.tagName==='TEXTAREA'||(el.tagName==='INPUT'&&['text','search','email','tel','url','number'].includes(el.type))})""")
                            if info["type"]=="password" or SENSITIVE.search(info["auto"]+" "+info["name"]):
                                raise ValueError("拒绝录制或重复执行登录凭据操作")
                            if s["action"] in {"click","dblclick"} and not final:
                                if info["type"]=="submit" or re.search(r"(?i)(发送|投递|提交|付款|删除|\\bsend\\b|\\bsubmit\\b|\\bdelete\\b)",info["label"]):
                                    raise ValueError("检测到可能的外部提交，请在程序中明确标注最终提交节点")
                            if s["action"]=="press" and editing_shortcut(s["args"][0]) and not info["editable"]:
                                raise ValueError("文本编辑快捷键的目标不是可编辑控件")
                            if s["action"]=="press" and s["args"][0]=="Enter" and info["form"]:
                                raise ValueError("表单回车可能提交，试验版要求录制明确提交按钮")
                            if s["action"]=="click":await loc.click(trial=True,timeout=CONTROL_TIMEOUT_MS)
                            if s["action"]=="set_input_files" and info["type"]!="file":raise ValueError("附件控件不匹配")
                            if final:
                                # Input proof is rechecked immediately before the
                                # one explicitly authorized final action.
                                from app.browser_agent.input_compat import _FINAL_FIELD_SCRIPT, final_field_matches
                                for _,prior,expected in fields:
                                    observed=await prior.evaluate("(el)=>("+_FINAL_FIELD_SCRIPT+").call(el)")
                                    if not final_field_matches(observed,expected):
                                        raise ValueError("提交前实际表单值不一致")
                                receipt["submission"]="DISPATCHING"
                            if s["action"]=="set_input_files":receipt["attachmentUncertain"]=True
                            record["state"]="DISPATCHING";report(receipt)
                            args=resolve(s["args"],values)
                            await getattr(loc,s["action"])(*args)
                            if s["action"]=="fill":
                                actual=await loc.evaluate("el=>typeof el.value==='string'?el.value:el.innerText")
                                if actual!=args[0]:raise ValueError("填写后回读不一致")
                                fields=[(key,p,v) for key,p,v in fields if key!=s["target"]];fields.append((s["target"],loc,args[0]))
                            if s["action"]=="set_input_files":
                                requested=args[0] if isinstance(args[0],list) else [args[0]]
                                actual_files=await loc.evaluate("el=>Array.from(el.files||[]).map(f=>f.name)")
                                if sorted(actual_files)!=sorted(Path(x).name for x in requested):raise ValueError("附件选择未核验")
                                receipt["attachmentUncertain"]=False
                                receipt["attachmentSelected"]=True
                            try:record["afterContext"]=normalize_state(await loc.evaluate(DESCRIBE_JS))
                            except Exception:record["afterContext"]=None
                            record["observedContextChange"]=observed_change(record.get("beforeContext"),record.get("afterContext"))
                            if final:
                                receipt["submission"]="DISPATCHED"
                                # Await the page feedback, without automatically interpreting business success.
                                await page.wait_for_timeout(1000)
                        if origin(page.url)!=scope:raise ValueError("页面已离开授权站点")
                        record["state"]="RETURNED";receipt["completed"]+=1;report(receipt)
                    except asyncio.CancelledError:
                        if receipt["submission"]=="DISPATCHING":receipt["submission"]="UNKNOWN"
                        record["state"]="UNCERTAIN" if receipt["submission"] in {"UNKNOWN","DISPATCHED"} else "FAILED"
                        receipt["status"]="STOPPED";report(receipt);raise
                    except Exception as exc:
                        if receipt["submission"]=="DISPATCHING":receipt["submission"]="UNKNOWN"
                        record["state"]="UNCERTAIN" if receipt["submission"] in {"UNKNOWN","DISPATCHED"} else "FAILED"
                        # Never emit raw Playwright errors containing filled values.
                        receipt.update(status="FAILED",error=f"第 {s['id']} 步 {s['action']} 未完成："+(str(exc) if isinstance(exc,ValueError) else type(exc).__name__))
                        report(receipt);return receipt
                receipt["status"]="AWAITING_BUSINESS_REVIEW";report(receipt)
                # Keep the actual result page visible while the business
                # user reviews it; no further automatic actions are permitted.
                if review_wait is not None:await review_wait()
                return receipt
            finally:await context.close()
