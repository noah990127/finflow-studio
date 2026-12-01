"""Owner-scoped remote viewer and slot admission regression tests."""
import asyncio
from types import SimpleNamespace
from unittest.mock import AsyncMock
import uuid

import httpx
import pytest
from app.browser_pool.service import BrowserPool, OwnerRoutes, configured_slots
from app.browser_agent.remote_view import RemoteView
from test_browser_agent import setup, start, wait_state, owner, request, Queue, TaskState

TOKEN='test-browser-token-not-for-deployment-123456'
TASK=str(uuid.uuid4())


def test_owner_routes_persist_and_add_slots_without_moving_profiles(tmp_path):
    path=tmp_path/'routes.sqlite3';slots={'a':'http://a:8003','b':'http://b:8003'}
    r=OwnerRoutes(path,slots);assert r.route('alice')=='a';assert r.route('bob')=='b'
    larger=OwnerRoutes(path,{**slots,'c':'http://c:8003'});assert larger.route('alice')=='a';assert larger.route('bob')=='b';assert larger.route('carol')=='c'
    with pytest.raises(ValueError,match='不会切换节点'):OwnerRoutes(path,{'b':slots['b']}).route('alice')
    with pytest.raises(ValueError):configured_slots('a=http://a:8003/path')


@pytest.mark.asyncio
async def test_pool_view_ticket_requires_owner_active_task_and_handoff(tmp_path):
    calls=[]
    def worker(req):
        calls.append((req.headers.get('x-finflow-owner'),req.url.host,req.url.path))
        if req.url.path=='/viewer/status':
            return httpx.Response(200,json={'available':req.headers.get('x-finflow-owner')=='alice','interactive':False,'promptId':2,'state':'working'})
        return httpx.Response(200,json={'jsonrpc':'2.0','result':{'id':TASK}})
    pool=BrowserPool({'a':'http://a:8003','b':'http://b:8003'},tmp_path/'routes.sqlite3',TOKEN,transport=httpx.MockTransport(worker))
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=pool.app()),base_url='http://test') as c:
        request={'taskId':TASK,'mode':'view'};auth=lambda actor:{'Authorization':'Bearer '+TOKEN,'X-Finflow-Owner':actor}
        assert (await c.post('/viewer/ticket',json=request)).status_code==403
        assert (await c.post('/viewer/ticket',json=request,headers=auth('bob'))).status_code==409
        assert (await c.post('/viewer/ticket',json={**request,'mode':'control'},headers=auth('alice'))).status_code==409
        response=await c.post('/viewer/ticket',json=request,headers=auth('alice'));assert response.status_code==200
        assert response.headers['cache-control']=='no-store';ticket=response.json()['path'].split('ticket=')[1]
        assert pool.tickets[ticket]['actor']=='alice' and pool.tickets[ticket]['task']==TASK and pool.tickets[ticket]['mode']=='view'
        assert len(ticket)>32 and TOKEN not in response.text
        await c.post('/',headers=auth('alice'),json={'method':'tasks/get','params':{'id':TASK}})
        alice_hosts={host for actor,host,_ in calls if actor=='alice'};bob_hosts={host for actor,host,_ in calls if actor=='bob'};assert alice_hosts.isdisjoint(bob_hosts)
        assert (await c.post('/procedures/unknown',headers=auth('alice'),json={})).status_code==404


def test_viewer_mode_is_server_authoritative_and_approval_stays_read_only():
    view=RemoteView(enabled=True)
    e=SimpleNamespace(slot_active=True,focus=object(),task=SimpleNamespace(id=TASK,status=SimpleNamespace(state=TaskState.working),metadata={}),interaction={},prompt_id=3,takeover_requested=False,replay=False)
    assert view.status(e)=={'available':True,'interactive':False,'promptId':3,'state':'working','takeoverRequested':False,'canTakeover':True}
    e.task.status.state=TaskState.input_required;e.interaction={'kind':'APPROVAL'};assert not view.status(e)['interactive']
    e.interaction={'kind':'LOGIN'};assert view.status(e)['interactive']
    e.slot_active=False;assert not view.status(e)['available']


@pytest.mark.asyncio
async def test_control_connections_are_revoked_before_agent_resume():
    view=RemoteView(enabled=True)
    def writer():return SimpleNamespace(close=AsyncMock(),wait_closed=AsyncMock())
    from unittest.mock import Mock
    a=writer();a.close=Mock();b=writer();b.close=Mock()
    view.connections[TASK]={1:(True,a),2:(False,b)}
    await view.revoke(TASK);a.close.assert_called_once();a.wait_closed.assert_awaited_once();b.close.assert_not_called()
    await view.revoke(TASK,all_views=True);b.close.assert_called_once()


