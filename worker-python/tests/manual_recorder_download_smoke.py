"""Actual Chromium Codegen signals and file bytes, then native replay in a fresh profile."""
import asyncio
import json
import os
import tempfile
import threading
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from playwright.async_api import async_playwright
from app.manual_recorder import downloads, service
from app.manual_recorder.capture_worker import Capture, attach
from app.manual_recorder.engine import replay
from app.manual_recorder.page_assist import PageAssist


class Files(BaseHTTPRequestHandler):
    revision = 'first'
    mode = "immediate"

    def do_GET(self):
        if self.path.endswith('.svg'):
            body=f'<svg xmlns="http://www.w3.org/2000/svg" width="80" height="40"><text y="20">{self.revision}</text></svg>'
            mime='image/svg+xml'
            if self.mode=='broken' and self.path=='/image.svg': body='invalid image data'
        elif self.path == '/export':
            body='name,value\nrevision,'+self.revision
            mime='text/csv'
        else:
            body='<a href="/export" download="report.csv">Export report</a>'
            body+=''.join(f'<img src="/other{i}.svg">' for i in range(3))
            if self.mode=='reordered': body+='<img src="/unexpected.svg">'
            if self.mode in {'delayed','lazy','never'}:
                body+='<img width="80" height="40" style="display:block;margin-top:10000px">'
                if self.mode=='delayed':
                    body+="<script>document.querySelector('a').onclick=()=>setTimeout(()=>document.images[3].src='/image.svg',600)</script>"
                if self.mode=='lazy':
                    body+="<script>new IntersectionObserver(([e],o)=>{if(e.isIntersecting){e.target.src='/image.svg';o.disconnect()}}).observe(document.images[3])</script>"
            else:body+='<img src="/image.svg">'
            mime='text/html'
        self.send_response(200)
        self.send_header("Content-Type",mime)
        self.end_headers()
        self.wfile.write(body.encode())
    def log_message(self,*args):pass


async def check(root,url):
    service.ROOT=root
    task_id=uuid.uuid4()
    record=dict(guidedTask=str(task_id),id='demo',title='导出',url=url,status='RECORDING',runs=[],published=[])
    service.records[record["id"]]=record
    folder=service.folder(record)
    folder.mkdir(parents=True)
    batch=downloads.new_batch(folder)
    cap=Capture(folder)
    async with async_playwright() as pw:
        browser=await pw.chromium.launch(headless=True,executable_path=os.getenv("MANUAL_RECORDER_EXECUTABLE"))
        page=await browser.new_page()
        await page.goto(url)
        cap.actions.append({"action":"navigate","code":"    page.goto("+repr(url)+")"})
        guide=PageAssist(page,url,None,download_batch=batch)
        await guide.install()
        await attach(page.context,cap,page)
        await asyncio.sleep(.4)
        await page.get_by_text("Export report").click()
        await asyncio.sleep(.65)
        await page.locator("img").nth(3).click(button="right")
        # Chromium's OS menu isn't scriptable in headless mode. Select the same
        # displayed resource through a browser download after the trusted right click.
        await page.evaluate("""() => {const a=document.createElement('a');a.href=document.images[3].currentSrc;a.download='image.svg';a.click()}""")
        for _ in range(60):
            if len(downloads.items(batch))==2 and len(cap.download_signals)==2:break
            await asyncio.sleep(.1)
        async def wait_notice(text):
            for _ in range(40):
                if guide.current in guide.contexts:
                    result=await guide.cdp.send("Runtime.evaluate", {"contextId":guide.current,
                        "expression":"__nexusUI.shadow.querySelector('.downloads')?.textContent","returnByValue":True})
                    if text in (result["result"].get("value") or ""):return
                await asyncio.sleep(.1)
            raise AssertionError(text)
        exported=next(i for i in downloads.items(batch) if i["name"]=="report.csv")
        file_id=uuid.UUID(exported["id"])
        await wait_notice("已下载，正在保存到项目 · report.csv")
        async def acknowledge(saved):
            await service.project_download_state("demo",file_id,service.ProjectDownloadState(taskId=task_id,saved=saved))
        await acknowledge(False)
        await wait_notice("保存失败，请在 Studio 点「重新保存文件」 · report.csv")
        await acknowledge(True)
        await wait_notice("已保存到项目资料 · report.csv")
        await acknowledge(False)
        assert next(i for i in downloads.items(batch) if i["id"]==str(file_id))["projectState"]=="saved"
        await browser.close()
    cap.flush()
    assert len(downloads.items(batch))==2
    service.archive_staging(record)
    service.adapt_capture(record)
    assert record['status']=='DRAFT',(record.get('error'),cap.download_signals,cap.download_events,[(a.get('button'),a.get('action'),a.get('time')) for a in cap.actions])
    program=json.loads((root/'recordings'/(record['program']['hash']+'.json')).read_text())
    assert [s['download']['mode'] for s in program['steps'] if 'download' in s]==['event','image']
    # Change the business entry without modifying the recorded Python or its hash.
    recorded=json.dumps(program,sort_keys=True)
    fresh=url.split('#')[0]+'?meeting=2#/mail/list'
    async def verify_entry(page):
        assert page.url==fresh,page.url
        return True
    Files.revision='second'
    target=downloads.new_batch(folder)
    result=await replay(program,{},{},folder/'replay-profile',lambda _:None,headless=True,prepare_wait=verify_entry,entry_override=fresh)
    assert json.dumps(program,sort_keys=True)==recorded
    assert result['status']=='AWAITING_BUSINESS_REVIEW',result.get('error')
    for path,rev in [(batch,'first'),(target,'second')]:
        items=downloads.items(path)
        assert {i['name'] for i in items}=={'image.svg','report.csv'}
        for item in items:assert rev.encode() in (path/(item['id']+'.bin')).read_bytes()
    assert program["steps"][-1]["download"]["imageKey"]
    assert "nth(" in program["steps"][-1]["targetSource"]
    from unittest.mock import patch
    for mode,error in [('delayed',None),('lazy',None),('broken','加载或解码失败'),
                       ('never','仍在加载'),('reordered','与示范不符')]:
        Files.mode=mode
        Files.revision=mode
        batch=downloads.new_batch(folder)
        with patch.object(downloads,'IMAGE_TIMEOUT',2):
            result=await replay(program,{},{},folder/'replay-profile',lambda _:None,headless=True)
        images=[f for f in downloads.items(batch) if f['name']=='image.svg']
        if error:
            assert result['status']=='FAILED' and error in result['error'] and not images,(mode,result)
        else:
            assert result['status']=='AWAITING_BUSINESS_REVIEW' and len(images)==1,(mode,result)
            assert mode.encode() in (batch/(images[0]['id']+'.bin')).read_bytes()
        print('PASS',mode)
    print('PASS: recorded two actual downloads, archived native component, replayed with new bytes')


if __name__=='__main__':
    with ThreadingHTTPServer(('127.0.0.1',0),Files) as server,tempfile.TemporaryDirectory() as tmp:
        threading.Thread(target=server.serve_forever,daemon=True).start()
        asyncio.run(check(Path(tmp),f'http://127.0.0.1:{server.server_port}/#/mail/list'))
