"""Network-isolated real Chromium lifecycle: manual prep, file receipt, one local simulated submission, independent verification."""
import asyncio
import base64
import hashlib
import json
import os
import tempfile
import threading
from pathlib import Path
from types import SimpleNamespace as NS
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import browser_use
from a2a.types import TaskState, Message, Part, TextPart
from app.browser_agent.service import BrowserExecutor, OwnerStore, owner
from app.browser_agent import verification
from app.browser_agent.interaction import BrowserTaskFailure

class Page(BaseHTTPRequestHandler):
    def do_GET(self):
        payload=b"""<html><body><h1>Local-only fixture</h1>
        <button id="adjust" type="button" onclick="document.getElementById('draft').textContent='Prepared'">Adjust draft</button>
        <p id="draft">Not prepared</p><form><input id="recipient" type="text"><input id="subject" type="text"><textarea id="body"></textarea><input id="attach" type="file">
        <div id="files"></div><button id="submit-local" type="button" onclick="document.getElementById('receipt').textContent='Local receipt: '+document.getElementById('files').textContent;this.disabled=true">Submit local fixture</button></form><p id="receipt"></p>
        <script>document.getElementById('attach').onchange=(e)=>{for(const f of e.target.files){let row=document.createElement('p');row.textContent=f.name;document.getElementById('files').append(row)}e.target.value=''}</script>
        </body></html>"""
        self.send_response(200);self.send_header('Content-Length',str(len(payload)));self.end_headers();self.wfile.write(payload)
    def log_message(self,*_):pass

class Queue:
    def __init__(self):self.events=[]
    async def enqueue_event(self,value):self.events.append(value)

def request(task=None,**metadata):
    return NS(current_task=task,task_id=task.id if task else None,
              message=Message(role='user',message_id='fixture',parts=[Part(root=TextPart(text='synthetic'))],metadata=metadata))

async def wait(store,tid,state,prompt=None):
    for _ in range(800):
        task=await store.get(tid)
        if task and task.status.state==state and (prompt is None or task.metadata.get('promptId')==prompt):return task
        if task and task.status.state in {TaskState.failed,TaskState.canceled,TaskState.rejected}:raise AssertionError(f'Unexpected state {task.status.state}: {task.status.message}')
        await asyncio.sleep(.05)
    raise AssertionError(f'Expected {state}, prompt={prompt}')

