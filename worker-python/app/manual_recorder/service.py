"""Single-user loopback-only preview; deliberately isolated from Nexus dev data."""
import asyncio
import base64
import mimetypes
import hashlib
import json
import os
import secrets
import uuid
from contextlib import asynccontextmanager
from pathlib import Path
from fastapi import FastAPI, HTTPException, Request
from fastapi.responses import HTMLResponse, PlainTextResponse, FileResponse
from pydantic import BaseModel
from . import downloads
from .engine import Codegen, persist, replay
from .program import canonical_url, import_codegen, configure, as_python, hash_program, compile_native, guided_hashes, check_guided_inputs
from .context_evidence import evidence_for_source,valid_manifest
from .login_prepare import ready_business_page, confirmed_entry

ROOT=Path(os.environ.get("MANUAL_RECORDER_DATA_DIR",".local-runtime/manual-recording")).resolve()
TOKEN=secrets.token_urlsafe(32)
records={}; browsers={}; jobs={}; review_events={}; login_events={}

def save(record):
    persist(ROOT/"drafts"/record["id"]/"state.json",record)
def folder(record):return ROOT/"drafts"/record["id"]
def persist_script(path,source):
    path.parent.mkdir(parents=True,exist_ok=True,mode=0o700)
    tmp=path.with_suffix(".py.tmp")
    with os.fdopen(os.open(tmp,os.O_WRONLY|os.O_CREAT|os.O_TRUNC,0o600),"w") as out:
        out.write(source);out.flush();os.fsync(out.fileno())
    tmp.chmod(0o600);tmp.replace(path)
def bind_raw_component(record,capture):
    record["rawComponent"]={"captureId":capture["id"],"sourceHash":capture["sha256"],
                            "kind":"PLAYWRIGHT_CODEGEN_PYTHON","state":"RECORDED",
                            "interrupted":capture.get("interrupted",False),"binding":record.get("binding")}

def capture_path(record,capture):
    return folder(record)/"private-captures"/capture["id"]/"codegen.py"

def archive_source(record,source,*,interrupted=False,kind="codegen",context_manifest=None):
    # Keep the original, private artifact independent of parsing. Do not
    # expose raw inputs, credentials or paths over the ordinary UI/API.
    data=source.encode("utf-8") if isinstance(source,str) else source
    if not data:raise ValueError("没有可归档的录制文件")
    digest=hashlib.sha256(data).hexdigest()
    proof_count=len(evidence_for_source(data,context_manifest))
    proof_hash=hashlib.sha256(json.dumps(context_manifest,sort_keys=True).encode()).hexdigest() if valid_manifest(data,context_manifest) else None
    current=record.get("capture")
    if current and current["sha256"]==digest and current.get("contextHash")==proof_hash and capture_path(record,current).exists():
        # Recovery after a crash between archive and staging removal.
        return current
    capture={"id":str(uuid.uuid4()),"sha256":digest,"size":len(data),"state":"RAW_SAVED",
             "interrupted":interrupted,"kind":kind,"binding":record.get("binding"),"contextCount":proof_count,"contextHash":proof_hash}
    path=capture_path(record,capture)
    path.parent.mkdir(parents=True,exist_ok=False,mode=0o700)
    path.parent.parent.chmod(0o700)
    with os.fdopen(os.open(path,os.O_WRONLY|os.O_CREAT|os.O_EXCL,0o600),"wb") as out:
        out.write(data);out.flush();os.fsync(out.fileno())
    if proof_hash:persist(path.parent/"context.json",context_manifest)
    record.setdefault("captureHistory",[]).append(capture["id"])
    record.update(capture=capture,status="CAPTURED",program=None,recording=None,error="")
    bind_raw_component(record,capture)
    save(record)
    return capture

def archive_staging(record,*,interrupted=False):
    path=folder(record)/"codegen-private.py"
    if not path.exists() or not path.stat().st_size:raise ValueError("Codegen 尚未产生录制文件")
    sidecar=folder(record)/"context-private.json"
    manifest=None
    if sidecar.exists():
        try:manifest=json.loads(sidecar.read_text())
        except (OSError,ValueError):pass
    capture=archive_source(record,path.read_bytes(),interrupted=interrupted,context_manifest=manifest)
    # Remove only after the private copy and its metadata were persisted.
    path.unlink()
    sidecar.unlink(missing_ok=True)
    return capture

