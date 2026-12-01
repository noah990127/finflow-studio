"""Container acceptance fixture: actual Chromium, local synthetic page, no model."""
import asyncio
import os
import threading
from http.server import BaseHTTPRequestHandler,ThreadingHTTPServer
from pathlib import Path
from browser_use import Browser
from app.browser_agent import service
from app.browser_agent.recovery import profile_directory, register_focus, register_liveness


class PageHandler(BaseHTTPRequestHandler):
    def do_GET(self):
        done=self.path.startswith('/done')
        body=('''<!doctype html><html lang="en"><meta charset="utf-8"><title>Nexus remote browser acceptance</title>
        <body style="margin:0;font-family:system-ui;background:#f0f5fa;color:#25456a"><div style="height:100vh;display:flex;align-items:center;justify-content:center;flex-direction:column">
        <h1>Remote browser acceptance</h1><p>Local synthetic page — no business data</p>'''+
        ('<h2>Pointer input verified</h2>' if done else '<a href="/done" style="position:absolute;inset:0;display:grid;place-items:center"><span style="background:#236dcc;color:white;padding:20px 40px;border-radius:8px;margin-top:150px">Click to verify local operation</span></a>')+'</div></body></html>').encode()
        self.send_response(200);self.send_header('Content-Type','text/html;charset=utf-8');self.end_headers();self.wfile.write(body)
    def log_message(self,*_):pass


server=ThreadingHTTPServer(('127.0.0.1',18080),PageHandler)
threading.Thread(target=server.serve_forever,daemon=True).start()


class LocalFixtureRuntime:
    async def run(self,spec,workspace,progress,human,replay=None):
        browser=Browser(headless=False,keep_alive=True,executable_path=os.environ['BROWSER_EXECUTABLE_PATH'],enable_default_extensions=False,
                        allowed_domains=['127.0.0.1'],user_data_dir=str(profile_directory.get()),downloads_path=str(Path(workspace)/'downloads'))
        try:
            await browser.start()
            async def focus():return None
            register_focus.get()(focus)
            register_liveness.get()(lambda: asyncio.sleep(0,result=True))
            await browser.navigate_to('http://127.0.0.1:18080/')
            for step in range(120):
                await progress(f'浏览器 Agent 已处理 {step+1} 步')
                state=await browser.get_browser_state_summary(include_screenshot=False)
                if state.url.endswith('/done'):return 'Actual Chromium pointer input verified on local synthetic page'
                await asyncio.sleep(.5)
            raise RuntimeError('Acceptance test did not receive manual click')
        finally:
            register_focus.get()(None);register_liveness.get()(None)
            await browser.kill()


service.executor.runtime=LocalFixtureRuntime()
app=service.app
