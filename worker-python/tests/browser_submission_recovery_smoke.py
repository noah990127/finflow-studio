"""Real isolated browser: explicit blocking field validation, then one local success."""
import asyncio
import os
from pathlib import Path
from tempfile import TemporaryDirectory
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from threading import Thread
from types import SimpleNamespace
from unittest.mock import AsyncMock
from browser_use import Browser, Tools
from browser_use.filesystem.file_system import FileSystem
from app.browser_agent.navigation import navigate_entry
from app.browser_agent.submission_evidence import validation_surface, definite_rejection, rejection_dismiss_control, BusinessFeedback
from app.browser_agent.input_compat import bound_field_receipt, verify_final_bound_field

class Fixture(BaseHTTPRequestHandler):
    writes=0
    def do_GET(self):
        content=b"""<!doctype html><html><body>
        <div id="fieldbox"><span id="chip" class="token" data-value="a@example.test" style="display:none">a@example.test<button aria-label="Remove" onclick="document.getElementById('chip').style.display='none'">x</button></span><input id="field" aria-label="Field"></div>
        <input id="subject" aria-label="Subject" value="title"><button id="submit" onclick="sendForm()">Submit</button>
        <div id="dialog" style="display:none;position:fixed;z-index:10000;left:35%;top:40%;width:30%;background:white;border:1px solid black;padding:20px">
          <p>The recipient address(es) are invalid.</p><button id="dismiss" onclick="document.getElementById('dialog').style.display='none'">OK</button>
        </div><p id="result"></p><script>
          function sendForm() {
            if(document.getElementById('field').value !== 'valid') {
              document.getElementById('dialog').style.display='block'; return;
            }
            fetch('/commit',{method:'POST'}).then(()=>document.getElementById('result').textContent='Saved');
          }
        </script></body></html>"""
        self.send_response(200);self.send_header('Content-Type','text/html');self.end_headers();self.wfile.write(content)
    def do_POST(self):
        assert self.path=='/commit'
        Fixture.writes+=1;self.send_response(200);self.end_headers()
    def log_message(self,*_):pass

async def main():
    server=ThreadingHTTPServer(('127.0.0.1',0),Fixture)
    Thread(target=server.serve_forever,daemon=True).start()
    try:
        with TemporaryDirectory() as d:
            browser=Browser(headless=True,keep_alive=True,enable_default_extensions=False,allowed_domains=['127.0.0.1'],executable_path=os.environ.get('BROWSER_EXECUTABLE_PATH'),user_data_dir=str(Path(d)/'browser-use-user-data-dir-test'))
            try:
                await browser.start()
                async def progress(_):pass
                await navigate_entry(browser,f'http://127.0.0.1:{server.server_port}/',progress)
                tools=Tools();fs=FileSystem(str(Path(d)/'files'))
                async def index(id):
                    state=await browser.get_browser_state_summary(include_screenshot=False)
                    return next(i for i,node in state.dom_state.selector_map.items() if (node.attributes or {}).get('id')==id)
                async def click(id):
                    action=tools.registry.create_action_model()(click={'index':await index(id)})
                    result=await tools.act(action,browser_session=browser,file_system=fs)
                    assert not result.error,result.error
                before=await validation_surface(browser)
                assert before and not before.notices
                await click('submit')
                decision=BusinessFeedback(outcome='REJECTED',evidence_ref='F1',explicit_precommit_rejection=True,reason='Form input rejected before submission')
                actual_model=os.environ.get('NEXUS_SMOKE_ACTUAL_MODEL')=='1'
                if actual_model:
                    from app.browser_agent.runtime import finalization_model
                    llm=finalization_model()
                else:
                    llm=SimpleNamespace(ainvoke=AsyncMock(return_value=SimpleNamespace(completion=decision)))
                feedback=await definite_rejection(browser,before,llm)
                assert feedback and 'recipient address(es) are invalid' in feedback['evidence'], (before,await validation_surface(browser))
                if not actual_model:assert llm.ainvoke.await_count==2
                assert Fixture.writes==0
                assert await rejection_dismiss_control(browser,await index('dismiss'))
                await click('dismiss')
                action=tools.registry.create_action_model()(input={'index':await index('field'),'text':'valid','clear':True})
                assert not (await tools.act(action,browser_session=browser,file_system=fs)).error
                before=await validation_surface(browser)
                await click('submit')
                assert await definite_rejection(browser,before,llm) is None
                for _ in range(20):
                    if Fixture.writes==1:break
                    await asyncio.sleep(.1)
                assert Fixture.writes==1
                # Actual same-node readback protects against later field mutation.
                field=await bound_field_receipt(browser,await index('field'))
                assert await verify_final_bound_field(field,'valid')
                page=await browser.get_current_page()
                await page.evaluate("() => { const el=document.getElementById('field'); el.value=''; document.getElementById('chip').style.display='inline-block'; }")
                assert await verify_final_bound_field(field,'a@example.test')
                await page.evaluate("() => document.getElementById('chip').firstChild.textContent='a@example.testtitle'")
                assert not await verify_final_bound_field(field,'a@example.test')
                print('REAL DOM: custom English validation dialog bound to model evidence; zero writes before correction; exactly one after; committed-token corruption rejected')
            finally:
                await browser.stop()
    finally:
        server.shutdown()

if __name__=='__main__':asyncio.run(main())