def adapt_capture(record):
    capture=record.get("capture")
    if not capture:raise ValueError("尚无原始录制")
    bind_raw_component(record,capture)
    if capture.get("interrupted"):
        record.update(status="CAPTURED",error="录制曾中断，已保存可恢复的原始内容；未确认完整，暂不允许重放")
        capture["state"]="PARTIAL"
        save(record);return
    try:
        data=capture_path(record,capture).read_bytes()
        if hashlib.sha256(data).hexdigest()!=capture["sha256"]:raise ValueError("原始文件完整性校验失败")
        proof_file=capture_path(record,capture).parent/"context.json"
        if capture.get("contextHash") and proof_file.exists():
            manifest=json.loads(proof_file.read_text())
            if hashlib.sha256(json.dumps(manifest,sort_keys=True).encode()).hexdigest()!=capture.get("contextHash"):
                raise ValueError("操作上下文完整性校验失败")
        else:
            manifest=None
        opts={}
        if record.get("businessStartLine"):opts["business_start_line"]=record["businessStartLine"]
        if record.get("fieldHashes"):opts["field_hashes"]=record["fieldHashes"]
        program=import_codegen(data.decode("utf-8"),record["url"],record["title"],*([manifest] if manifest else []),**opts)
        check_guided_inputs(program,manifest,record.get("expectedFileCount"),opts.get("field_hashes",{}))
        # Parse success is independent of business and replay verification.
        retain_recording(record,program)
        capture.update(state="ADAPTED",componentHash=program["hash"],error="")
    except (ValueError,SyntaxError,OSError,UnicodeError) as e:
        reason=(str(e) if isinstance(e,ValueError) and not isinstance(e,UnicodeError)
                else f"原始脚本待适配（{type(e).__name__}）")
        record.update(status="CAPTURED",error=reason,program=None,recording=None)
        capture.update(state="NEEDS_ADAPTATION",error=reason)
    save(record)


def retain_recording(record, program):
    # A demonstrated operation is saved immediately, independent of replay or
    # the parent workflow's business status.
    digest=program["hash"]
    persist(ROOT/"recordings"/(digest+".json"),program)
    persist_script(ROOT/"recordings"/(digest+".py"),as_python(program))
    record.update(program=program,status="DRAFT",error="",recording={
        "componentHash":digest, "stepCount":len(program["steps"]),
        "state":"RECORDED", "replayVerified":False,
        "binding":record.get("binding"),"rawComponent":record.get("rawComponent")
    })

def get(id):
    if id not in records:raise HTTPException(404,"录制工序不存在")
    return records[id]
def status(record):
    result=dict(record)
    result["downloads"]=downloads.items(downloads.current_batch(folder(record)))
    result.pop("fieldHashes",None)
    if record["status"]=="RECORDING" and (folder(record)/"upload-error.txt").exists():
        result["error"]="未能核对附件操作，请先检查网页，避免重复提交。"
    request=folder(record)/"page-request.json"
    if record.get("guidedTask") and request.exists():
        action=json.loads(request.read_text()).get("action")
        if (record["status"]=="LOGIN_OPEN" and action=="start") or (record["status"]=="RECORDING" and action in {"accept","reject"}):
            result["pageAction"]=action
    staged=folder(record)/"codegen-private.py"
    result["stagingRecoverable"]=record["status"]=="ERROR" and staged.exists() and staged.stat().st_size>0
    if record.get("program"):result["python"]=as_python(record["program"])
    browser=browsers.get(record["id"])
    result["browserRunning"]=bool(browser and browser.process and browser.process.poll() is None)
    prepared=browser.preparation_status() if browser and hasattr(browser,"preparation_status") else {}
    result["preparationReady"]=bool(result["browserRunning"] and prepared.get("state")=="PREPARE" and prepared.get("ready"))
    if record["status"]=="LOGIN_OPEN" and prepared.get("state")=="PREPARE" and prepared.get("error"):
        result["error"]=prepared["error"]
    return result

@asynccontextmanager
async def lifespan(app):
    ROOT.mkdir(parents=True,exist_ok=True,mode=0o700)
    for p in (ROOT/"drafts").glob("*/state.json"):
        for name in ("guided-fields.json","guided-fields.tmp","guided-files.json"):
            (p.parent/name).unlink(missing_ok=True)
        (p.parent/"guided-files.tmp").unlink(missing_ok=True)
        r=json.loads(p.read_text())
        if r["status"]=="RECORDING":
            try:
                archive_staging(r,interrupted=True)
                adapt_capture(r)
            except (OSError,ValueError):
                r.update(status="ERROR",error="录制进程已中断，尚无可归档的完整记录");save(r)
        elif r["status"]=="LOGIN_OPEN":
            r.update(status="ERROR",error="登录准备已中断，请重新登录");save(r)
        elif r["status"]=="CAPTURED" and r.get("capture",{}).get("state")=="RAW_SAVED":
            if (folder(r)/"codegen-private.py").exists():
                try:archive_staging(r,interrupted=r["capture"].get("interrupted",False))
                except (OSError,ValueError):pass
            adapt_capture(r)
        if r["status"]=="REPLAY_LOGIN":
            previous=r["runs"][-1].get("previousStatus","CONFIGURED") if r["runs"] else "CONFIGURED"
            if r["runs"]:r["runs"][-1].update(status="CANCELLED_BEFORE_ACTION",submission="NOT_STARTED")
            r.update(status=previous,error="登录准备已中断，未运行业务步骤");save(r)
        if r["status"]=="REPLAYING":
            r.update(status="BLOCKED",error="执行服务中断，需人工核对结果；不自动重跑")
            if r["runs"]:
                r["runs"][-1].update(status="STOPPED",submission="UNKNOWN")
            save(r)
        records[r["id"]]=r
    try:yield
    finally:
        for b in browsers.values():await asyncio.to_thread(b.stop)
        for task in jobs.values():task.cancel()
        await asyncio.gather(*jobs.values(),return_exceptions=True)

