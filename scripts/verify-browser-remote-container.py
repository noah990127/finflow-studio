"""Real Linux Chromium/noVNC acceptance against two isolated disposable slots.

Requires the browser-agent image built from deploy/internal/Dockerfile.browser-agent.
Creates only temporary test containers and a temporary Vite test page. The model
is replaced in the fixture with an actual Chromium browser navigating a local
synthetic page; no real site, account, credential or external business is used.
"""
import asyncio
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import uuid
import httpx

ROOT=Path(__file__).resolve().parents[1]
sys.path.insert(0,str(ROOT/'worker-python'));sys.path.append(str(ROOT/'worker-python/.venv312/lib/python3.12/site-packages'))
for key in list(os.environ):
    if key.lower().endswith('_proxy'):os.environ.pop(key,None)
from playwright.async_api import async_playwright,expect
from app.browser_pool.service import BrowserPool
import importlib.util
spec=importlib.util.spec_from_file_location('view_acceptance',ROOT/'scripts/verify-browser-remote-view.py')
fixture=importlib.util.module_from_spec(spec);spec.loader.exec_module(fixture)
launch=fixture.launch

TOKEN='container-acceptance-only-'+uuid.uuid4().hex
IMAGE=os.getenv('FINFLOW_BROWSER_TEST_IMAGE','finflow-browser-slot-verify:local')


def docker(*args):
    return subprocess.check_output(['docker',*args],text=True).strip()


