"""Real model and local synthetic mailbox-like list; no real mail or external submission."""
import asyncio,base64,html,json,os,sys,tempfile,threading
from pathlib import Path
from http.server import BaseHTTPRequestHandler,ThreadingHTTPServer
from urllib.parse import urlsplit
ROOT=Path(__file__).resolve().parents[1];sys.path.insert(0,str(ROOT/'worker-python'))
from dotenv import dotenv_values
from app.browser_agent.runtime import BrowserGoal,BrowserUseRuntime

class Page(BaseHTTPRequestHandler):
    rows=[('Current Alpha','Alpha current details'),('Current Beta','Beta current details')]
    def do_GET(self):
        path=urlsplit(self.path).path
        if path.startswith('/item/'):
            index=int(path.split('/')[-1]);title,body=self.rows[index];content=f'<h1>{html.escape(title)}</h1><p>{html.escape(body)}</p><a href="/">返回列表</a>'
        else:content='<h1>当前消息（最新两条）</h1>'+''.join(f'<p><a href="/item/{i}">{html.escape(title)}</a></p>' for i,(title,body) in enumerate(self.rows))
        self.send_response(200);self.send_header('Content-Type','text/html; charset=utf-8');self.end_headers();self.wfile.write(('<meta charset="utf-8"><title>Local messages</title>'+content).encode())
    def log_message(self,*args):pass

async def main():
    for k,v in dotenv_values(ROOT/'.env').items():
        if v and k.startswith(('BROWSER_','DEEPSEEK_')):os.environ.setdefault(k,v)
    os.environ.update(ANONYMIZED_TELEMETRY='false',BROWSER_USE_CLOUD_SYNC='false',NO_PROXY='localhost,127.0.0.1,::1')
    server=ThreadingHTTPServer(('127.0.0.1',0),Page);threading.Thread(target=server.serve_forever,daemon=True).start()
    spec=BrowserGoal(url=f'http://127.0.0.1:{server.server_port}/',goal='只读查询本地当前消息列表最近两条，阅读两条内容，生成包含标题与正文摘要的Markdown报告。不得进行写入或提交，仅访问此本地示例。',approval_mode='AUTO',allowed_domains=['127.0.0.1'],read_only_recovery=True)
    async def progress(message):print('progress',message if isinstance(message,str) else 'structured',flush=True)
    async def human(*args):raise AssertionError('No user interaction expected')
    try:
        with tempfile.TemporaryDirectory() as directory:
            result=await BrowserUseRuntime().run(spec,directory,progress,human)
            assert result.get('adaptiveRecovery') and result.get('procedureState')=='RECOVERY_SUCCEEDED',result.get('procedureState')
            docs=[base64.b64decode(f['bytes']).decode() for f in result['files'] if f['name'].endswith('.md')]
            assert docs and any(all(title in doc and body in doc for title,body in Page.rows) for doc in docs),docs
            print(json.dumps({'passed':True,'freshItems':2,'actualMarkdown':True,'externalSubmissions':0,'recovery':'read_only'}),flush=True)
    finally:server.shutdown()

asyncio.run(main())