app=FastAPI(title="Nexus 人工录制实验",lifespan=lifespan,docs_url=None,redoc_url=None,openapi_url=None)

@app.middleware("http")
async def local_only(request:Request,call_next):
    if request.url.hostname not in {"localhost","127.0.0.1","::1"} or (request.client and request.client.host not in {"127.0.0.1","::1","localhost","testclient"}):
        return PlainTextResponse("Only local recorder preview is allowed",status_code=403)
    if request.url.path.startswith("/api/") and request.headers.get("X-Recorder-Token")!=TOKEN:
        return PlainTextResponse("Invalid recorder session",status_code=403)
    response=await call_next(request)
    response.headers["Cache-Control"]="no-store"
    return response

@app.get("/",response_class=HTMLResponse)
async def home():
    return (Path(__file__).parent/"index.html").read_text().replace("__RECORDER_TOKEN__",TOKEN)

class Create(BaseModel):
    title:str
    url:str
    workflowId:str|None=None
    stepId:str|None=None
class Import(BaseModel):
    source:str
class Configure(BaseModel):
    labels:dict[str,str]={}
    submitStep:str|None
    confirm:bool

@app.get("/api/lab")
async def list_items():return [status(r) for r in records.values()]
@app.post("/api/lab")
async def create(body:Create):
    try:url=canonical_url(body.url)
    except ValueError as e:raise HTTPException(400,str(e))
    if not body.title.strip() or len(body.title)>120:raise HTTPException(400,"请输入工序名称")
    id=str(uuid.uuid4());r={"id":id,"title":body.title.strip(),"url":url,"status":"NEW","error":"","program":None,"runs":[],"published":[]}
    if bool(body.workflowId)!=bool(body.stepId) or any(len(v)>160 for v in (body.workflowId,body.stepId) if v):
        raise HTTPException(400,"工作流与工序标识必须成对提供")
    if body.workflowId and body.stepId:
        r["binding"]={"workflowId":body.workflowId,"stepId":body.stepId}
    records[id]=r;save(r);return status(r)

class RestoreComponent(BaseModel):
    workflowId:str
    stepId:str
    program:dict

@app.post("/api/lab/restore-component")
async def restore_component(body:RestoreComponent):
    # Only an explicit user-open from Studio. No raw script or profile is
    # imported, and no business action is executed.
    if not body.workflowId or not body.stepId or max(len(body.workflowId),len(body.stepId))>160:
        raise HTTPException(400,"缺少原工序关联")
    p=body.program
    try:
        if p.get("version")!=3 or hash_program(p)!=p.get("hash"):raise ValueError("技术组件完整性校验失败")
        if len(json.dumps(p))>2000000:raise ValueError("技术组件过大")
        (compile_native(p))
        url=canonical_url(p["entry"])
    except (ValueError,KeyError,TypeError,SyntaxError) as ex:raise HTTPException(400,"原生技术组件未通过安全检查") from ex
    binding={"workflowId":body.workflowId,"stepId":body.stepId}
    scoped=[r for r in records.values() if r.get("binding")==binding]
    same=next((r for r in scoped if (r.get("program") or {}).get("hash")==p["hash"]),None)
    if same:return status(same)
    if any(r["status"] in {"REPLAYING","REPLAY_LOGIN","REVIEW","BLOCKED","RECORDING","LOGIN_OPEN"} for r in scoped):
        raise HTTPException(409,"该工序仍有待处理的录制或执行，请先核对")
    id=str(uuid.uuid4());r={"id":id,"title":str(p["title"])[:120],"url":url,"status":"NEW","error":"","program":None,"runs":[],"published":[],"binding":binding}
    retain_recording(r,p)
    records[id]=r;save(r);return status(r)

@app.get("/api/lab/{id}")
async def detail(id):return status(get(id))

@app.get("/api/lab/{id}/downloads/{file_id}")
async def downloaded_file(id, file_id:uuid.UUID):
    batch=downloads.current_batch(folder(get(id)))
    item=next((i for i in downloads.items(batch) if i["id"]==str(file_id)),None)
    if item is None:raise HTTPException(404,"本次办理没有这个下载文件")
    return FileResponse(batch/(str(file_id)+".bin"),filename=item["name"],media_type="application/octet-stream",
                        headers={"X-Content-Type-Options":"nosniff"})

class ProjectDownloadState(BaseModel):
    taskId: uuid.UUID
    saved: bool

@app.post("/api/lab/{id}/downloads/{file_id}/project-state")
async def project_download_state(id, file_id:uuid.UUID, body:ProjectDownloadState):
    record=get(id)
    if record.get("guidedTask") != str(body.taskId):
        raise HTTPException(409,"下载文件所属的办理任务已切换")
    batch=downloads.current_batch(folder(record))
    if batch is None or not (batch / f"{file_id}.json").is_file():
        raise HTTPException(404,"本次办理没有这个下载文件")
    downloads.set_project_state(batch, file_id, body.saved)
    return {"ok":True}

