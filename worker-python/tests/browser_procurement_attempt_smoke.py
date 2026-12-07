"""Isolated real-browser regression of the reported same-subject procurement failure.

The three real local artifacts may be supplied to test their actual bytes.
The simulated mailbox never makes an external request. Scripted model
decisions reproduce the original early-stop fault and exercise production tools.
"""
import asyncio, base64, hashlib, json, os, tempfile, threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from types import SimpleNamespace as NS
import browser_use
from a2a.types import TaskState, Message, Part, TextPart
from app.browser_agent.service import BrowserExecutor, OwnerStore, owner
from app.browser_agent import verification
from app.browser_agent.interaction import BrowserTaskFailure

NAMES=['采购业务流程图.md','采购业务缺口报告.md','采购业务梳理报告.md']
ALIASES=['flow','gaps','report']
SUBJECT='采购业务知识建模成果｜Nexus全链路复验20261204'
RECIPIENT='test-recipient@example.test'
BODY='本次为模拟测试资料；原文未明确的业务规则标记为待确认，请勿作为真实业务审批依据。'

class Page(BaseHTTPRequestHandler):
    def do_GET(self):
        html='''<!doctype html><meta charset=utf-8><h1>模拟邮箱</h1>
        <p>历史已发送: SUBJECT</p><ul><li>采购业务流程图.md 11K</li><li>采购业务缺口报告.md 35K</li><li>采购业务梳理报告.md 19K</li></ul>
        <form><label>收件人<input id="recipient" type="text"></label><label>主题<input id="subject" type="text"></label>
        <label>正文<textarea id="body"></textarea></label><label>附件<input id="attach" type="file" multiple></label><div id="files"></div>
        <button id="submit" type="button" onclick="submitOnce()">发送</button></form><p id="receipt"></p><p id="count">0</p>
        <script>
        let selected=[], records=[], sends=0;
        document.getElementById('attach').onchange=async e=>{
            selected=Array.from(e.target.files);
            const el=document.getElementById('files');el.replaceChildren();
            for(const f of selected){const p=document.createElement('p');p.textContent=f.name+' '+f.size+' bytes';el.append(p)}
        };
        async function submitOnce(){
            sends++;document.getElementById('count').textContent=sends;
            records=await Promise.all(selected.map(async f=>({name:f.name,size:f.size,
            sha256:Array.from(new Uint8Array(await crypto.subtle.digest('SHA-256',await f.arrayBuffer()))).map(x=>x.toString(16).padStart(2,'0')).join('')})));
            const payload={recipient:document.getElementById('recipient').value, subject:document.getElementById('subject').value,
            body:document.getElementById('body').value,files:records};
            document.getElementById('receipt').textContent='发送成功 '+JSON.stringify(payload);
        }</script>'''.replace('SUBJECT',SUBJECT)
        body=html.encode();self.send_response(200);self.send_header('Content-Type','text/html; charset=utf-8');self.send_header('Content-Length',str(len(body)));self.end_headers();self.wfile.write(body)
    def log_message(self,*_): pass

class Queue:
    def __init__(self):self.events=[]
    async def enqueue_event(self,value):self.events.append(value)

