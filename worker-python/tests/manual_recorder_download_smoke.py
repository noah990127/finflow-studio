"""Actual Chromium Codegen signals and file bytes, then native replay in a fresh profile."""
import asyncio
import json
import os
import tempfile
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from playwright.async_api import async_playwright
from app.manual_recorder import downloads, service
from app.manual_recorder.capture_worker import Capture, attach
from app.manual_recorder.engine import replay


class Files(BaseHTTPRequestHandler):
    revision = 'first'

    def do_GET(self):
        if self.path == '/image.svg':
            body=f'<svg xmlns="http://www.w3.org/2000/svg" width="80" height="40"><text y="20">{self.revision}</text></svg>'
            mime='image/svg+xml'
        elif self.path == '/export':
            body='name,value\nrevision,'+self.revision
            mime='text/csv'
        else:
            body='<a href="/export" download="report.csv">Export report</a><img alt="Chart" src="/image.svg">'
            mime='text/html'
        self.send_response(200)
        self.send_header("Content-Type",mime)
        self.end_headers()
        self.wfile.write(body.encode())
    def log_message(self,*args):pass


async def check(root,url):
    service.ROOT=root
    record=dict(id='demo',title='导出',url=url,status='RECORDING',runs=[],published=[])
    folder=service.folder(record)
    folder.mkdir(parents=True)
    batch=downloads.new_batch(folder)
    cap=Capture(folder)
    async with async_playwright() as pw:
        browser=await pw.chromium.launch(headless=True,executable_path=os.getenv("MANUAL_RECORDER_EXECUTABLE"))
        page=await browser.new_page()
        await page.goto(url)
        cap.actions.append({"action":"navigate","code":"    page.goto("+repr(url)+")"})
        await attach(page.context,cap,page)
        await asyncio.sleep(.4)
        await page.get_by_text("Export report").click()
        await asyncio.sleep(.65)
        await page.get_by_alt_text("Chart").click(button="right")
        # Chromium's OS menu isn't scriptable in headless mode. Select the same
        # displayed resource through a browser download after the trusted right click.
        await page.evaluate("""() => {const a=document.createElement('a');a.href=document.querySelector('img').currentSrc;a.download='image.svg';a.click()}""")
        for _ in range(60):
            if len(downloads.items(batch))==2 and len(cap.download_signals)==2:break
            await asyncio.sleep(.1)
        await browser.close()
    cap.flush()
    assert len(downloads.items(batch))==2
    service.archive_staging(record)
    service.adapt_capture(record)
    assert record['status']=='DRAFT',(record.get('error'),cap.download_signals,cap.download_events,[(a.get('button'),a.get('action'),a.get('time')) for a in cap.actions])
    program=json.loads((root/'recordings'/(record['program']['hash']+'.json')).read_text())
    assert [s['download']['mode'] for s in program['steps'] if 'download' in s]==['event','image']
    Files.revision='second'
    target=downloads.new_batch(folder)
    result=await replay(program,{},{},folder/'replay-profile',lambda _:None,headless=True)
    assert result['status']=='AWAITING_BUSINESS_REVIEW',result.get('error')
    for path,rev in [(batch,'first'),(target,'second')]:
        items=downloads.items(path)
        assert {i['name'] for i in items}=={'image.svg','report.csv'}
        for item in items:assert rev.encode() in (path/(item['id']+'.bin')).read_bytes()
    print('PASS: recorded two actual downloads, archived native component, replayed with new bytes')


if __name__=='__main__':
    with ThreadingHTTPServer(('127.0.0.1',0),Files) as server,tempfile.TemporaryDirectory() as tmp:
        threading.Thread(target=server.serve_forever,daemon=True).start()
        asyncio.run(check(Path(tmp),f'http://127.0.0.1:{server.server_port}/'))