@app.post("/api/lab/{id}/login")
async def start_preparation(id):
    r=get(id)
    if r["status"] not in {"NEW","READY","ERROR","DRAFT"}:raise HTTPException(409,"当前状态不可打开业务页面")
    if any(b.process and b.process.poll() is None for b in browsers.values()) or any(not t.done() for t in jobs.values()):
        raise HTTPException(409,"请先结束现有浏览器任务")
    b=browsers.setdefault(id,Codegen(folder(r),r["url"]))
    for name in ("page-request.json","guide-error","guided-ui"):
        (folder(r)/name).unlink(missing_ok=True)
    if r.get("guidedTask"):
        (folder(r)/"guided-ui").touch(mode=0o600)
        if r.get("binding",{}).get("workflowId","").startswith("meetings-"):
            (folder(r)/"meeting-demo").touch(mode=0o600)
    r.pop("pageDecision",None)
    downloads.new_batch(folder(r))
    try:b.start(record=False)
    except (OSError,ValueError) as e:raise HTTPException(400,str(e) if isinstance(e,ValueError) else "无法启动业务浏览器")
    r.update(status="LOGIN_OPEN",error="");save(r);return status(r)

@app.post("/api/lab/{id}/guided-record")
async def guided_record(id,request:Request):
    r=get(id)
    async with request.form(max_files=10,max_fields=2,max_part_size=1024*1024) as form:
        if not r.get("guidedTask") or form.get("taskId")!=r["guidedTask"]:
            raise HTTPException(409,"当前工作已切换，请重新打开")
        try:fields=json.loads(form.get("fields","{}"))
        except (TypeError,ValueError):raise HTTPException(400,"本轮内容格式错误")
        if not isinstance(fields,dict) or any(k not in {"recipient","subject","body"} or
                not isinstance(v,str) or not v.strip() or len(v)>50000 for k,v in fields.items()):
            raise HTTPException(400,"请检查本轮正文和表单内容，单项最多 5 万字")
        files=[];total=0
        for f in form.getlist("files"):
            name=getattr(f,"filename",None)
            if not name or name in {".",".."} or any(c in name for c in "/\\\x00\r\n"):
                raise HTTPException(400,"请检查附件名称")
            data=await f.read(10*1024*1024+1)
            total+=len(data)
            if len(data)>10*1024*1024 or total>30*1024*1024:
                raise HTTPException(400,"附件单个最多 10 MB，合计最多 30 MB")
            files.append(dict(name=name,mimeType=mimetypes.guess_type(name)[0] or "application/octet-stream",
                              buffer=base64.b64encode(data).decode("ascii")))
    return await start_capture(id,files,fields)

@app.post("/api/lab/{id}/record")
async def begin_recording(id):
    return await start_capture(id,[],{})

starting=set()
async def start_capture(id,files,fields):
    r=get(id)
    if id in starting or r["status"]!="LOGIN_OPEN":raise HTTPException(409,"请先打开业务网页并完成登录")
    b=browsers.get(id)
    if not b:raise HTTPException(409,"业务浏览器未打开")
    starting.add(id)
    (folder(r)/"page-request.json").unlink(missing_ok=True)
    pending=folder(r)/"guided-files.json"
    try:
        (folder(r)/"upload-error.txt").unlink(missing_ok=True)
        if fields:persist(folder(r)/"guided-fields.json",fields)
        if files:persist(pending,files)
        business=await asyncio.to_thread(b.begin_recording)
        r["expectedFileCount"]=len(files)
        r["fieldHashes"]=guided_hashes(fields)
        r.setdefault("loginUrl",r["url"]);r.pop("businessStartLine",None);r.update(url=business,status="RECORDING",error="")
        b.url=business
        save(r);return status(r)
    except (OSError,ValueError) as e:raise HTTPException(409,str(e) if isinstance(e,ValueError) else "录制启动失败")
    finally:
        starting.discard(id)
        for name in ("guided-fields.json","guided-fields.tmp"):
            (folder(r)/name).unlink(missing_ok=True)
        pending.unlink(missing_ok=True)
        pending.with_suffix(".tmp").unlink(missing_ok=True)

@app.post("/api/lab/{id}/guide-error")
async def guide_error(id):
    r=get(id)
    if r.get("guidedTask") and r["status"]=="LOGIN_OPEN":
        (folder(r)/"page-request.json").unlink(missing_ok=True)
        (folder(r)/"guide-error").touch(mode=0o600)
    return status(r)

@app.post("/api/lab/{id}/stop")
async def stop(id):
    r=get(id)
    if r["status"] not in {"RECORDING","LOGIN_OPEN"}:raise HTTPException(409,"没有进行中的录制")
    b=browsers.get(id)
    if not b:raise HTTPException(409,"录制进程不可用")
    await asyncio.to_thread(b.stop)
    request=folder(r)/"page-request.json"
    if r.get("guidedTask") and request.exists():
        action=json.loads(request.read_text()).get("action")
        if action in {"accept","reject"}:r["pageDecision"]=action
        request.unlink(missing_ok=True)
    if r["status"]=="LOGIN_OPEN":r.update(status="READY",error="")
    else:
        try:
            archive_staging(r)
        except (ValueError,OSError) as e:
            r.update(status="ERROR",error=str(e) if isinstance(e,ValueError) else "原始文件归档失败，暂存文件已保留")
        else:
            adapt_capture(r)
    save(r);return status(r)

