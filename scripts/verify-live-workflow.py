"""Local, real browser validation of first-run draft and changed-list replay.

No external model or website. Fixture extraction reads actual rendered JSON;
workflow navigation, typed collection, native replay and artifact export are real.
"""
import asyncio, base64, html, json, os, sys, tempfile, threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from types import SimpleNamespace
from urllib.parse import urlsplit, parse_qs

ROOT=Path(__file__).resolve().parents[1]
sys.path.insert(0,str(ROOT/'worker-python'))
os.environ.update(ANONYMIZED_TELEMETRY='false',BROWSER_USE_CLOUD_SYNC='false',NO_PROXY='localhost,127.0.0.1,::1')
from dotenv import dotenv_values
from browser_use import Browser,Tools,Agent,ChatOpenAI
from browser_use.agent.views import AgentHistoryList,AgentOutput
from app.browser_agent.runtime import BrowserGoal
from app.browser_agent.flow_tools import register,StructuredPage
from app.browser_agent.live_draft import LiveDraft
from app.browser_agent.procedure import bind_procedure
from app.browser_agent.recovery import RecoveryReplayMixin
from app.browser_agent.input_compat import install,begin_checks,end_checks

class Page(BaseHTTPRequestHandler):
    def do_GET(self):
        target=urlsplit(self.path)
        if target.path=='/search':
            query=parse_qs(target.query)['q'][0];self.server.queries.append(query)
            payload={'summary':query+' / '+self.server.revision}
        else:payload=[{'title':t} for t in self.server.titles]
        self.send_response(200);self.send_header('Content-Type','text/html; charset=utf-8');self.end_headers()
        self.wfile.write(('<title>Local collection</title><pre id="payload">'+html.escape(json.dumps(payload,ensure_ascii=False))+'</pre>').encode())
    def log_message(self,*args):pass

class LocalReader:
    def __init__(self,browser):self.browser=browser
    async def ainvoke(self,*args,**kwargs):
        page=await self.browser.get_current_page()
        raw=await page.evaluate('() => document.querySelector("#payload").textContent')
        return SimpleNamespace(completion=StructuredPage(json_value=raw))

class Replay(RecoveryReplayMixin,Agent):
    def recovery_checkpoint(self,status):pass
    async def recovery_human(self,message):raise AssertionError(message)

async def main():
    server=ThreadingHTTPServer(('127.0.0.1',0),Page);server.queries=[]
    threading.Thread(target=server.serve_forever,daemon=True).start()
    url=f'http://127.0.0.1:{server.server_port}/'
    cfg=dotenv_values(ROOT/'.env');install();token=begin_checks()
    goal=BrowserGoal(url=url,goal='Read the current complete list and save its results',approval_mode='AUTO',allowed_domains=['127.0.0.1'])
    listing={'type':'array','minItems':2,'maxItems':3,'items':{'type':'object','properties':{'title':{'type':'string'}},'required':['title']}}
    actions=[{'workflow_extract':{'name':'list','instruction':'Read current complete list','output_schema_json':json.dumps(listing)}},
             {'workflow_collect':{'name':'results','binding_json':'{"source":"list"}','item_path':['title'],'base_url':url+'search','query_key':'q',
               'instruction':'Read summary matching current query','output_schema_json':'{"type":"object","properties":{"summary":{"type":"string"}},"required":["summary"]}'}},
             {'workflow_artifact':{'name':'results','format':'json','binding_json':'{"source":"results"}'}}]
    summaries=[]
    try:
        with tempfile.TemporaryDirectory() as d:
            draft=LiveDraft(Path(d)/'draft.json','local-test',goal,Path(d)/'history.json')
            for iteration,(titles,revision) in enumerate([(['Alpha','Beta'],'v1'),(['Current & A','Current B','Current C'],'v2'),(['Current & A','Current B','Current C'],'v2')]):
                server.titles=titles;server.revision=revision;server.queries.clear()
                browser=Browser(headless=True,enable_default_extensions=False,executable_path=cfg.get('BROWSER_EXECUTABLE_PATH'),
                   user_data_dir=str(Path(d)/f'profile-{iteration}'),allowed_domains=['127.0.0.1'],args=['--use-mock-keychain'])
                await browser.start()
                try:
                    tools=Tools();files=[];register(tools,browser,LocalReader(browser),None,files,'AUTO');model=tools.registry.create_action_model()
                    await tools.act(model(navigate={'url':url}),browser_session=browser)
                    if iteration==0:
                        history={'history':[]}
                        for action in actions:
                            state=await browser.get_browser_state_summary(include_screenshot=False)
                            dispatch=draft.dispatch(action);result=await tools.act(model(**action),browser_session=browser);assert not result.error,result.error
                            result.metadata={**(result.metadata or {}),'executedAction':action};draft.receipt(dispatch,result)
                            history['history'].append({'model_output':{'action':[action]},'state':{'url':state.url,'title':'fixture','tabs':[],'interacted_element':[None]},'result':[result.model_dump(mode='json')]})
                            draft.observe(history)
                        state=await browser.get_browser_state_summary(include_screenshot=False)
                        history['history'].append({'model_output':{'action':[{'done':{'success':True}}]},'state':{'url':state.url,'title':'fixture','tabs':[],'interacted_element':[None]},'result':[{'success':True,'metadata':{'executedAction':{'done':{'success':True}}}}]})
                        draft.observe(history);bundle=draft.seal(history)
                        assert bundle['provenance']['method']=='live_compiled' and bundle['provenance']['finalizationAttempts']==0
                    else:
                        agent=Replay(task=goal.goal,browser=browser,tools=tools,llm=ChatOpenAI(model='test',api_key='not-used'),use_vision=False,use_judge=False,file_system_path=str(Path(d)/f'files-{iteration}'))
                        native=AgentHistoryList.load_from_dict(bind_procedure(bundle,{}),AgentOutput.type_with_custom_actions(model))
                        for item in native.history:await agent._execute_history_step(item,0)
                    assert server.queries==titles,(server.queries,titles)
                    report=json.loads(base64.b64decode(files[0]['bytes']));assert [r['query'] for r in report]==titles
                    assert [r['value']['summary'] for r in report]==[t+' / '+revision for t in titles]
                    summaries.append({'run':iteration+1,'items':len(report),'revision':revision})
                finally:await browser.kill()
    finally:end_checks(token);server.shutdown()
    print(json.dumps({'passed':True,'runs':summaries,'compilerModelCalls':0,'externalSubmissions':0,'sameFixedBundle':True},ensure_ascii=False))

asyncio.run(main())
