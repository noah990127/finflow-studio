"""Real isolated Chromium: outcome lookup must read a fresh document, never repost."""
import asyncio, os, tempfile, threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from browser_use import Browser, Tools
from app.browser_agent.navigation import navigate_entry
from app.browser_agent.post_submit_verification import fresh_receipt_entry, verify_with_inspection
from app.browser_agent.interaction import BrowserTaskFailure

class Page(BaseHTTPRequestHandler):
    count=0
    def do_GET(self):
        body=f'''<html><body><button id="commit" onclick="fetch('/commit',{{method:'POST'}}).then(()=>document.getElementById('indicator').textContent='queued')">Submit local delivery</button><p id="indicator"></p><p id="receipt">DELIVERY-{Page.count}</p></body></html>'''.encode()
        self.send_response(200);self.send_header('Content-Length',str(len(body)));self.end_headers();self.wfile.write(body)
    def do_POST(self):
        assert self.path=='/commit'
        Page.count+=1
        self.send_response(200);self.end_headers()
    def log_message(self,*_):pass

async def main():
    server=ThreadingHTTPServer(('127.0.0.1',0),Page)
    threading.Thread(target=server.serve_forever,daemon=True).start()
    url=f'http://127.0.0.1:{server.server_port}/'
    with tempfile.TemporaryDirectory() as d:
        async with asyncio.timeout(60):
            browser=Browser(headless=True,keep_alive=True,enable_default_extensions=False,allowed_domains=['127.0.0.1'],executable_path=os.environ.get('BROWSER_EXECUTABLE_PATH'),user_data_dir=str(Path(d)/'browser-use-user-data-dir-test'))
            try:
                await browser.start()
                async def progress(_):pass
                await navigate_entry(browser,url,progress)
                tools=Tools()
                from browser_use.filesystem.file_system import FileSystem
                fs=FileSystem(str(Path(d)/'files'))
                for attempt in (1,2):
                    state=await browser.get_browser_state_summary(include_screenshot=False)
                    i=next(i for i,n in state.dom_state.selector_map.items() if (n.attributes or {}).get('id')=='commit')
                    r=await tools.act(tools.registry.create_action_model()(click={'index':i}),browser_session=browser,file_system=fs)
                    assert not r.error,r.error
                    for _ in range(30):
                        if Page.count==attempt:break
                        await asyncio.sleep(.1)
                    async def verify():
                        page=await browser.get_current_page()
                        text=await page.evaluate("() => document.getElementById('receipt').textContent")
                        if text!=f'DELIVERY-{attempt}':raise BrowserTaskFailure('OUTCOME_NOT_VERIFIED','cached list')
                        return text
                    async def discover():
                        await fresh_receipt_entry(browser,url)
                    assert await verify_with_inspection(verify,discover)==f'DELIVERY-{attempt}'
                    assert Page.count==attempt
                print('FRESH_DOCUMENT_RECEIPTS_MATCH_TWICE; EXACTLY_TWO_REAL_POSTS')
            finally:
                await browser.stop()
    server.shutdown()

if __name__=='__main__':asyncio.run(main())