@app.post("/api/lab/{id}/import")
async def import_source(id,body:Import):
    r=get(id)
    if r["status"] not in {"NEW","READY","ERROR","DRAFT","CAPTURED"}:raise HTTPException(409,"当前状态不可导入")
    if len(body.source)>200000:raise HTTPException(400,"录制文件过大")
    try:archive_source(r,body.source,kind="import")
    except (ValueError,OSError) as e:raise HTTPException(400,str(e) if isinstance(e,ValueError) else "原始文件归档失败")
    adapt_capture(r)
    return status(r)

@app.post("/api/lab/{id}/adapt")
async def adapt(id):
    r=get(id)
    if r["status"] not in {"CAPTURED","ERROR"}:raise HTTPException(409,"当前状态不需要整理")
    if (folder(r)/"codegen-private.py").exists():
        try:archive_staging(r)
        except (ValueError,OSError):raise HTTPException(409,"暂存录制无法归档，原文件仍保留")
    if not r.get("capture"):raise HTTPException(409,"没有可恢复的原始录制")
    adapt_capture(r);return status(r)

class SeparateLogin(BaseModel):
    businessStartLine:int

@app.post("/api/lab/{id}/separate-login")
async def separate_login(id,body:SeparateLogin):
    r=get(id);capture=r.get("capture")
    if r["status"] not in {"DRAFT","CAPTURED"} or not capture or capture.get("interrupted"):
        raise HTTPException(409,"仅可为未验收的完整录制分离登录准备")
    try:
        path=capture_path(r,capture);data=path.read_bytes()
        if hashlib.sha256(data).hexdigest()!=capture["sha256"]:raise ValueError("原始录制完整性校验失败")
        manifest=None;proof=path.parent/"context.json"
        if capture.get("contextHash"):
            manifest=json.loads(proof.read_text())
            if hashlib.sha256(json.dumps(manifest,sort_keys=True).encode()).hexdigest()!=capture["contextHash"]:raise ValueError("上下文完整性校验失败")
        p=import_codegen(data.decode("utf-8"),r["url"],r["title"],manifest,business_start_line=body.businessStartLine)
    except (OSError,ValueError,SyntaxError) as e:raise HTTPException(400,str(e) if isinstance(e,ValueError) else "原始录制无法检查")
    # Preserve the first captured raw file and previous executable version.
    r.setdefault("loginUrl",r["url"]);r["url"]=p["entry"];r["businessStartLine"]=body.businessStartLine
    bind_raw_component(r,capture);retain_recording(r,p);capture.update(state="ADAPTED",componentHash=p["hash"],error="")
    save(r);return status(r)

@app.post("/api/lab/{id}/configure")
async def config(id,body:Configure):
    r=get(id)
    if r["status"] not in {"DRAFT","CONFIGURED"} or not body.confirm:raise HTTPException(409,"请先确认参数和提交节点")
    try:r.update(program=configure(r["program"],body.labels,body.submitStep),status="CONFIGURED",error="")
    except ValueError as e:raise HTTPException(400,str(e))
    save(r);return status(r)

