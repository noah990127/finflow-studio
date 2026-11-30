"""Opt-in real Agent, synthetic local list fixture, no external business actions."""
import asyncio,base64,html,json,os,sys,tempfile,threading
from pathlib import Path
from urllib.parse import urlsplit,parse_qs
from http.server import BaseHTTPRequestHandler,ThreadingHTTPServer
ROOT=Path(__file__).resolve().parents[1];sys.path.insert(0,str(ROOT/'worker-python'))
from dotenv import dotenv_values
from app.browser_agent.runtime import BrowserGoal,BrowserUseRuntime
from app.browser_agent.live_draft import LiveDraft,active_draft

class Page(BaseHTTPRequestHandler):
    titles=['Alpha','Beta'];revision='first';queries=[]
    def do_GET(self):
        path=urlsplit(self.path)
        if path.path=='/search':
            term=parse_qs(path.query).get('q',[''])[0];Page.queries.append(term)
            content=f'<h1>查询结果</h1><p>名称：{html.escape(term)}</p><p>当前说明：{html.escape(term)} {Page.revision}</p>'
        else:
            content='<h1>当前项目列表</h1><p>逐条查询使用 /search?q=名称</p><ul>'+''.join(f'<li>{html.escape(t)}</li>' for t in Page.titles)+'</ul>'
        self.send_response(200);self.send_header('Content-Type','text/html; charset=utf-8');self.end_headers();self.wfile.write(('<meta charset="utf-8"><title>Local list</title>'+content).encode())
    def log_message(self,*args):pass

async def main():
    for key,value in dotenv_values(ROOT/'.env').items():
        if value and key.startswith(('BROWSER_','DEEPSEEK_')):os.environ.setdefault(key,value)
    os.environ.update(ANONYMIZED_TELEMETRY='false',BROWSER_USE_CLOUD_SYNC='false',NO_PROXY='localhost,127.0.0.1,::1')
    server=ThreadingHTTPServer(('127.0.0.1',0),Page);threading.Thread(target=server.serve_forever,daemon=True).start()
    url=f'http://127.0.0.1:{server.server_port}/'
    goal=BrowserGoal(url=url,goal='读取本地当前项目列表（2至3项），通过页面所示公开搜索地址逐项查询各名称的当前说明，输出包含每个名称和说明的JSON文件。每次执行都重新读取当前列表，不保存旧标题；使用一致的结构化列表和批量只读查询。仅访问该本地网站。',approval_mode='AUTO',allowed_domains=['127.0.0.1'],business_stages=[{'id':'read','title':'读取项目列表'},{'id':'collect','title':'逐项查询说明'},{'id':'report','title':'生成结果文件'}])
    async def progress(message):
        if isinstance(message,dict): print('draft',message.get('draftProgress',{}).get('state','progress'),flush=True)
        else:print(message,flush=True)
    async def human(*args):raise AssertionError('Unexpected human interaction in read-only fixture')
    try:
        with tempfile.TemporaryDirectory() as directory:
            root=Path(directory);first=root/'first';first.mkdir()
            draft=LiveDraft(root/'draft.json','local-test',goal,root/'history.json');token=active_draft.set(draft)
            try:result=await BrowserUseRuntime().run(goal,first,progress,human)
            finally:active_draft.reset(token)
            bundle=result.get('procedure');assert bundle,result.get('procedureError')
            assert bundle['provenance']['method']=='live_compiled',bundle['provenance']
            assert bundle['provenance']['finalizationAttempts']==0
            assert any('workflow_collect' in item['model_output']['action'][0] for item in bundle['history']['history'])
            assert [x['id'] for x in bundle['business_stages']]==['read','collect','report']
            markers=[item['model_output']['action'][0]['workflow_stage']['stage_id'] for item in bundle['history']['history'] if 'workflow_stage' in item['model_output']['action'][0]]
            assert list(dict.fromkeys(markers))==['read','collect','report'],markers
            assert set(Page.queries)==set(Page.titles),Page.queries
            Page.titles=['Current A','Current B','Current C'];Page.revision='second';Page.queries.clear()
            second=root/'second';second.mkdir();replay=await BrowserUseRuntime().run(goal,second,progress,human,replay=bundle)
            contents=[base64.b64decode(f['bytes']).decode() for f in replay['files']]
            assert set(Page.queries)==set(Page.titles),Page.queries
            assert any(all(t in text and 'second' in text for t in Page.titles) for text in contents),contents
            print(json.dumps({'passed':True,'method':'live_compiled','compilerModelCalls':0,'firstItems':2,'replayItems':3,'businessStages':3,'externalSubmissions':0}),flush=True)
    finally:server.shutdown()

asyncio.run(main())
