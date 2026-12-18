"""Owner-affine browser slot pool and narrowly scoped live-view gateway.

A2A and procedure contracts are unchanged. The pool does not expose worker API,
VNC or browser debugging ports. Add slots without changing assigned user routes.
"""
import asyncio
from .._desktop_boundary import enforce as _server_boundary
_server_boundary()
from contextlib import suppress, closing
import hmac
import json
import os
from pathlib import Path
import re
import secrets
import sqlite3
import time
from urllib.parse import urlsplit, urlencode
import httpx
from starlette.applications import Starlette
from starlette.requests import Request
from starlette.responses import JSONResponse, Response
from starlette.routing import Route, WebSocketRoute
from starlette.websockets import WebSocketDisconnect
import websockets
from .desktop import DesktopRouter, CAPABILITIES

PATHS={'/','/viewer/status','/procedures/export','/procedures/validate','/procedures/repair','/procedures/progress','/procedures/source-assessment'}


class OwnerRoutes:
    """Persist affinity, including archive and profile location. Never auto-migrate."""
    def __init__(self,path,slots):
        self.path=Path(path);self.path.parent.mkdir(parents=True,exist_ok=True)
        self.slots=slots
        with closing(self.connect()) as conn, conn:
            conn.execute('CREATE TABLE IF NOT EXISTS owner_route (owner TEXT PRIMARY KEY, slot TEXT NOT NULL)')
        self.path.chmod(0o600)

    def connect(self):return sqlite3.connect(self.path,timeout=5)

    def route(self,owner):
        def existing_slot(conn):
            entry=conn.execute('SELECT slot FROM owner_route WHERE owner=?',(owner,)).fetchone()
            if entry and entry[0] not in self.slots:raise ValueError('原浏览器节点不可用，需由管理员迁移登录态与历史；不会切换节点')
            return entry[0] if entry else None
        with closing(self.connect()) as conn, conn:
            # Most status/view requests only read an existing affinity. Serialize
            # just new allocation, and recheck after taking the allocation lock.
            existing=existing_slot(conn)
            if existing:return existing
            conn.execute('BEGIN IMMEDIATE')
            existing=existing_slot(conn)
            if existing:return existing
            counts=dict(conn.execute('SELECT slot,count(*) FROM owner_route GROUP BY slot'))
            slot=min(self.slots,key=lambda s:(counts.get(s,0),s))
            conn.execute('INSERT INTO owner_route VALUES (?,?)',(owner,slot))
            return slot


def configured_slots(text):
    slots={}
    for item in text.split(','):
        name,sep,url=item.strip().partition('=');parts=urlsplit(url)
        if not sep or not re.fullmatch('[a-z0-9-]{1,40}',name) or name in slots or parts.scheme not in {'http','https'} or not parts.hostname or parts.username or parts.password or parts.path not in {'','/'} or parts.query or parts.fragment:
            raise ValueError('Invalid BROWSER_POOL_SLOTS')
        slots[name]=url.rstrip('/')
    if not slots:raise ValueError('No browser slots configured')
    return slots