@app.post("/api/lab/{id}/run")
async def run(id,request:Request):
    r=get(id)
    form=await request.form(max_files=12,max_fields=32,max_part_size=1024*1024)
    rid=str(form.get("requestId",""))
    if not rid or len(rid)>80:raise HTTPException(400,"执行编号不合法")
    if any(x["id"]==rid for x in r["runs"]):return status(r)
    if r["status"] not in {"CONFIGURED","PUBLISHED"} or form.get("confirm")!="yes":
        raise HTTPException(409,"请先配置程序并明确确认本轮执行")
    if any(b.process and b.process.poll() is None for b in browsers.values()) or any(not t.done() for t in jobs.values()):
        raise HTTPException(409,"浏览器资源正在使用")
    try:params=json.loads(form.get("params","{}"))
    except (ValueError,TypeError):raise HTTPException(400,"参数格式错误")
    program=r["program"]
    expected={p["name"]:p["kind"] for p in program["parameters"]}
    if not isinstance(params,dict) or set(params)!={k for k,v in expected.items() if v=="text"} or any(not isinstance(v,str) or len(v)>50000 for v in params.values()):
        raise HTTPException(400,"请完整填写本轮参数")
    files={}
    for name,kind in expected.items():
        if kind=="file":
            f=form.get(name)
            if not hasattr(f,"read"):raise HTTPException(400,"请选择本轮附件")
            content=await f.read(10*1024*1024+1)
            if len(content)>10*1024*1024:raise HTTPException(400,"单个附件不能超过 10MB")
            files[name]=(f.filename,content)
    if sum(len(f[1]) for f in files.values())>30*1024*1024:raise HTTPException(400,"附件总大小超限")
    downloads.new_batch(folder(r))
    previous_status=r["status"]
    info={"actionStarted":False,"attachmentUncertain":False,"attachmentSelected":False,"id":rid,"previousStatus":previous_status,"programHash":program["hash"],"status":"RUNNING","completed":0,"total":len(program["steps"]),"submission":"NOT_STARTED","entries":[]}
    r["runs"].append(info);r.update(status="REPLAYING",error="");save(r)
    def report(receipt):
        info.update(json.loads(json.dumps(receipt)))
        if receipt.get("status")=="AWAITING_LOGIN" and r["status"]=="REPLAYING":r["status"]="REPLAY_LOGIN"
        if receipt.get("status")=="AWAITING_BUSINESS_REVIEW" and r["status"]=="REPLAYING":r["status"]="REVIEW"
        save(r)
    guide=None
    resume=asyncio.Queue()
    async def page_action(action,data):
        if action in {"run","cancel"} and r["status"]=="REPLAY_LOGIN":
            await login_ready(id,LoginDecision(ready=action=="run"))
        elif action in {"accept","reject"} and r["status"]=="REVIEW":
            await review(id,Accept(accepted=action=="accept"))
        elif action in {"continue","cancel"} and guide.mode=="help":
            await guide.show("running")
            resume.put_nowait(action)
    async def assist(message):
        if not guide:raise ValueError("此处需要在业务网页中手动办理")
        await guide.show("help",message)
        deadline=asyncio.get_running_loop().time()+900
        while not guide.page.is_closed() and asyncio.get_running_loop().time()<deadline:
            try:action=await asyncio.wait_for(resume.get(),1)
            except asyncio.TimeoutError:continue
            if action=="continue":
                await ready_business_page(guide.page,program["entry"])
                return
            break
        raise ValueError("人工协助已停止，未继续执行")
    async def wait_review():
        if guide:await guide.show("review")
        try:await asyncio.wait_for(review_events[id].wait(),3600)
        except asyncio.TimeoutError:pass
    review_events[id]=asyncio.Event()
    login_events[id]={"event":asyncio.Event(),"decision":None}
    async def wait_login(page):
        nonlocal guide
        slot=login_events[id]
        if r.get("guidedTask"):
            from .page_assist import PageAssist
            guide=PageAssist(page,program["entry"],page_action,download_batch=downloads.current_batch(folder(r)))
            guide.review_fields = {p.get("workflowField") for p in program["parameters"]}
            guide.file_count = sum(p["kind"]=="file" for p in program["parameters"])
            guide.mode="loginReplay"
            await guide.install()
        # This prompt is separate from workflow steps; no business operation
        # or recording occurs while the human prepares the session.
        r.update(status="REPLAY_LOGIN",error="");save(r)
        deadline=asyncio.get_running_loop().time()+900
        while asyncio.get_running_loop().time()<deadline and not page.is_closed():
            try:await asyncio.wait_for(slot["event"].wait(),1)
            except asyncio.TimeoutError:continue
            decision=slot["decision"];slot["event"].clear()
            if decision=="cancel":return False
            try:
                if program.get("version",1)>=3:await confirmed_entry(page,program)
                else:await ready_business_page(page,program["entry"])
            except ValueError as e:
                r["error"]=str(e);save(r)
                if guide:await guide.show("loginReplay",str(e),True)
                continue
            if guide:await guide.show("running")
            r.update(status="REPLAYING",error="");save(r);return True
        return False
    async def execute():
        try:
            hidden=os.environ.get("MANUAL_RECORDER_HEADLESS")=="true"
            result=await replay(program,params,files,folder(r)/"profile",report,**({"assist":assist} if r.get("guidedTask") and not hidden else {}),headless=hidden,review_wait=None if hidden else wait_review,prepare_wait=wait_login if not hidden or os.environ.get("MANUAL_RECORDER_TEST_LOGIN_PROMPT")=="true" else None)
            if result.get("status")=="CANCELLED_BEFORE_ACTION":
                r.update(status=previous_status,error="登录准备已取消，未运行业务步骤")
            elif r["status"]=="REPLAYING":
                r["status"]="REVIEW" if result["status"]=="AWAITING_BUSINESS_REVIEW" else ("BLOCKED" if result["submission"]!="NOT_STARTED" or result.get("attachmentUncertain") or result.get("attachmentSelected") else "CONFIGURED")
            if result.get("status")!="CANCELLED_BEFORE_ACTION":r["error"]=result.get("error","")
        except asyncio.CancelledError:
            if r["status"]=="REPLAY_LOGIN":
                info.update(status="CANCELLED_BEFORE_ACTION",submission="NOT_STARTED")
                r.update(status=previous_status,error="登录准备已中断，未运行业务步骤")
            elif r["status"]=="REPLAYING":
                info.update(status="STOPPED",submission="UNKNOWN" if info["submission"]!="NOT_STARTED" else "NOT_STARTED")
                r.update(status="BLOCKED",error="执行中断，请核对业务结果")
            raise
        except Exception as exc:
            if r["status"] in {"REVIEW","ACCEPTED","REJECTED","PUBLISHED"} and info["status"]=="AWAITING_BUSINESS_REVIEW":
                # A window teardown failure must not erase valid receipts.
                r["error"]="结果已保留，浏览器窗口已关闭。"
            else:
                info.update(status="FAILED",submission="UNKNOWN" if info["submission"]!="NOT_STARTED" else "NOT_STARTED",error=type(exc).__name__)
                r.update(status="BLOCKED" if info["submission"]!="NOT_STARTED" else "CONFIGURED",error="执行器启动或运行失败："+type(exc).__name__)
        finally:
            login_events.pop(id,None)
            save(r)
    jobs[id]=asyncio.create_task(execute());return status(r)

