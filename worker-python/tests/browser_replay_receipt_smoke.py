"""Offline real Chromium regression: repeated delivery must verify the current receipt."""
import asyncio, os, tempfile, threading, json
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from browser_use import Browser, Tools
from app.browser_agent.flow_tools import register
from app.browser_agent.interaction import BrowserTaskFailure
from app.browser_agent.post_submit_verification import verify_with_inspection, split_receipt_navigation

class Page(BaseHTTPRequestHandler):
    def do_GET(self):
        body=b'''<html><body><button id="submit" type="button" onclick="submitOnce()">Submit delivery</button>
        <button id="history" type="button" onclick="showRecords()">View delivery records</button>
        <button id="old" type="button" onclick="showOld()">Open previous receipt</button>
        <p id="receipt">OLD-ATTEMPT</p><p id="count">0</p>
        <script>
        let count=0;
        function submitOnce(){count++;document.getElementById('count').textContent=count;document.getElementById('receipt').textContent='OLD-ATTEMPT';}
        function showRecords(){document.getElementById('receipt').textContent='DELIVERY-'+count;}
        function showOld(){document.getElementById('receipt').textContent='OLD-ATTEMPT';}
        </script></body></html>'''
        self.send_response(200);self.send_header('Content-Length',str(len(body)));self.end_headers();self.wfile.write(body)
    def log_message(self,*_):pass

async def main():
    server=ThreadingHTTPServer(('127.0.0.1',0),Page)
    threading.Thread(target=server.serve_forever,daemon=True).start()
    with tempfile.TemporaryDirectory() as d:
        browser=Browser(headless=True, keep_alive=True,allowed_domains=['127.0.0.1'],
                        executable_path=os.environ.get('BROWSER_EXECUTABLE_PATH'),user_data_dir=str(Path(d)/'browser-use-user-data-dir-test'))
        try:
            await browser.start()
            from app.browser_agent.navigation import navigate_entry
            async def progress(_):pass
            await navigate_entry(browser,f'http://127.0.0.1:{server.server_port}/',progress)
            from browser_use.filesystem.file_system import FileSystem
            fs=FileSystem(str(Path(d)/'files'))
            native=Tools()
            readonly=Tools()
            async def human(*_):raise AssertionError('manual intervention unexpected')
            register(readonly,browser,None,human,[],native_tools=native,read_only=True)
            async def index(key):
                state=await browser.get_browser_state_summary(include_screenshot=False)
                return next(i for i,node in state.dom_state.selector_map.items() if (node.attributes or {}).get('id')==key)
            async def click(toolset,key,operation,effect):
                model=toolset.registry.create_action_model()
                action=model(workflow_click={'index':await index(key),'operation':operation,'effect':effect})
                return await toolset.act(action,browser_session=browser,file_system=fs)
            # Test fixture writes use native click, never the inspection registry.
            for attempt in (1,2):
                action=native.registry.create_action_model()(click={'index':await index('submit')})
                r=await native.act(action,browser_session=browser,file_system=fs)
                assert not r.error,r.error
                async def verify():
                    page=await browser.get_current_page()
                    text=await page.evaluate("() => document.getElementById('receipt').textContent")
                    if text!=f'DELIVERY-{attempt}':raise BrowserTaskFailure('OUTCOME_NOT_VERIFIED','old record')
                    return text
                async def discover():
                    blocked=await click(readonly,'submit','another_submit','write')
                    assert blocked.error,'read-only inspection accepted a write'
                    r=await click(readonly,'history','view_records','read')
                    assert not r.error,r.error
                assert await verify_with_inspection(verify,discover)==f'DELIVERY-{attempt}'
                page=await browser.get_current_page()
                assert str(await page.evaluate("() => document.getElementById('count').textContent"))==str(attempt)
            print('REAL_REPEATED_DELIVERY_CURRENT_RECEIPT_VERIFIED_TWICE; EXACTLY_TWO_SUBMISSIONS')
        finally:
            await browser.stop()
            server.shutdown()

if __name__=='__main__':asyncio.run(main())
