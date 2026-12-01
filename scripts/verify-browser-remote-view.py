"""Synthetic transport/UI acceptance, not a real website or model execution.

Exercises the production noVNC component, pool ticket endpoint, real WebSocket
bridge and slot-local TCP connection. A tiny local RFB fixture serves a solid
frame solely to test view/control transitions; no business data is used.
Run with worker-python/.venv-browser-agent/bin/python and a local Vite frontend.
"""
import asyncio
from contextlib import suppress
import json
import os
from pathlib import Path
import socket
import struct
import sys
import tempfile
from types import SimpleNamespace
import uuid

ROOT=Path(__file__).resolve().parents[1]
sys.path.insert(0,str(ROOT/'worker-python'))
sys.path.append(str(ROOT/'worker-python/.venv312/lib/python3.12/site-packages'))
for key in list(os.environ):
    if key.lower().endswith('_proxy'):os.environ.pop(key,None)
import httpx
import uvicorn
from starlette.applications import Starlette
from starlette.responses import JSONResponse
from starlette.routing import Route
from playwright.async_api import async_playwright,expect
from a2a.types import TaskState
from app.browser_agent.remote_view import RemoteView
from app.browser_pool.service import BrowserPool

TOKEN='acceptance-only-'+uuid.uuid4().hex
TASK=str(uuid.uuid4());OWNER='synthetic-test-user'
AUTH={'Authorization':'Bearer '+TOKEN,'X-Finflow-Owner':OWNER}


async def rfb_fixture(reader,writer,interactive,observed):
    """Only the basic RFB handshake/raw frame needed for a local synthetic test."""
    async def send(data):writer.write(data);await writer.drain()
    try:
        await send(b'RFB 003.008\n');await reader.readexactly(12)
        await send(b'\x01\x01');await reader.readexactly(1);await send(b'\0'*4);await reader.readexactly(1)
        width,height=640,400;name=b'Synthetic browser transport fixture'
        pixel=struct.pack('!BBBBHHHBBBxxx',32,24,0,1,255,255,255,16,8,0)
        await send(struct.pack('!HH',width,height)+pixel+struct.pack('!I',len(name))+name)
        sent=False
        while True:
            kind=(await reader.readexactly(1))[0]
            if kind==0:await reader.readexactly(19)
            elif kind==2:
                n=struct.unpack('!H',(await reader.readexactly(3))[1:])[0];await reader.readexactly(n*4)
            elif kind==3:
                await reader.readexactly(9)
                if not sent:
                    color=b'\xe8\xdb\xc3\x00' if not interactive else b'\xd0\xe8\xc9\x00'
                    await send(b'\0\0\0\x01'+struct.pack('!HHHHi',0,0,width,height,0)+color*(width*height));sent=True
            elif kind==4:
                await reader.readexactly(7);observed.append(('key',interactive))
            elif kind==5:
                await reader.readexactly(5);observed.append(('pointer',interactive))
            elif kind==6:
                length=struct.unpack('!I',(await reader.readexactly(7))[3:])[0];await reader.readexactly(length)
            else:break
    except (asyncio.IncompleteReadError,OSError):pass
    finally:writer.close();await writer.wait_closed()


async def launch(app,port=0):
    sock=socket.socket();sock.setsockopt(socket.SOL_SOCKET,socket.SO_REUSEADDR,1);sock.bind(('127.0.0.1',port));sock.listen(50);sock.setblocking(False)
    server=uvicorn.Server(uvicorn.Config(app,host='127.0.0.1',port=sock.getsockname()[1],log_level='warning',access_log=False))
    job=asyncio.create_task(server.serve(sockets=[sock]));addr=sock.getsockname()[1]
    for _ in range(100):
        if server.started:return server,job,addr
        if job.done():await job
        await asyncio.sleep(.05)
    raise RuntimeError('test server did not start')


