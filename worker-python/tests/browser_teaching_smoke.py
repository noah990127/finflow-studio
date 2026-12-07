"""Real Chromium smoke test. Run inside the browser image with --network none."""
import asyncio
import os
import tempfile
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from app.browser_agent.live_draft import LiveDraft
from app.browser_agent.navigation import navigate_entry
from app.browser_agent.procedure import bind_procedure
from app.browser_agent.remote_view import DisplayLease
from app.browser_agent.runtime import BrowserGoal
from app.browser_agent.teaching import NavigationTeaching
from browser_use import Browser


class Demo(BaseHTTPRequestHandler):
    def do_GET(self):
        target = '/catalog' if self.path == '/' else '/reports'
        if self.path=='/app':
            body=b'<html><body style="margin:0"><a id="next" style="display:block;width:300px;height:90px" href="#/catalog">Next</a><script>function update(){document.querySelector("#next").href=location.hash==="#/catalog"?"#/reports":"#/catalog"}addEventListener("hashchange",update);update()</script></body></html>'
        else:
            body = f'<html><body style="margin:0"><a style="display:block;width:300px;height:90px" href="{target}">Next</a></body></html>'.encode()
        self.send_response(200)
        self.send_header('Content-Type','text/html')
        self.send_header('Content-Length',str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self,*args):
        pass


async def smoke():
    server = ThreadingHTTPServer(('127.0.0.1',0),Demo)
    threading.Thread(target=server.serve_forever,daemon=True).start()
    base = f'http://127.0.0.1:{server.server_port}'

    spa=os.environ.get('TEACHING_SPA_FIXTURE')=='1'
    entry='/app#/home' if spa else '/'
    destinations=['/app#/catalog','/app#/reports'] if spa else ['/catalog','/reports']

    async def progress(_):
        pass

    async def wait_url(browser,url):
        for _ in range(50):
            if await browser.get_current_page_url()==url:
                await asyncio.sleep(.3)
                return
            await asyncio.sleep(.1)
        raise AssertionError('Synthetic page did not load')

    def receipt(name,args,url,success=False):
        action = {name:args}
        return {'model_output':{'action':[action]},'state':{'url':url,'interacted_element':[None]},
                'result':[{'metadata':{'executedAction':action},'success':success}]}

    try:
        with tempfile.TemporaryDirectory(prefix='browser-use-user-data-dir-') as tmp:
            async with DisplayLease():
                browser = Browser(headless=False,keep_alive=True,enable_default_extensions=False,
                                  allowed_domains=['127.0.0.1'],user_data_dir=tmp,
                                  executable_path=os.environ['BROWSER_EXECUTABLE_PATH'])
                try:
                    await browser.start()
                    await navigate_entry(browser,base+entry,progress)
                    await wait_url(browser,base+entry)
                    recorder = NavigationTeaching(browser,{'127.0.0.1'})
                    assert await recorder.start()
                    for route in destinations:
                        page = await browser.get_current_page()
                        mouse = await page.mouse
                        await mouse.click(30,30)
                        await wait_url(browser,base+route)
                    result = await recorder.stop()
                    assert not result['unsupported'] and len(result['steps'])==2,result
                    print('REAL_HUMAN_CLICK_RECORD_OK',flush=True)
                    history = {'history':[receipt('navigate',{'url':base+entry,'new_tab':False},base+entry),
                                          receipt('done',{'success':True},base+destinations[-1],True)],
                               'humanTeaching':[{'afterStep':1,**result}]}
                    goal = BrowserGoal(url=base+entry,goal='Learn page navigation',approval_mode='AUTO',
                                       allowed_domains=['127.0.0.1'])
                    path = Path(tmp)
                    draft = LiveDraft(path/'test.draft.json','synthetic',goal,path/'test.history.json')
                    draft.observe(history)
                    bundle = draft.seal(history)
                    print('COMPILE_OK',flush=True)
                    for attempt in range(2):
                        for item in bind_procedure(bundle,{})['history']:
                            action = item['model_output']['action'][0]
                            if 'navigate' in action:
                                url = action['navigate']['url']
                                await navigate_entry(browser,url,progress)
                                await wait_url(browser,url)
                        assert await browser.get_current_page_url()==base+destinations[-1]
                        print('REPLAY_OK',attempt+1,flush=True)
                finally:
                    await browser.kill()
    finally:
        server.shutdown()


if __name__ == '__main__':
    asyncio.run(smoke())
