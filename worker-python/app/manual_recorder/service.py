"""Single-user loopback-only preview; deliberately isolated from Nexus dev data."""
import asyncio
import json
import os
import secrets
import uuid
from contextlib import asynccontextmanager
from pathlib import Path
from fastapi import FastAPI, HTTPException, Request
from fastapi.responses import HTMLResponse, PlainTextResponse
from pydantic import BaseModel
from .engine import Codegen, persist, replay
from .program import canonical_url, import_codegen, configure, as_python, hash_program

ROOT=Path(os.environ.get("MANUAL_RECORDER_DATA_DIR",".local-runtime/manual-recording")).resolve()
TOKEN=secrets.token_urlsafe(32)
records={}; browsers={}; jobs={}; review_events={}

def save(record):
    persist(ROOT/"drafts"/record["id"]/"state.json",record)
def folder(record):return ROOT/"drafts"/record["id"]

def retain_recording(record, program):
    # A demonstrated operation is saved immediately, independent of replay or
    # the parent workflow's business status.
    digest=program["hash"]
    persist(ROOT/"recordings"/(digest+".json"),program)
    record.update(program=program,status="DRAFT",error="",recording={
        "componentHash":digest, "stepCount":len(program["steps"]),
        "state":"RECORDED", "replayVerified":False,
        "binding":record.get("binding")
    })

def get(id):
    if id not in records:raise HTTPException(404,"录制工序不存在")
    return records[id]
def status(record):
    result=dict(record)
    if record.get("program"):result["python"]=as_python(record["program"])
    browser=browsers.get(record["id"])
    result["browserRunning"]=bool(browser and browser.process and browser.process.poll() is None)
    return result

@asynccontextmanager
async def lifespan(app):
    ROOT.mkdir(parents=True,exist_ok=True,mode=0o700)
    for p in (ROOT/"drafts").glob("*/state.json"):
        r=json.loads(p.read_text())
        if r["status"] in {"RECORDING","LOGIN_OPEN"}:
            r.update(status="ERROR",error="录制进程已中断，请重新开始或导入完整 Codegen 文件")
            (p.parent/"codegen-private.py").unlink(missing_ok=True);save(r)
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

@app.get("/api/lab/{id}")
async def detail(id):return status(get(id))

@app.post("/api/lab/{id}/login")
@app.post("/api/lab/{id}/record")
async def start(id,request:Request):
    r=get(id)
    if r["status"] not in {"NEW","READY","ERROR","DRAFT"}:raise HTTPException(409,"当前状态不可启动录制")
    if any(b.process and b.process.poll() is None for b in browsers.values()) or any(not t.done() for t in jobs.values()):
        raise HTTPException(409,"请先结束现有浏览器任务")
    b=browsers.setdefault(id,Codegen(folder(r),r["url"]))
    record=request.url.path.endswith("/record")
    try:b.start(record=record)
    except (OSError,ValueError) as e:raise HTTPException(400,"无法启动本地 Playwright 窗口："+type(e).__name__)
    r.update(status="RECORDING" if record else "LOGIN_OPEN",error="")
    save(r);return status(r)

@app.post("/api/lab/{id}/stop")
async def stop(id):
    r=get(id)
    if r["status"] not in {"RECORDING","LOGIN_OPEN"}:raise HTTPException(409,"没有进行中的录制")
    b=browsers.get(id)
    if not b:raise HTTPException(409,"录制进程不可用")
    await asyncio.to_thread(b.stop)
    if r["status"]=="LOGIN_OPEN":r.update(status="READY",error="")
    else:
        try:
            retain_recording(r,import_codegen(b.take_source(),r["url"],r["title"]))
        except (ValueError,SyntaxError,OSError) as e:
            r.update(status="ERROR",error=str(e) if isinstance(e,ValueError) else "Codegen 输出无法解析")
    save(r);return status(r)

@app.post("/api/lab/{id}/import")
async def import_source(id,body:Import):
    r=get(id)
    if r["status"] not in {"NEW","READY","ERROR","DRAFT"}:raise HTTPException(409,"当前状态不可导入")
    try:retain_recording(r,import_codegen(body.source,r["url"],r["title"]))
    except (SyntaxError,ValueError) as e:raise HTTPException(400,str(e) if isinstance(e,ValueError) else "无效的 Codegen Python")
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
    info={"id":rid,"programHash":program["hash"],"status":"RUNNING","completed":0,"total":len(program["steps"]),"submission":"NOT_STARTED","entries":[]}
    r["runs"].append(info);r.update(status="REPLAYING",error="");save(r)
    def report(receipt):
        info.update(json.loads(json.dumps(receipt)))
        if receipt.get("status")=="AWAITING_BUSINESS_REVIEW" and r["status"]=="REPLAYING":r["status"]="REVIEW"
        save(r)
    async def wait_review():
        try:await asyncio.wait_for(review_events[id].wait(),3600)
        except asyncio.TimeoutError:pass
    review_events[id]=asyncio.Event()
    async def execute():
        try:
            hidden=os.environ.get("MANUAL_RECORDER_HEADLESS")=="true"
            result=await replay(program,params,files,folder(r)/"profile",report,headless=hidden,review_wait=None if hidden else wait_review)
            if r["status"]=="REPLAYING":
                r["status"]="REVIEW" if result["status"]=="AWAITING_BUSINESS_REVIEW" else ("BLOCKED" if result["submission"]!="NOT_STARTED" or result.get("attachmentUncertain") or result.get("attachmentSelected") else "CONFIGURED")
            r["error"]=result.get("error","")
        except asyncio.CancelledError:
            if r["status"]=="REPLAYING":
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
        finally:save(r)
    jobs[id]=asyncio.create_task(execute());return status(r)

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
        persist(ROOT/"components"/(p["hash"]+".json"),p);r["published"].append(p["hash"])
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