async def main():
    server=ThreadingHTTPServer(('127.0.0.1',0),Page);threading.Thread(target=server.serve_forever,daemon=True).start()
    url=f'http://127.0.0.1:{server.server_port}/';entered=asyncio.Event();go=asyncio.Event();agents=[];verified=[]
    from browser_use.filesystem.file_system import FileSystem
    class ScriptedAgent:
        def __init__(self,browser,tools,**_):
            self.browser=browser;self.tools=tools;self.history=NS(history=[]);self.state=NS(n_steps=1);self.file_system=FileSystem(tempfile.mkdtemp());agents.append(self)
        async def index(self,name):
            state=await self.browser.get_browser_state_summary(include_screenshot=False)
            return next(i for i,node in state.dom_state.selector_map.items() if (node.attributes or {}).get('id')==name)
        async def run(self,**_):
            entered.set();await go.wait()
            model=self.tools.registry.create_action_model()
            async def act(action):
                return await self.tools.act(model(**action),browser_session=self.browser,file_system=self.file_system)
            stale=await act({'workflow_click':{'index':await self.index('adjust'),'operation':'adjust','effect':'read'}})
            assert stale.error and '重新观察' in stale.error
            assert not stale.is_done
            early=await act({'done':{'text':'premature','success':True}});assert early.error
            for key,value in [('recipient','fixture@example.test'),('subject','Synthetic subject'),('body','Synthetic body')]:
                assert not (await act({'workflow_input':{'name':key,'value':value}})).error
                fill=await act({'workflow_fill':{'index':await self.index(key),'binding_json':json.dumps({'source':key,'path':[]}),'clear':True}})
                assert not fill.error,fill.error
                assert fill.metadata.get('inputReadbackVerified') is True
            result=await act({'workflow_attach':{'index':await self.index('attach'),'aliases':['report']}})
            assert not result.error,result.error
            assert not (await act({'workflow_verify_attachments':{}})).error
            assert not (await act({'workflow_input':{'name':'preview','value':'Local fixture: report.md'}})).error
            review=await act({'workflow_review':{'binding_json':json.dumps({'source':'preview','path':[]})}})
            assert not review.error,review.error
            sent=await act({'workflow_click':{'index':await self.index('submit-local'),'operation':'local_submit','effect':'write'}})
            assert not sent.error,sent.error
            done=await act({'done':{'text':'unverified model summary','success':True}})
            assert done.success,done.error
            return NS(is_successful=lambda:True,final_result=lambda:'unverified model summary')
        def save_history(self,path):Path(path).write_text(json.dumps({'history':[]}))
    async def independently_verify(browser,*a,**kw):
        page=await browser.get_current_page()
        value=await page.evaluate("() => document.getElementById('receipt').textContent")
        fields=await page.evaluate("() => ['recipient','subject','body'].map(k=>document.getElementById(k).value)")
        if isinstance(fields,str):fields=json.loads(fields)
        if fields != ['fixture@example.test','Synthetic subject','Synthetic body']:raise BrowserTaskFailure('OUTCOME_NOT_VERIFIED','Incorrect fixture fields')
        if 'Local receipt: report.md' not in value:raise BrowserTaskFailure('OUTCOME_NOT_VERIFIED','No local receipt')
        verified.append(True)
        return 'Verified local receipt'
    browser_use.Agent=ScriptedAgent;verification.verify_result=independently_verify
    token=owner.set('synthetic')
    try:
        with tempfile.TemporaryDirectory() as tmp:
            os.environ['BROWSER_AGENT_DATA_DIR']=tmp
            store=OwnerStore();executor=BrowserExecutor(store);queue=Queue();data=b'synthetic report'
            await executor.execute(request(approved=True,requestKey='fixture',browserGoal={'url':url,'goal':'Synthetic local delivery','approval_mode':'AUTO',
                'attachment_manifest':[{'alias':'report','name':'report.md','size':len(data),'sha256':hashlib.sha256(data).hexdigest()}]},
                attachmentPayloads={'report':base64.b64encode(data).decode()}),queue)
            tid=queue.events[-1].id
            await asyncio.wait_for(entered.wait(),20)
            task=await store.get(tid);await executor.execute(request(task,command='takeover',promptId=0),Queue());go.set()
            paused=await wait(store,tid,TaskState.input_required,1)
            assert paused.metadata['interaction']['kind']=='PREPARE'
            current=await agents[0].browser.get_current_page();mouse=await current.mouse
            await mouse.click(72,88);await asyncio.sleep(.3)
            await executor.execute(request(paused,command='resume',promptId=1),Queue())
            for prompt in (2,3):
                approval=await wait(store,tid,TaskState.input_required,prompt)
                assert approval.metadata['interaction']['kind']=='APPROVAL'
                await executor.execute(request(approval,command='approve',promptId=prompt),Queue())
            ended=await wait(store,tid,TaskState.completed)
            assert ended.metadata['attachmentCheckpoint']['submissionState']=='BUSINESS_VERIFIED'
            assert len(verified)==1
            assert not ended.metadata.get('procedure') # unknown gesture is not an automatic replay
            print('REAL_PREPARATION_HANDOFF_CONTINUED_SAME_TASK',flush=True)
            print('REAL_LOCAL_ATTACHMENT_AND_SUBMISSION_VERIFIED_ONCE',flush=True)
            await executor.executions[tid].job
    finally:
        owner.reset(token);server.shutdown()

if __name__=='__main__':asyncio.run(main())
