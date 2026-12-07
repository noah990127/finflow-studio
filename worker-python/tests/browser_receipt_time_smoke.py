"""Real browser DOM, isolated static receipt, no external submission."""
import asyncio
import os
from datetime import timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from tempfile import TemporaryDirectory
import threading
from types import SimpleNamespace
from unittest.mock import AsyncMock, patch
from browser_use import Browser
from app.browser_agent.navigation import navigate_entry
from app.browser_agent.verification import Outcome, verify_result
from app.browser_agent.interaction import BrowserTaskFailure


class Page(BaseHTTPRequestHandler):
    posts=0
    def do_GET(self):
        body=b"""<!doctype html><html><body><h1>Sent record detail</h1>
        <p>Subject: isolated delivery</p><p>Recipient: test@example.test</p>
        <p>Dec 5, 2026 11:47</p><p>Send Status: Delivered</p>
        <p>report.md 33K</p><p>Previous record: Dec 5, 2026 03:47</p>
        </body></html>"""
        self.send_response(200);self.send_header('Content-Type','text/html');self.send_header('Content-Length',str(len(body)));self.end_headers();self.wfile.write(body)
    def do_POST(self):
        Page.posts+=1
        self.send_error(405)
    def log_message(self,*_):pass


async def main():
    server=ThreadingHTTPServer(('127.0.0.1',0),Page)
    threading.Thread(target=server.serve_forever,daemon=True).start()
    url=f'http://127.0.0.1:{server.server_port}/'
    try:
        with TemporaryDirectory() as root:
            browser=Browser(headless=True,keep_alive=True,enable_default_extensions=False,allowed_domains=['127.0.0.1'],executable_path=os.environ.get('BROWSER_EXECUTABLE_PATH'),user_data_dir=str(Path(root)/'browser-use-user-data-dir-test'))
            try:
                await browser.start()
                async def progress(_):pass
                await navigate_entry(browser,url,progress)
                parameters={'original_attempt_started_at':'2026-12-05T11:45:33Z','original_attempt_ended_at':'2026-12-05T11:53:00Z'}
                # Isolate receipt binding from provider availability; the page
                # itself is rendered and read by actual browser-use Chromium.
                wrong=Outcome(verified=True,evidence='matches',receipt_kind='record',record_time_ref='RT002',record_timestamp_utc='2026-12-05T11:47:00Z')
                correct=wrong.model_copy(update={'record_time_ref':'RT001','record_timestamp_utc':'2026-12-05T03:47:00Z'})
                with patch('app.browser_agent.verification.browser_clock_zone',return_value=timezone.utc):
                    llm=SimpleNamespace(ainvoke=AsyncMock(return_value=SimpleNamespace(completion=wrong)))
                    try:
                        await verify_result(browser,llm,'verify delivered record',parameters)
                        raise AssertionError('old receipt incorrectly accepted')
                    except BrowserTaskFailure as failure:
                        assert failure.code=='OUTCOME_NOT_VERIFIED',failure
                    llm.ainvoke.return_value=SimpleNamespace(completion=correct)
                    assert await verify_result(browser,llm,'verify delivered record',parameters)=='matches'
                    assert '2026-12-05T11:47:00+00:00' in str(llm.ainvoke.call_args)
                assert Page.posts==0
                print('REAL DOM: current UTC receipt verified; old receipt rejected; zero submissions')
            finally:
                await browser.stop()
    finally:
        server.shutdown()

if __name__=='__main__':asyncio.run(main())
