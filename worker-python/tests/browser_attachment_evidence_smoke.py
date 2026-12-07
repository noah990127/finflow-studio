"""Synthetic, network-disabled real Chromium test for attachment evidence."""
import asyncio
import hashlib
import os
import tempfile
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock

from browser_use import Browser
from app.browser_agent.attachments import AttachmentInfo, materialize
from app.browser_agent.flow_tools import register
from app.browser_agent.navigation import navigate_entry
from app.browser_agent.remote_view import DisplayLease


class Registry:
    def __init__(self): self.actions={}
    def action(self,_):
        def decorate(fn): self.actions[fn.__name__]=fn;return fn
        return decorate


class Demo(BaseHTTPRequestHandler):
    def do_GET(self):
        # The real browser receives files, but the synthetic form has no
        # submission handler or upload route. Only render local file chips.
        body=b"""<html><body><div id="host"></div><script>
        const root=document.getElementById('host').attachShadow({mode:'open'});
        root.innerHTML='<form><input type="file"><div id="attachments"></div></form>';
        const input=root.querySelector('input');
        input.addEventListener('change',()=>{
          for(const f of input.files){ const row=document.createElement('p');
            row.title=f.name;row.textContent=f.name.slice(0,3)+'... ('+f.size+' bytes)';root.querySelector('#attachments').append(row); }
          input.value='';
        });
        </script></body></html>"""
        self.send_response(200);self.send_header('Content-Type','text/html');self.send_header("Content-Length",str(len(body)))
        self.end_headers();self.wfile.write(body)
    def log_message(self,*args):pass


async def smoke():
    server=ThreadingHTTPServer(('127.0.0.1',0),Demo)
    threading.Thread(target=server.serve_forever,daemon=True).start()
    url=f'http://127.0.0.1:{server.server_port}/'
    try:
        with tempfile.TemporaryDirectory(prefix='browser-use-user-data-dir-') as tmp:
            async with DisplayLease():
                browser=Browser(headless=False,keep_alive=True,enable_default_extensions=False,
                                allowed_domains=['127.0.0.1'],user_data_dir=tmp,
                                executable_path=os.environ['BROWSER_EXECUTABLE_PATH'])
                try:
                    await browser.start()
                    async def progress(_):pass
                    await navigate_entry(browser,url,progress)
                    await asyncio.sleep(.5)
                    files={'report':'梳理报告.md','flow':'流程图.md','gap':'缺口报告.md'}
                    content={a:a.encode() for a in files}
                    manifest=[AttachmentInfo(alias=a,name=n,size=len(content[a]),sha256=hashlib.sha256(content[a]).hexdigest()) for a,n in files.items()]
                    materialized=materialize(Path(tmp),manifest,content)
                    tools=Registry()
                    values=register(tools,browser,object(),AsyncMock(),[],'AUTO',attachments=materialized,attachment_hosts={'127.0.0.1'})
                    for alias in files:
                        state=await browser.get_browser_state_summary(include_screenshot=False)
                        candidates=[i for i,node in state.dom_state.selector_map.items() if browser.is_file_input(node)]
                        assert len(candidates)==1, f'expected one file input, got {len(candidates)}'
                        result=await tools.actions['workflow_attach'](candidates[0],[alias])
                        assert not result.error,result.error
                    assert values.attachment_checkpoint.status()['phase']=='SELECTING'
                    result=await tools.actions['workflow_verify_attachments']()
                    assert not result.error,result.error
                    assert values.attachment_checkpoint.status()['phase']=='VERIFIED'
                    assert values.attachment_checkpoint.status()['submissionState']=='NOT_DISPATCHED'
                    print('REAL_SHADOW_DOM_THREE_ATTACHMENTS_VERIFIED',flush=True)
                    print('FINAL_SUBMISSION_NOT_DISPATCHED',flush=True)
                    values.require_attachments()
                finally:
                    await browser.kill()
    finally:server.shutdown()


if __name__=='__main__':
    asyncio.run(smoke())