class LoginDecision(BaseModel):
    ready:bool
@app.post("/api/lab/{id}/login-ready")
async def login_ready(id,body:LoginDecision):
    r=get(id);slot=login_events.get(id)
    if r["status"]!="REPLAY_LOGIN" or not slot:raise HTTPException(409,"当前没有待登录的执行")
    slot["decision"]="continue" if body.ready else "cancel"
    slot["event"].set()
    return status(r)

class Accept(BaseModel):
    accepted:bool
    feedback:str=""
@app.post("/api/lab/{id}/review")
async def review(id,body:Accept):
    r=get(id)
    if r["status"]!="REVIEW":raise HTTPException(409,"没有待验收的实际执行")
    r["runs"][-1].update(accepted=body.accepted,feedback=body.feedback[:1000])
    r["status"]="ACCEPTED" if body.accepted else "REJECTED"
    if id in review_events:review_events[id].set()
    save(r);return status(r)

@app.post("/api/lab/{id}/publish")
async def publish(id):
    r=get(id);p=r.get("program");last=r["runs"][-1] if r["runs"] else {}
    if r["status"]!="ACCEPTED" or not last.get("accepted") or last.get("programHash")!=p.get("hash") or last.get("completed")!=len(p["steps"]):
        raise HTTPException(409,"只有完整重跑及人工验收通过的版本可以发布")
    if hash_program(p)!=p["hash"]:raise HTTPException(400,"版本哈希不一致")
    if p["hash"] not in r["published"]:
        persist(ROOT/"components"/(p["hash"]+".json"),p)
        persist_script(ROOT/"components"/(p["hash"]+".py"),as_python(p));r["published"].append(p["hash"])
    if r.get("recording"):
        r["recording"].update(replayVerified=True,publishedComponentHash=p["hash"])
    r["status"]="PUBLISHED";save(r);return status(r)

@app.get("/api/lab/{id}/recording/{kind}")
async def export_recording(id,kind):
    r=get(id);recording=r.get("recording")
    if not recording:raise HTTPException(409,"尚无已保存的录制")
    path=ROOT/"recordings"/(recording["componentHash"]+".json")
    if not path.exists():raise HTTPException(404,"录制文件不存在")
    program=json.loads(path.read_text())
    if hash_program(program)!=recording["componentHash"]:raise HTTPException(409,"录制文件校验不一致")
    if kind=="json":return PlainTextResponse(json.dumps(program,ensure_ascii=False,indent=2),media_type="application/json")
    if kind=="py":return PlainTextResponse(as_python(program),media_type="text/x-python")
    raise HTTPException(404,"未知导出格式")

@app.get("/api/lab/{id}/export/{kind}")
async def export(id,kind):
    r=get(id);p=r.get("program")
    if not p or p["hash"] not in r["published"]:raise HTTPException(409,"先验收并发布")
    if kind=="json":return PlainTextResponse(json.dumps(p,ensure_ascii=False,indent=2),media_type="application/json")
    if kind=="py":return PlainTextResponse(as_python(p),media_type="text/x-python")
    raise HTTPException(404,"未知导出格式")

demo_receipts=[]
@app.get("/demo",response_class=HTMLResponse)
async def demo():
    return """<!doctype html><html lang="zh-CN"><meta charset=utf-8><title>采购交付模拟页面</title><style>
body{font:16px system-ui;max-width:680px;margin:48px auto;color:#253950;padding:0 20px}label{display:block;margin:16px 0 6px}input,textarea{width:100%;padding:10px;border:1px solid #bfcddd;border-radius:6px;font:inherit}button{margin:16px 0;background:#2467c9;color:white;padding:11px 20px;border:0;border-radius:6px}textarea{min-height:120px}
</style><h1>采购成果交付 · 本地模拟</h1><p>仅用于人工录制测试，数据不会发送到任何邮箱。请使用虚构地址和测试文件。</p>
<label for="recipient">收件人</label><input id="recipient" value="" placeholder="test@example.test">
<label for="subject">主题</label><input id="subject">
<label for="body">正文</label><textarea id="body"></textarea>
<label for="files">附件</label><input id="files" type="file" multiple>
<button id="submit" type="button">提交模拟交付</button><p id="result"></p><a href="/demo/results">查看模拟回执</a>
<script>document.getElementById('submit').onclick=async()=>{const el=id=>document.getElementById(id);const fd=new FormData();for(const n of ['recipient','subject','body'])fd.append(n,el(n).value);for(const f of el('files').files)fd.append('files',f);let a=await fetch('/demo/receipt',{method:'POST',body:fd});el('result').textContent=a.ok?'模拟交付成功（没有发送真实邮件）':'模拟交付未完成'}</script></html>"""