async def main():
    base=os.getenv('FINFLOW_TEST_FRONTEND','http://127.0.0.1:5174');os.environ['BROWSER_VIEW_ALLOWED_ORIGINS']=base
    entries=[];jobs=[];servers=[];page_path=ROOT/'frontend'/('remote-view-acceptance-'+uuid.uuid4().hex+'.html')
    try:
        view_server=await asyncio.start_server(lambda r,w:rfb_fixture(r,w,False,entries),'127.0.0.1',0)
        control_server=await asyncio.start_server(lambda r,w:rfb_fixture(r,w,True,entries),'127.0.0.1',0)
        servers.extend([view_server,control_server]);os.environ['BROWSER_VNC_VIEW_PORT']=str(view_server.sockets[0].getsockname()[1]);os.environ['BROWSER_VNC_CONTROL_PORT']=str(control_server.sockets[0].getsockname()[1])
        view=RemoteView(enabled=True);e=SimpleNamespace(slot_active=True,focus=object(),task=SimpleNamespace(id=TASK,status=SimpleNamespace(state=TaskState.working),metadata={}),interaction={},prompt_id=0,takeover_requested=False,replay=False)
        async def status(req):
            body=await req.json();allowed=req.headers.get('x-finflow-owner')==OWNER and req.headers.get('authorization')==AUTH['Authorization'] and body.get('taskId')==TASK
            return JSONResponse(view.status(e) if allowed else {'available':False})
        # Keep the ASGI receive/send primitives, instead of passing an already wrapped WebSocket.
        async def worker(scope,receive,send):
            if scope['type']=='websocket':
                from urllib.parse import parse_qs
                headers=dict(scope.get('headers',[]));q=parse_qs(scope.get('query_string',b'').decode());allowed=headers.get(b'x-finflow-owner',b'').decode()==OWNER and headers.get(b'authorization',b'').decode()==AUTH['Authorization'] and q.get('taskId',[''])[0]==TASK
                if not allowed:
                    from starlette.websockets import WebSocket
                    return await WebSocket(scope,receive=receive,send=send).close(code=1008)
                return await view.serve(scope,receive,send,e,q.get('mode',['view'])[0],int(q.get('promptId',['0'])[0]))
            return await worker_http(scope,receive,send)
        worker_http=Starlette(routes=[Route('/viewer/status',status,methods=['POST'])])
        ws,job,port=await launch(worker);jobs.append((ws,job))
        with tempfile.TemporaryDirectory(prefix='finflow-view-test-') as temp:
            pool=BrowserPool({'slot-a':f'http://127.0.0.1:{port}'},Path(temp)/'routes.sqlite3',TOKEN)
            broker,job,bport=await launch(pool.app(),8004);jobs.append((broker,job))
            page_path.write_text('<!doctype html><html><body style="margin:0"><div id="test-root" style="height:100vh"></div><script type="module">import {createApp,h} from "vue";import View from "/src/components/BrowserLiveView.vue";createApp({render:()=>h(View,{taskId:'+json.dumps(TASK)+'})}).mount("#test-root");</script></body></html>')
            async with httpx.AsyncClient(base_url=f'http://127.0.0.1:{bport}',trust_env=False) as client,async_playwright() as pw:
                engine=os.getenv('FINFLOW_TEST_BROWSER','chromium');browser=await getattr(pw,engine).launch();page=await browser.new_page(viewport={'width':1280,'height':800});errors=[];page.on('pageerror',lambda err:errors.append(str(err)))
                async def api_route(route):
                    url=route.request.url
                    if url.endswith('/viewer'):
                        if route.request.method=='GET':response=await client.post('/viewer/status',headers=AUTH,json={'taskId':TASK})
                        else:response=await client.post('/viewer/ticket',headers=AUTH,json={'taskId':TASK,**json.loads(route.request.post_data)})
                        await route.fulfill(status=response.status_code,json=response.json());return
                    if url.endswith('/takeover'):
                        e.task.status.state=TaskState.input_required;e.interaction={'kind':'LOGIN'};e.prompt_id+=1
                    elif url.endswith('/resume'):
                        e.task.status.state=TaskState.working;await view.revoke(TASK)
                    await route.fulfill(status=200,json={})
                await page.route('**/api/browser/agent-tasks/**',api_route);await page.goto(base+'/'+page_path.name)
                await expect(page.locator('.vnc-canvas.visible canvas')).to_be_visible(timeout=20000)
                await expect(page.get_by_text('Agent 正在操作',exact=True)).to_be_visible();await page.locator('.vnc-canvas canvas').click();await asyncio.sleep(.3)
                assert not entries,'view-only canvas emitted input'
                await page.get_by_role('button',name='接管',exact=True).click();await expect(page.get_by_text('你正在操作',exact=True)).to_be_visible();await expect(page.locator('.vnc-canvas.visible canvas')).to_be_visible(timeout=20000)
                await page.locator('.vnc-canvas canvas').click();await asyncio.sleep(.3);assert any(mode for _,mode in entries),'control canvas did not deliver pointer input'
                await page.get_by_role('button',name='交还 Agent',exact=True).click();await expect(page.get_by_text('Agent 正在操作',exact=True)).to_be_visible();await expect(page.locator('.vnc-canvas.visible canvas')).to_be_visible(timeout=20000)
                assert not errors,errors;await page.screenshot(path=str(ROOT/f'.run/novnc-synthetic-{engine}-ui-verification.png'));await browser.close()
            print('PASS: real noVNC client, one-time tickets, WS/TCP bridge, view-only and control transitions (synthetic RFB source).')
    finally:
        page_path.unlink(missing_ok=True)
        for server,job in reversed(jobs):server.should_exit=True
        await asyncio.gather(*(job for _,job in jobs),return_exceptions=True)
        for s in servers:s.close();await s.wait_closed()

if __name__=='__main__':asyncio.run(main())