class BrowserPool:
    def __init__(self,slots,route_file,token,*,clock=time.monotonic,transport=None,desktop=False):
        self.slots=slots;self.routes=OwnerRoutes(route_file,slots);self.token=token;self.clock=clock
        self.tickets={};self.transport=transport
        self.desktop = DesktopRouter(self.routes, os.environ.get("BROWSER_DESKTOP_GRANT_URL",""), token) if desktop else None

    def actor(self,request):
        auth=request.headers.get('authorization','');actor=request.headers.get('x-finflow-owner','')
        if len(self.token)<32 or not hmac.compare_digest(auth,'Bearer '+self.token) or not actor or len(actor)>200:
            return None
        return actor

    async def call(self,slot,path,actor,body):
        async with httpx.AsyncClient(transport=self.transport,trust_env=False,timeout=httpx.Timeout(18)) as client:
            return await client.post(self.slots[slot]+path,json=body,headers={'Authorization':'Bearer '+self.token,'X-Finflow-Owner':actor})

    async def health(self,request):
        if self.desktop:
            return JSONResponse(dict(status="ok",engine="browser-use",capabilities=CAPABILITIES))
        async def ready(url):
            try:
                async with httpx.AsyncClient(transport=self.transport,trust_env=False,timeout=3) as client:
                    r=await client.get(url+'/health')
                    return set(r.json().get('capabilities',[])) if r.is_success else set()
            except (httpx.HTTPError,ValueError):return set()
        available=await asyncio.gather(*(ready(url) for url in self.slots.values()))
        online=sum('archived-replay-v1' in caps for caps in available)
        capabilities=['archived-replay-v1','remote-view-v1']
        for capability in ('project-attachments-v1','attachment-evidence-v2','read-only-verification-v1','component-delivery-v1'):
            if available and all(capability in caps for caps in available):capabilities.append(capability)
        return JSONResponse({'status':'ok' if online==len(self.slots) else 'degraded' if online else 'unavailable',
                             'engine':'browser-use','capabilities':capabilities,
                             'slotCount':len(self.slots),'onlineSlots':online},status_code=200 if online else 503)

    async def forward(self,request):
        actor=self.actor(request)
        if not actor:return JSONResponse({'error':'Unauthorized'},403)
        if self.desktop:
            try:
                data = await request.json()
                if not isinstance(data,dict):raise ValueError
                return await self.desktop.forward(actor,request.url.path.removeprefix("/desktop-route"),data)
            except ValueError:return JSONResponse({"error":"Invalid request"},400)
        if request.url.path=="/desktop/manage":return JSONResponse({"mode":"server"})
        if request.url.path not in PATHS:return JSONResponse({'error':'Not found'},404)
        try:
            body=await request.json();slot=self.routes.route(actor)
            result=await self.call(slot,request.url.path,actor,body)
            return Response(result.content,status_code=result.status_code,media_type='application/json')
        except ValueError as error:return JSONResponse({'error':str(error)},409)
        except httpx.HTTPError:return JSONResponse({'error':'浏览器节点连接异常，任务状态需核对，不会自动重新派发'},503)

    async def ticket(self,request):
        if self.desktop:return JSONResponse({"error":"请查看本人电脑的浏览器窗口"},409)
        actor=self.actor(request)
        if not actor:return JSONResponse({'error':'Unauthorized'},403)
        try:
            body=await request.json()
            if not isinstance(body,dict):return JSONResponse({'error':'Invalid view request'},400)
            task_id=body.get('taskId','');mode=body.get('mode','view')
            if not isinstance(task_id,str) or not isinstance(mode,str) or not re.fullmatch('[a-f0-9-]{36}',task_id) or mode not in {'view','control'}:return JSONResponse({'error':'Invalid view request'},400)
            slot=self.routes.route(actor)
            response=await self.call(slot,'/viewer/status',actor,{'taskId':task_id});response.raise_for_status();status=response.json()
            if not status.get('available') or mode=='control' and not status.get('interactive'):
                return JSONResponse({'error':'当前没有可用的浏览器画面或人工接管权限'},409)
            now=self.clock();self.tickets={k:v for k,v in self.tickets.items() if v['expires']>now}
            if len(self.tickets)>=1000:return JSONResponse({'error':'浏览器画面连接过多，请稍后重试'},429)
            ticket=secrets.token_urlsafe(32)
            self.tickets[ticket]={'actor':actor,'slot':slot,'task':task_id,'mode':mode,'prompt':status['promptId'],'expires':now+45}
            return JSONResponse({'path':'/browser-view/socket?ticket='+ticket,'mode':mode,'promptId':status['promptId']},headers={'Cache-Control':'no-store'})
        except (ValueError,KeyError,httpx.HTTPError):return JSONResponse({'error':'浏览器画面暂不可用'},503)

    def valid_origin(self,ws):
        origin=ws.headers.get('origin','')
        configured={s.strip().rstrip('/') for s in os.environ.get('BROWSER_VIEW_ALLOWED_ORIGINS','').split(',') if s.strip()}
        if configured:return origin in configured
        scheme=ws.headers.get('x-forwarded-proto','https');host=ws.headers.get('host','')
        return scheme in {'http','https'} and bool(host) and origin==f'{scheme}://{host}'

    async def view(self,ws):
        if not self.valid_origin(ws):await ws.close(code=1008);return
        ticket=self.tickets.pop(ws.query_params.get('ticket',''),None)
        if not ticket or ticket['expires']<=self.clock():await ws.close(code=1008);return
        target=self.slots[ticket['slot']].replace('https://','wss://',1) if self.slots[ticket['slot']].startswith('https://') else self.slots[ticket['slot']].replace('http://','ws://',1)
        url=target+'/viewer/socket?'+urlencode({'taskId':ticket['task'],'mode':ticket['mode'],'promptId':ticket['prompt']})
        jobs=[]
        try:
            async with websockets.connect(url,additional_headers={'Authorization':'Bearer '+self.token,'X-Finflow-Owner':ticket['actor']},subprotocols=['binary'],proxy=None,open_timeout=5,max_size=2*1024*1024,compression=None) as upstream:
                await ws.accept(subprotocol='binary' if 'binary' in ws.scope.get('subprotocols',[]) else None)
                async def send_frames():
                    async for frame in upstream:
                        if not isinstance(frame,bytes):return
                        await ws.send_bytes(frame)
                async def receive_frames():
                    while True:
                        frame=await ws.receive_bytes()
                        if len(frame)>1024*1024:return
                        await upstream.send(frame)
                jobs=[asyncio.create_task(send_frames()),asyncio.create_task(receive_frames())]
                await asyncio.wait(jobs,return_when=asyncio.FIRST_COMPLETED)
        except (WebSocketDisconnect,websockets.WebSocketException,OSError,TimeoutError,RuntimeError):pass
        finally:
            for job in jobs:job.cancel()
            await asyncio.gather(*jobs,return_exceptions=True)
            with suppress(Exception):await ws.close()

    def app(self):
        desktop_routes = [WebSocketRoute("/browser-desktop/socket", self.desktop.socket),
                          Route("/desktop-route/health",self.health),
                          Route("/desktop-route/{operation:path}",self.forward,methods=["POST"])] if self.desktop else []
        return Starlette(routes=desktop_routes+[Route("/desktop/manage",self.forward,methods=["POST"]),Route('/health',self.health),Route('/viewer/ticket',self.ticket,methods=['POST']),Route('/viewer/status',self.forward,methods=['POST']),WebSocketRoute('/browser-view/socket',self.view),Route('/',self.forward,methods=['POST']),Route('/procedures/{path}',self.forward,methods=['POST'])])


def create_app():
    slots=configured_slots(os.environ['BROWSER_POOL_SLOTS']);token=os.environ.get('BROWSER_AGENT_TOKEN','')
    if len(token)<32:raise ValueError('BROWSER_AGENT_TOKEN must have at least 32 characters')
    mode=os.environ.get("BROWSER_EXECUTION_MODE","desktop")
    if mode not in ("desktop","server"):raise ValueError("Invalid BROWSER_EXECUTION_MODE")
    return BrowserPool(slots,os.environ.get('BROWSER_POOL_ROUTE_FILE','/data/routes.sqlite3'),token,desktop=mode=="desktop").app()