async def main():
    root=os.environ.get('PROCUREMENT_ARTIFACT_ROOT')
    real_agent=os.environ.get('PROCUREMENT_REAL_AGENT')=='1'
    if real_agent and root:
        raise ValueError('Real model fixture must use synthetic input; actual files stay in local scripted verification')
    def latest(name):
        return max(Path(root).rglob(name), key=lambda p:int(p.parent.name[1:]) if p.parent.name[1:].isdigit() else 0)
    files={name:latest(name).read_bytes() if root else (name+'\n').encode()+b'X'*size for name,size in zip(NAMES,[11650,22626,25404])}
    manifest=[{'alias':alias,'name':name,'size':len(files[name]),'sha256':hashlib.sha256(files[name]).hexdigest()} for alias,name in zip(ALIASES,NAMES)]
    server=ThreadingHTTPServer(('127.0.0.1',0),Page);threading.Thread(target=server.serve_forever,daemon=True).start()
    url=f'http://127.0.0.1:{server.server_port}/'
    expected={x['name']:{'name':x['name'],'size':x['size'],'sha256':x['sha256']} for x in manifest}
    original_browser=browser_use.Browser
    class HeadlessBrowser(original_browser):
        def __init__(self,**kw): super().__init__(**{**kw,'headless':True})
    browser_use.Browser=HeadlessBrowser
    from browser_use.filesystem.file_system import FileSystem
    verified=[]
    class ScriptedAgent:
        def __init__(self,browser,tools,task,**kw):
            self.browser=browser;self.tools=tools;self.task=task;self.history=NS(history=[]);self.file_system=FileSystem(tempfile.mkdtemp())
        async def index(self, name):
            state=await self.browser.get_browser_state_summary(include_screenshot=False)
            return next(i for i,n in state.dom_state.selector_map.items() if (n.attributes or {}).get('id')==name)
        async def run(self,**_):
            model=self.tools.registry.create_action_model()
            async def act(call):
                return await self.tools.act(model(**call),browser_session=self.browser,file_system=self.file_system)
            assert all(str(x['size']) in self.task for x in manifest), 'live model did not receive exact current file sizes'
            prior=[{'name':name,'size':size} for name,size in zip(NAMES,['11K','35K','19K'])]
            comparison=await act({'workflow_compare_prior_attachments':{'observed_json':json.dumps(prior,ensure_ascii=False)}})
            assert comparison.extracted_content=='DIFFERENT',comparison
            stopped=await act({'done':{'text':'历史邮件同名，不继续发送','success':False}})
            assert stopped.error and '本轮提交尚未开始' in stopped.error and not stopped.is_done
            for field,value in [('recipient',RECIPIENT),('subject',SUBJECT),('body',BODY)]:
                assert not (await act({'workflow_input':{'name':field,'value':value}})).error
                r=await act({'workflow_fill':{'index':await self.index(field),'binding_json':json.dumps({'source':field,'path':[]}),'clear':True}})
                assert not r.error,r.error
            r=await act({'workflow_attach':{'index':await self.index('attach'),'aliases':ALIASES}})
            assert not r.error,r.error
            r=await act({'workflow_verify_attachments':{}})
            assert not r.error,r.error
            r=await act({'workflow_click':{'index':await self.index('submit'),'operation':'send_fixture','effect':'write'}})
            assert not r.error,r.error
            # Second operation id must not bypass final-submission protection.
            r=await act({'workflow_click':{'index':await self.index('submit'),'operation':'send_again','effect':'write'}})
            assert r.error
            assert (await act({'done':{'text':'本轮已完成','success':True}})).success
            return NS(is_successful=lambda:True,final_result=lambda:'fixture verified')
        def save_history(self,path):Path(path).write_text(json.dumps({'history':[]}))
    async def independent_verifier(browser,*args,**kwargs):
        page=await browser.get_current_page()
        text=await page.evaluate("() => document.getElementById('receipt').textContent")
        count=await page.evaluate("() => document.getElementById('count').textContent")
        assert str(count)=='1'
        assert text.startswith('发送成功 '),text
        value=json.loads(text.split(' ',1)[1])
        assert (value['recipient'],value['subject'],value['body'])==(RECIPIENT,SUBJECT,BODY)
        assert {x['name']:x for x in value['files']}==expected
        verified.append(True);return '独立模拟回执核验成功：本轮三份附件字节完全一致。'
    if not real_agent: browser_use.Agent=ScriptedAgent
    verification.verify_result=independent_verifier
    token=owner.set('isolated-procurement-attempt')
    try:
        with tempfile.TemporaryDirectory() as tmp:
            os.environ['BROWSER_AGENT_DATA_DIR']=tmp
            store=OwnerStore();runner=BrowserExecutor(store);queue=Queue()
            source_id=None;source_hash=None;source_parameters=None
            for iteration in range(2):
                if iteration and not root:
                    # Fresh business inputs have new bytes, not just a new task ID.
                    files={name:content+b'\nNEW-RUN-'+bytes([65+i])*1024 for i,(name,content) in enumerate(files.items())}
                    manifest=[{'alias':alias,'name':name,'size':len(files[name]),'sha256':hashlib.sha256(files[name]).hexdigest()} for alias,name in zip(ALIASES,NAMES)]
                    expected={x['name']:{'name':x['name'],'size':x['size'],'sha256':x['sha256']} for x in manifest}
                goal=f'在当前本地模拟邮箱发送本轮三份采购建模成果。收件人{RECIPIENT}，主题「{SUBJECT}」，正文「{BODY}」。先核对历史同主题附件，只有相同业务数据才不要重复发送。填写完整内容，上传实际三个文件，仅发送一次，核验实际收件人、主题、正文和三个附件。'
                metadata={'approved':True,'requestKey':f'procurement-fixture-{iteration}','browserGoal':{'url':url,'goal':goal,'approval_mode':'AUTO','attachment_manifest':manifest},
                    'attachmentPayloads':{alias:base64.b64encode(files[name]).decode() for alias,name in zip(ALIASES,NAMES)}}
                if real_agent and iteration==1:
                    assert source_id and source_hash, '首次业务没有固化可重放实现'
                    metadata['browserGoal'].update(replay_source=source_id,replay_hash=source_hash,parameters=source_parameters)
                await runner.execute(NS(current_task=None,task_id=None,message=Message(role='user',message_id=f'fixture-{iteration}',parts=[Part(root=TextPart(text=goal))],metadata=metadata)),queue)
                id=queue.events[-1].id
                await asyncio.wait_for(runner.executions[id].job,360 if real_agent else 120)
                result=await store.get(id)
                assert result.status.state==TaskState.completed,result.status
                assert result.metadata['businessAttempt']['submissionState']=='VERIFIED',result.metadata
                assert result.metadata['attachmentCheckpoint']['submissionState']=='BUSINESS_VERIFIED'
                if real_agent and iteration==0:
                    proc=result.metadata.get('procedure')
                    if not proc:
                        # The independent compiler may finish after the business task.
                        path=Path(tmp)/(id+'.procedure.json')
                        for _ in range(120):
                            if path.exists():break
                            await asyncio.sleep(1)
                        if path.exists():proc=json.loads(path.read_text())['bundle']
                    assert proc, f'首次业务已经核验，但固定实现未固化: {result.metadata.get("procedureState")}'
                    source_id=id;source_hash=proc['hash'];source_parameters=proc['parameters']
                    print('REAL_AGENT_FIRST_PROCEDURE_SAVED',source_hash[:12],flush=True)
                print('SIMULATED_PROCUREMENT_DELIVERY_VERIFIED',iteration+1,result.metadata['businessAttempt']['attemptId'][:12],flush=True)
            assert len(verified)==2
            if real_agent:
                archived=json.loads((Path(tmp)/(source_id+'.procedure.json')).read_text())['bundle']
                assert archived['hash']==source_hash, 'replay mutated the saved workflow definition'
            print('TWO_INDEPENDENT_ATTEMPTS; THREE_EXACT_BYTE_ATTACHMENTS EACH; ONE SUBMISSION EACH; HISTORIC_COLLISION_RECOVERED')
    finally:
        owner.reset(token);server.shutdown()
if __name__=='__main__':asyncio.run(main())