async def main():
    base=os.getenv('FINFLOW_TEST_FRONTEND','http://127.0.0.1:5174');os.environ['BROWSER_VIEW_ALLOWED_ORIGINS']=base
    containers=[];servers=[];page_path=ROOT/'frontend'/('remote-view-container-'+uuid.uuid4().hex+'.html')
    display_only=os.getenv('FINFLOW_DISPLAY_ONLY')=='1'
    fixture_path=ROOT/'worker-python/tests/fixtures'/('remote_view_display_fixture.py' if display_only else 'remote_view_live_fixture.py')
    try:
        slots={}
        for slot in ('a','b'):
            name='finflow-view-verify-'+slot+'-'+uuid.uuid4().hex[:8]
            docker('run','-d','--rm','--name',name,'--memory','2g','--cpus','2','--shm-size','512m','--cap-drop','ALL','--security-opt','no-new-privileges:true','-p','127.0.0.1::8003','-e','BROWSER_AGENT_TOKEN='+TOKEN,'-e','BROWSER_MODEL_API_KEY=synthetic-key-not-used','-v',str(fixture_path)+':/app/verify_fixture.py:ro',IMAGE,'python','-m','uvicorn','verify_fixture:app','--host','0.0.0.0','--port','8003','--no-access-log')
            containers.append(name);port=docker('port',name,'8003/tcp').split(':')[-1];slots[slot]='http://127.0.0.1:'+port
        async with httpx.AsyncClient(trust_env=False,timeout=10) as health:
            for url in slots.values():
                for _ in range(100):
                    try:
                        if (await health.get(url+'/health')).is_success:break
                    except httpx.HTTPError:pass
                    await asyncio.sleep(.2)
                else:raise RuntimeError('Container did not become healthy')
        with tempfile.TemporaryDirectory(prefix='finflow-real-view-') as tmp:
            pool=BrowserPool(slots,Path(tmp)/'routes.sqlite3',TOKEN);broker,job,port=await launch(pool.app(),8004);servers.append((broker,job))
            async with httpx.AsyncClient(base_url=f'http://127.0.0.1:{port}',trust_env=False,timeout=20) as c:
                auth=lambda actor:{'Authorization':'Bearer '+TOKEN,'X-Finflow-Owner':actor}
                async def rpc(actor,method,params):
                    response=await c.post('/',headers=auth(actor),json={'jsonrpc':'2.0','id':str(uuid.uuid4()),'method':method,'params':params});response.raise_for_status();result=response.json();assert 'result' in result, str(result.get('error'))[:200];return result['result']
                async def task(actor):
                    goal={'url':'http://127.0.0.1:18080/','goal':'Local synthetic browser acceptance','allowed_domains':['127.0.0.1'],'approval_mode':'AUTO'}
                    request_id=str(uuid.uuid4());res=await rpc(actor,'message/send',{'message':{'kind':'message','role':'user','messageId':request_id,'parts':[{'kind':'text','text':goal['goal']}],'metadata':{'approved':True,'requestKey':request_id,'browserGoal':goal}}});return res['id']
                alice,bob=await asyncio.gather(task('alice'),task('bob'));assert pool.routes.route('alice')!=pool.routes.route('bob')
                async def wait_view(actor,task_id):
                    for _ in range(150):
                        r=await c.post('/viewer/status',headers=auth(actor),json={'taskId':task_id});v=r.json()
                        if v.get('available'):return v
                        if v.get('state') in {'failed','canceled'}:raise RuntimeError('Browser slot failed before providing a real view')
                        await asyncio.sleep(.2)
                    raise TimeoutError('real browser view not ready')
                await asyncio.gather(wait_view('alice',alice),wait_view('bob',bob))
                denied=await c.post('/viewer/ticket',headers=auth('bob'),json={'taskId':alice,'mode':'view'});assert denied.status_code==409
                # The real view component is mounted separately; API route forwarding
                # is a test harness, not a production bypass. Java ownership is tested separately.
                page_path.write_text('<!doctype html><html><body style="margin:0"><div id="test-root" style="height:100vh"></div><script type="module">import {createApp,h} from "vue";import View from "/src/components/BrowserLiveView.vue";createApp({render:()=>h(View,{taskId:'+json.dumps(alice)+'})}).mount("#test-root");</script></body></html>')
                async with async_playwright() as pw:
                    browser=await pw.chromium.launch();page=await browser.new_page(viewport={'width':1440,'height':960});errors=[];page.on('pageerror',lambda e:errors.append(str(e)))
                    async def api_route(route):
                        url=route.request.url
                        if url.endswith('/viewer'):
                            response=await c.post('/viewer/status' if route.request.method=='GET' else '/viewer/ticket',headers=auth('alice'),json={'taskId':alice,**(json.loads(route.request.post_data) if route.request.method=='POST' else {})});await route.fulfill(status=response.status_code,json=response.json());return
                        command=url.rsplit('/',1)[-1];prompt=json.loads(route.request.post_data).get('promptId',0)
                        result=await rpc('alice','message/send',{'message':{'kind':'message','role':'user','messageId':str(uuid.uuid4()),'taskId':alice,'parts':[{'kind':'text','text':'Local synthetic handoff'}],'metadata':{'command':command,'promptId':prompt}}});await route.fulfill(status=200,json=result)
                    await page.route('**/api/browser/agent-tasks/**',api_route);await page.goto(base+'/'+page_path.name)
                    await expect(page.locator('.vnc-canvas.visible canvas')).to_be_visible(timeout=25000)
                    await page.screenshot(path=str(ROOT/'.run/novnc-real-browser-verification.png'))
                    await page.get_by_role('button',name='接管',exact=True).click();await expect(page.get_by_text('你正在操作',exact=True)).to_be_visible(timeout=15000);await expect(page.locator('.vnc-canvas.visible canvas')).to_be_visible(timeout=15000)
                    await page.locator('.vnc-canvas.visible canvas').click();await asyncio.sleep(.7)
                    await page.get_by_role('button',name='交还 Agent',exact=True).click()
                    for _ in range(100):
                        state=await rpc('alice','tasks/get',{'id':alice})
                        if state['status']['state']=='completed':break
                        if state['status']['state'] in {'failed','canceled'}:raise RuntimeError('Real Chromium manual input was not verified')
                        await asyncio.sleep(.2)
                    else:raise TimeoutError('Real Chromium result did not finish')
                    assert 'Actual Chromium pointer input verified' in json.dumps(state,ensure_ascii=False)
                    assert not errors,errors;await browser.close()
                await rpc('bob','tasks/cancel',{'id':bob})
                print('PASS: two independent Linux Chromium slots, cross-user viewer denied, actual noVNC frame and pointer operation, safe takeover/resume, actual synthetic page result verified.'+(' (display-only smoke, no browser-use model loop)' if display_only else ' (real browser-use runtime fixture)'))
    except Exception:
        for name in containers:
            proc=subprocess.run(['docker','logs','--tail','25',name],capture_output=True,text=True);print(proc.stderr[-1500:])
        raise
    finally:
        page_path.unlink(missing_ok=True)
        for server,job in servers:server.should_exit=True
        await asyncio.gather(*(job for _,job in servers),return_exceptions=True)
        for name in containers:subprocess.run(['docker','stop',name],capture_output=True)

if __name__=='__main__':asyncio.run(main())
