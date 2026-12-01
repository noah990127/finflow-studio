"""Real Linux display/Chromium transport smoke fixture, no browser-use model loop."""
import asyncio
from contextlib import asynccontextmanager,suppress
from http.server import BaseHTTPRequestHandler,ThreadingHTTPServer
import os
import threading
from types import SimpleNamespace
import uuid
from starlette.applications import Starlette
from starlette.requests import Request
from starlette.responses import JSONResponse
from starlette.routing import Route
from starlette.websockets import WebSocket
from urllib.parse import parse_qs
from app.browser_agent.remote_view import DisplayLease,RemoteView

view=RemoteView(enabled=True);secret=os.environ['BROWSER_AGENT_TOKEN'];current=None;clicked=threading.Event()
class Page(BaseHTTPRequestHandler):
    def do_GET(self):
        if self.path=='/done':clicked.set()
        body=('''<!doctype html><html><meta charset="utf-8"><title>Nexus real Chromium transport</title>
        <body style="margin:0;background:#f2f6fb;font:20px system-ui;color:#253d5b"><main style="height:100vh;display:grid;place-items:center">
        <div style="text-align:center"><h1>Remote browser acceptance</h1><p>Actual Linux Chromium · synthetic page</p>
        '''+('<h2>Pointer operation verified</h2>' if self.path=='/done' else '<a href="/done" style="position:absolute;inset:0;display:grid;place-items:center"><span style="background:#236dcc;color:white;padding:20px 40px;border-radius:8px;margin-top:150px">Click to verify</span></a>')+'</div></main></body></html>').encode()
        self.send_response(200);self.send_header('Content-Type','text/html;charset=utf-8');self.end_headers();self.wfile.write(body)
    def log_message(self,*_):pass
server=ThreadingHTTPServer(('127.0.0.1',18080),Page);threading.Thread(target=server.serve_forever,daemon=True).start()


def state(name):return SimpleNamespace(value=name)
def auth(headers):return headers.get('authorization')=='Bearer '+secret and headers.get('x-finflow-owner')
def as_task(e):return {'id':e.task.id,'status':{'state':e.task.status.state.value,'message':{'parts':[{'text':'Actual Chromium pointer input verified on local synthetic page' if e.task.status.state.value=='completed' else 'Local transport smoke'}]}}}
async def run(e):
    try:
        async with DisplayLease():
            chrome=await asyncio.create_subprocess_exec(os.environ['BROWSER_EXECUTABLE_PATH'],'--no-sandbox','--disable-dev-shm-usage','--no-first-run','--no-default-browser-check','--kiosk','--user-data-dir=/tmp/synthetic-chrome-'+e.task.id,'http://127.0.0.1:18080/',stdout=asyncio.subprocess.DEVNULL,stderr=asyncio.subprocess.DEVNULL)
            try:
                await asyncio.sleep(2);assert chrome.returncode is None;e.slot_active=True;e.focus=object();e.task.status.state=state('working')
                await e.done.wait()
            finally:
                e.slot_active=False;await view.revoke(e.task.id,all_views=True)
                if chrome.returncode is None:
                    chrome.terminate();await chrome.wait()
    except asyncio.CancelledError:raise
    except Exception:e.task.status.state=state('failed')

async def rpc(req):
    global current
    owner=auth(req.headers)
    if not owner:return JSONResponse({'error':'Unauthorized'},403)
    body=await req.json();method=body['method'];params=body['params']
    if method=='message/send':
        m=params['message'];cmd=m.get('metadata',{}).get('command')
        if not m.get('taskId'):
            if current:return JSONResponse({'error':'Only one fixture task'},409)
            current=SimpleNamespace(owner=owner,task=SimpleNamespace(id=str(uuid.uuid4()),status=SimpleNamespace(state=state('submitted')),metadata={}),slot_active=False,focus=None,interaction={},prompt_id=0,takeover_requested=False,replay=False,done=asyncio.Event())
            current.job=asyncio.create_task(run(current))
        elif not current or owner!=current.owner or m['taskId']!=current.task.id:return JSONResponse({'error':'Not found'},404)
        elif cmd=='takeover':current.task.status.state=state('input-required');current.interaction={'kind':'LOGIN'};current.prompt_id+=1
        elif cmd=='resume':
            current.task.status.state=state('working');await view.revoke(current.task.id)
            if clicked.is_set():current.task.status.state=state('completed');current.done.set()
            else:current.task.status.state=state('failed');current.done.set()
    elif not current or owner!=current.owner or params.get('id')!=current.task.id:return JSONResponse({'error':'Not found'},404)
    elif method=='tasks/cancel':current.task.status.state=state('canceled');current.done.set()
    return JSONResponse({'jsonrpc':'2.0','id':body['id'],'result':as_task(current)})

async def viewer(req):
    owner=auth(req.headers);body=await req.json()
    return JSONResponse(view.status(current) if current and owner==current.owner and body.get('taskId')==current.task.id else {'available':False})
async def health(req):return JSONResponse({'capabilities':['archived-replay-v1','remote-view-v1']})
@asynccontextmanager
async def lifespan(app):
    yield
    if current:
        current.done.set();await asyncio.gather(current.job,return_exceptions=True)
http_app=Starlette(routes=[Route('/health',health),Route('/',rpc,methods=['POST']),Route('/viewer/status',viewer,methods=['POST'])],lifespan=lifespan)
async def app(scope,receive,send):
    if scope['type']!='websocket':return await http_app(scope,receive,send)
    headers={k.decode():v.decode() for k,v in scope.get('headers',[])};q=parse_qs(scope.get('query_string',b'').decode());owner=auth(headers)
    if not current or owner!=current.owner or q.get('taskId',[''])[0]!=current.task.id:return await WebSocket(scope,receive,send).close(code=1008)
    return await view.serve(scope,receive,send,current,q.get('mode',['view'])[0],int(q.get('promptId',['0'])[0]))
