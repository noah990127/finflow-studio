"""Real Chromium + runtime handoff regression using only a local synthetic page.

The scripted Agent represents old planned actions; the independent verifier is
stubbed deliberately to assert that a positive page result never proves files.
Run in an isolated container with no external network.
"""
import asyncio
import hashlib
import base64
import json
import os
import tempfile
import threading
from pathlib import Path
from types import SimpleNamespace as NS
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from a2a.types import TaskState, Message, Part, TextPart
import browser_use
from app.browser_agent.service import BrowserExecutor, OwnerStore, owner
from app.browser_agent import verification


class Page(BaseHTTPRequestHandler):
    def do_GET(self):
        body=b'<html><body><h1>Local fixture</h1><button type="button">Manual adjustment</button><input type="file"></body></html>'
        self.send_response(200);self.send_header('Content-Length',str(len(body)));self.end_headers();self.wfile.write(body)
    def log_message(self,*_):pass


class Queue:
    def __init__(self):self.events=[]
    async def enqueue_event(self,v):self.events.append(v)


def request(task=None,**metadata):
    return NS(current_task=task,task_id=task.id if task else None,
        message=Message(role='user',message_id='fixture',parts=[Part(root=TextPart(text='synthetic'))],metadata=metadata))


async def wait(store,tid,state,prompt=None):
    for _ in range(500):
        task=await store.get(tid)
        if task and task.status.state==state and (prompt is None or task.metadata.get('promptId')==prompt):
            return task
        await asyncio.sleep(.05)
    raise AssertionError(f'Expected {state}, prompt={prompt}')


async def main():
    server=ThreadingHTTPServer(('127.0.0.1',0),Page)
    threading.Thread(target=server.serve_forever,daemon=True).start()
    url=f'http://127.0.0.1:{server.server_port}/'
    entered=asyncio.Event();trigger=asyncio.Event();agents=[];dispatches=[]
    class ScriptedAgent:
        def __init__(self,browser,tools,**_):
            self.browser=browser;self.tools=tools;self.history=NS(history=[]);self.state=NS(n_steps=1)
            agents.append(self)
        async def run(self,**_):
            entered.set();await trigger.wait()
            model=self.tools.registry.create_action_model()
            result=await self.tools.act(model(workflow_click={'index':1,'operation':'ambiguous_ok','effect':'read'}))
            assert result.is_done and not result.success
            result=await self.tools.act(model(workflow_click={'index':2,'operation':'send','effect':'write'}))
            assert result.is_done and not result.success
            return NS(is_successful=lambda:False)
        def save_history(self,path):Path(path).write_text(json.dumps({'history':[]}))
    async def forbidden(*args,**kwargs):
        dispatches.append('old action')
        raise AssertionError('Uncontrolled automatic action dispatched')
    async def observed(*args,**kwargs):return 'Synthetic verifier sees same-named files, actual bytes not verified'
    browser_use.Agent=ScriptedAgent
    browser_use.Tools.act=forbidden
    verification.verify_result=observed
    token=owner.set('synthetic')
    try:
        with tempfile.TemporaryDirectory() as tmp:
            os.environ['BROWSER_AGENT_DATA_DIR']=tmp
            store=OwnerStore();executor=BrowserExecutor(store);queue=Queue()
            data=b'example report'
            await executor.execute(request(approved=True,requestKey='fixture',
                browserGoal={'url':url,'goal':'Synthetic delivery check','approval_mode':'AUTO',
                    'attachment_manifest':[{'alias':'report','name':'report.md','size':len(data),'sha256':hashlib.sha256(data).hexdigest()}]},
                attachmentPayloads={'report':base64.b64encode(data).decode()}),queue)
            tid=queue.events[-1].id
            await asyncio.wait_for(entered.wait(),20)
            task=await store.get(tid)
            await executor.execute(request(task,command='takeover',promptId=0),Queue())
            trigger.set()
            paused=await wait(store,tid,TaskState.input_required,1)
            assert paused.metadata['remoteViewer']['interactive']
            # Trigger a real, non-navigation trusted click in the local page.
            current=await agents[0].browser.get_current_page()
            mouse=await current.mouse
            await mouse.click(60,88)
            await asyncio.sleep(.4)
            await executor.execute(request(paused,command='resume',promptId=1),Queue())
            review=await wait(store,tid,TaskState.input_required,2)
            assert review.metadata['attachmentCheckpoint']['submissionState']=='UNCERTAIN'
            assert review.metadata['sourceSubmissionState']=='UNKNOWN'
            assert review.metadata['remoteViewer']['interactive']
            assert not dispatches
            print('REAL_MANUAL_HANDOFF_BLOCKS_STALE_AND_SUBMIT_ACTIONS',flush=True)
            await executor.execute(request(review,command='resume',promptId=2),Queue())
            ended=await wait(store,tid,TaskState.failed)
            assert ended.metadata['failureCode']=='MANUAL_RESULT_UNVERIFIED'
            assert ended.metadata['sourceSubmissionState']=='UNKNOWN'
            assert ended.metadata['procedureState']=='NOT_GENERATED'
            assert any(a.name=='manual-review.md' for a in ended.artifacts)
            await executor.executions[tid].job
            print('REAL_HANDBACK_RECONCILED_PARTIAL_WITH_REPORT',flush=True)
    finally:
        owner.reset(token);server.shutdown()


if __name__=='__main__':asyncio.run(main())