@app.post("/demo/receipt")
async def demo_receipt(request:Request):
    import hashlib
    form=await request.form(max_files=10,max_fields=8,max_part_size=100000)
    files=[]
    for f in form.getlist("files"):
        data=await f.read(10*1024*1024+1)
        if len(data)>10*1024*1024:raise HTTPException(400,"附件超限")
        files.append({"name":f.filename,"size":len(data),"sha256":hashlib.sha256(data).hexdigest()})
    demo_receipts.append({"number":len(demo_receipts)+1,**{n:str(form.get(n,""))[:1000] for n in ("recipient","subject","body")},"files":files})
    if len(demo_receipts)>30:demo_receipts.pop(0)
    return {"simulated":True}
@app.get("/demo/results",response_class=HTMLResponse)
async def demo_results():
    from html import escape
    rows=[]
    for r in reversed(demo_receipts):
        files="".join(f"<li>{escape(f['name'])} · {f['size']} 字节</li>" for f in r["files"])
        rows.append(f"""<section><h2>第 {r['number']} 次模拟交付 · 成功</h2>
        <p><b>收件人：</b>{escape(r['recipient'])}</p><p><b>主题：</b>{escape(r['subject'])}</p>
        <p><b>正文：</b>{escape(r['body'])}</p><ul>{files}</ul></section>""")
    return """<!doctype html><meta charset=utf-8><title>模拟业务回执</title>
    <style>body{font:15px system-ui;max-width:800px;margin:40px auto;padding:0 20px;color:#30465b;background:#f5f7fa}section{background:#fff;border:1px solid #dce5ef;border-radius:12px;padding:20px;margin:15px 0}h2{font-size:18px;color:#268457}p{white-space:pre-wrap;overflow-wrap:anywhere}</style><h1>模拟业务回执</h1><p>这里只显示本地测试提交，没有发送邮件。</p>"""+("".join(rows) if rows else "<section>还没有模拟交付记录。</section>")
@app.get("/demo/results.json")
async def demo_results_data():return {"simulated":True,"receipts":demo_receipts}

@app.get("/demo/sample/{kind}")
async def demo_sample(kind):
    names={"flow":"flow.md","gaps":"gaps.md","report":"report.md"}
    if kind not in names:raise HTTPException(404,"未知测试文件")
    return PlainTextResponse("# Procurement fixture\nSynthetic test document: "+kind+"\n",media_type="text/markdown",
        headers={"Content-Disposition":f'attachment; filename="{names[kind]}"'})

# This endpoint is exclusively the local bridge for a waiting Studio step.
@app.get("/guided",response_class=HTMLResponse)
async def guided_bridge():
    origins=os.environ.get("MANUAL_STUDIO_ORIGINS","http://127.0.0.1:5188,http://127.0.0.1:5173,http://127.0.0.1:5174,http://localhost:5173").split(",")
    html=(Path(__file__).parent/"guided.html").read_text()
    return HTMLResponse(html.replace("__RECORDER_TOKEN__",TOKEN).replace("__STUDIO_ORIGINS__",json.dumps(origins)),
                        headers={"Content-Security-Policy":"frame-ancestors "+" ".join(origins)})

from . import meeting_export
meeting_export.install(app,ROOT,records,folder)

class GuidedStart(Create):
    taskId:uuid.UUID
    program:dict|None=None

@app.post("/api/lab/guided")
async def guided_start(body:GuidedStart):
    from .program import origin
    if not body.workflowId or not body.stepId:raise HTTPException(400,"缺少工序关联")
    key=str(body.taskId)
    binding={"workflowId":body.workflowId,"stepId":body.stepId}
    for item in records.values():
        if item.get("guidedTask")==key:
            if item.get("binding")!=binding:raise HTTPException(409,"当前网页操作属于其他工序")
            return status(item)
    if body.program is not None:
        p=body.program
        try:
            if p.get("version")!=3 or hash_program(p)!=p.get("hash") or origin(p["entry"])!=origin(body.url):
                raise ValueError("已保存的网页操作与当前网站不符")
            compile_native(p)
        except (ValueError,KeyError,TypeError,SyntaxError) as e:
            raise HTTPException(400,"已保存的网页操作未通过安全检查") from e
        item=get((await restore_component(RestoreComponent(**binding,program=p)))["id"])
        if item["status"] in {"REPLAYING","REPLAY_LOGIN","REVIEW","BLOCKED","RECORDING","LOGIN_OPEN"}:
            raise HTTPException(409,"上次办理还未核对，请先查看网站记录，避免重复提交")
        item.update(status="CONFIGURED",error="")
    else:
        item=get((await create(body))["id"])
    # A reused browser profile must never offer the preceding task's outputs.
    (folder(item)/"download-batch").unlink(missing_ok=True)
    item["guidedTask"]=key
    save(item)
    return status(item)
