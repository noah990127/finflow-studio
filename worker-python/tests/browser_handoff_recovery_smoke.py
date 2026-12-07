"""Isolated real-display recovery regression: no external sites or model calls."""
import asyncio
import os
import tempfile
import threading
from pathlib import Path
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from types import SimpleNamespace

from a2a.types import Message, Part, TextPart, TaskState
from browser_use import Browser
from app.browser_agent.service import BrowserExecutor, OwnerStore, owner
from app.browser_agent.recovery import register_focus, register_liveness
from app.browser_agent.navigation import navigate_entry
from app.browser_agent.interaction import BrowserTaskFailure


class Demo(BaseHTTPRequestHandler):
    def do_GET(self):
        body=b'<html><body><h1>Local draft fixture</h1><input type=file></body></html>'
        self.send_response(200); self.send_header('Content-Type','text/html')
        self.send_header('Content-Length',str(len(body))); self.end_headers(); self.wfile.write(body)
    def log_message(self,*_): pass


class Queue:
    def __init__(self):self.events=[]
    async def enqueue_event(self,value):self.events.append(value)


def request(task=None, **metadata):
    return SimpleNamespace(current_task=task, task_id=task.id if task else None,
        message=Message(role='user', message_id='fixture', parts=[Part(root=TextPart(text='synthetic'))], metadata=metadata))


async def wait_state(store, task_id, state):
    for _ in range(300):
        task=await store.get(task_id)
        if task and task.status.state==state:return task
        await asyncio.sleep(.05)
    raise AssertionError(f'Expected {state}')


async def smoke():
    server=ThreadingHTTPServer(('127.0.0.1',0),Demo)
    threading.Thread(target=server.serve_forever,daemon=True).start()
    url=f'http://127.0.0.1:{server.server_port}/'
    entered=asyncio.Event(); trigger=asyncio.Event()
    token=owner.set('synthetic')
    try:
        with tempfile.TemporaryDirectory() as tmp:
            os.environ['BROWSER_AGENT_DATA_DIR']=tmp
            class Runtime:
                async def run(self,spec,workspace,progress,human):
                    with tempfile.TemporaryDirectory(prefix='browser-use-user-data-dir-') as profile:
                        browser=Browser(headless=False,keep_alive=True,enable_default_extensions=False,
                            allowed_domains=['127.0.0.1'],user_data_dir=profile,
                            executable_path=os.environ['BROWSER_EXECUTABLE_PATH'])
                        await browser.start()
                        try:
                            await navigate_entry(browser,url,progress)
                            async def focus(): pass
                            async def alive():return await browser.get_current_page() is not None
                            register_focus.get()(focus); register_liveness.get()(alive)
                            entered.set(); await trigger.wait()
                            receipt=await progress({'safeBoundary':True,'recovery':'Synthetic attachment evidence blocked; final submission not dispatched'})
                            assert receipt is not None and await browser.get_current_page_url()==url
                            raise BrowserTaskFailure('ATTACHMENT_VERIFICATION_BLOCKED','Synthetic review ended; no submission')
                        finally:await browser.kill()
            store=OwnerStore();executor=BrowserExecutor(store, Runtime());queue=Queue()
            assert executor.remote_view.enabled
            verification=os.environ.get('TEST_VERIFICATION_ONLY')=='true'
            await executor.execute(request(approved=True,requestKey='fixture',
                browserGoal={'url':url,'goal':'Inspect local draft','approval_mode':'CONFIRM' if verification else 'AUTO','verification_only':verification}),queue)
            task=queue.events[-1];await asyncio.wait_for(entered.wait(),20)
            viewer=executor.remote_view.status(executor.executions[task.id])
            assert viewer['canTakeover'] and (not verification or viewer['takeoverMode']=='verification')
            await executor.execute(request(task,command='takeover',promptId=0),Queue())
            trigger.set();paused=await wait_state(store,task.id,TaskState.input_required)
            state=executor.remote_view.status(executor.executions[task.id])
            assert state['available'] and state['interactive'] and state['humanRecovery']['state']=='WAITING'
            for port in (5901,5902):
                reader,writer=await asyncio.open_connection('127.0.0.1',port)
                assert (await asyncio.wait_for(reader.readexactly(12),3)).startswith(b'RFB ')
                writer.close();await writer.wait_closed()
            print('REAL_DISPLAY_PRESERVED_AND_CONTROL_READY',flush=True)
            await executor.execute(request(paused,command='resume',promptId=1),Queue())
            failed=await wait_state(store,task.id,TaskState.failed)
            assert failed.metadata['failureCode']=='ATTACHMENT_VERIFICATION_BLOCKED'
            assert not executor.remote_view.status(executor.executions[task.id])['available']
            await executor.executions[task.id].job
            print('HANDOFF_RETURNED_WITHOUT_SUBMISSION',flush=True)
    finally:
        owner.reset(token);server.shutdown()


if __name__=='__main__':asyncio.run(smoke())