@pytest.mark.asyncio
async def test_one_browser_per_slot_and_owner_queue(setup,monkeypatch):
    store,executor,runtime=setup
    executor.remote_view.enabled=True
    leases=[]
    class FakeDisplay:
        async def __aenter__(self):
            assert not leases;leases.append(True);return self
        async def __aexit__(self,*_):leases.pop()
    monkeypatch.setattr('app.browser_agent.remote_view.DisplayLease',FakeDisplay)
    task_a=await start(executor);await wait_state(store,task_a.id,TaskState.input_required)
    token=owner.set('bob')
    try:
        task_b=await start(executor)
        assert task_b.status.state==TaskState.submitted
        await asyncio.sleep(.02);assert runtime.calls==1 and not executor.executions[task_b.id].slot_active
    finally:owner.reset(token)
    await executor.cancel(request(task_a),Queue())
    token=owner.set('bob')
    try:
        await wait_state(store,task_b.id,TaskState.input_required);assert runtime.calls==2
        await executor.cancel(request(task_b),Queue())
    finally:owner.reset(token)
    assert not leases


@pytest.mark.asyncio
async def test_voluntary_takeover_only_at_completed_step_boundary(setup,monkeypatch):
    from app.browser_agent.recovery import register_focus
    store,executor,runtime=setup;executor.remote_view.enabled=True
    class FakeDisplay:
        async def __aenter__(self):return self
        async def __aexit__(self,*_):pass
    monkeypatch.setattr('app.browser_agent.remote_view.DisplayLease',FakeDisplay)
    entered=asyncio.Event();step_complete=asyncio.Event()
    async def run(spec,workspace,progress,human):
        register_focus.get()(lambda:None);await progress('正在执行当前步骤');entered.set();await step_complete.wait()
        await progress('浏览器 Agent 已处理 1 步');return '本地模拟结果'
    runtime.run=run;task=await start(executor);await entered.wait();task=await store.get(task.id)
    assert task.metadata['remoteViewer']['available']
    await executor.execute(request(task,command='takeover',promptId=0),Queue())
    assert (await store.get(task.id)).status.state==TaskState.working
    step_complete.set();paused=await wait_state(store,task.id,TaskState.input_required)
    assert paused.metadata['remoteViewer']['interactive'] and paused.metadata['interaction']['kind']=='INPUT'
    await executor.execute(request(paused,command='resume',promptId=paused.metadata['promptId']),Queue())
    await wait_state(store,task.id,TaskState.completed)


def test_view_socket_single_use_and_origin_check(tmp_path,monkeypatch):
    from starlette.testclient import TestClient
    from starlette.websockets import WebSocketDisconnect
    from urllib.parse import urlsplit
    from unittest.mock import Mock
    pool=BrowserPool({'a':'http://a:8003'},tmp_path/'routes.sqlite3',TOKEN,transport=httpx.MockTransport(lambda r:httpx.Response(200,json={'available':True,'interactive':False,'promptId':3})))
    monkeypatch.setenv('BROWSER_VIEW_ALLOWED_ORIGINS','https://studio.example')
    calls=[]
    class FakeUpstream:
        async def __aenter__(self):return self
        async def __aexit__(self,*_):pass
        async def send(self,frame):calls.append(frame)
        async def __aiter__(self):
            yield b'RFB 003.008\n'
    def connect(url,**kwargs):
        assert url.startswith('ws://a:8003/viewer/socket?') and kwargs['additional_headers']['X-Finflow-Owner']=='alice'
        return FakeUpstream()
    monkeypatch.setattr('app.browser_pool.service.websockets.connect',connect)
    with TestClient(pool.app()) as client:
        r=client.post('/viewer/ticket',headers={'Authorization':'Bearer '+TOKEN,'X-Finflow-Owner':'alice'},json={'taskId':TASK,'mode':'view'});path=r.json()['path']
        with pytest.raises(WebSocketDisconnect):
            with client.websocket_connect(path,headers={'Origin':'https://other.example'}):pass
        with client.websocket_connect(path,headers={'Origin':'https://studio.example'},subprotocols=['binary']) as ws:
            assert ws.receive_bytes()==b'RFB 003.008\n'
        with pytest.raises(WebSocketDisconnect):
            with client.websocket_connect(path,headers={'Origin':'https://studio.example'}):pass
