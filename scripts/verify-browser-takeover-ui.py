"""Render production Vue controls against synthetic task states; no real tasks."""
import asyncio
import os
import uuid
from pathlib import Path
from playwright.async_api import async_playwright, expect

ROOT=Path(__file__).resolve().parents[1]
TASK=str(uuid.uuid4())
HTML=ROOT/'frontend'/f'takeover-test-{uuid.uuid4().hex}.html'

async def main():
    HTML.write_text('<div id="test" style="height:100vh"></div><script type="module">import {createApp,h} from "vue";import View from "/src/components/BrowserLiveView.vue";createApp({render:()=>h(View,{taskId:"'+TASK+'"})}).mount("#test");</script>')
    state={'available':True,'state':'working','interactive':False,'canTakeover':True,'takeoverRequested':False,'promptId':0,'takeoverMode':'verification'}
    try:
        async with async_playwright() as pw:
            browser=await pw.chromium.launch()
            page=await browser.new_page(viewport={'width':1000,'height':650})
            async def mock(route):
                if route.request.url.endswith('/viewer') and route.request.method=='GET':
                    await route.fulfill(json=state)
                elif route.request.url.endswith('/takeover'):
                    state['takeoverRequested']=True
                    await route.fulfill(json={})
                else:
                    # No real VNC ticket or business task needed for button tests.
                    await route.fulfill(status=409,json={'message':'synthetic viewer fixture'})
            await page.route('**/api/browser/agent-tasks/**',mock)
            await page.goto(os.getenv('FINFLOW_TEST_FRONTEND','http://127.0.0.1:5174')+'/'+HTML.name)
            takeover=page.get_by_role('button',name='接管核对',exact=True)
            await expect(takeover).to_be_enabled(timeout=10000)
            await takeover.click()
            await expect(page.get_by_role('button',name='等待接管',exact=True)).to_be_disabled(timeout=10000)
            state.update(state='input-required',interactive=True,canTakeover=False,takeoverRequested=False,promptId=1)
            await expect(page.get_by_role('button',name='交还 Agent',exact=True)).to_be_enabled(timeout=10000)
            state.update(state='working',interactive=False,canTakeover=True,takeoverMode='fixed')
            await expect(takeover).to_be_enabled(timeout=10000)
            state.update(state='input-required',interactive=True,canTakeover=False,promptId=2)
            await expect(page.get_by_role('button',name='结束核对',exact=True)).to_be_enabled(timeout=10000)
            state.update(state='working',interactive=False,canTakeover=True)
            state.pop('takeoverMode')
            await expect(page.get_by_role('button',name='接管示教',exact=True)).to_be_enabled(timeout=10000)
            state.update(state='input-required',interactive=False,canTakeover=False)
            await expect(page.get_by_role('button',name='接管示教',exact=True)).to_be_disabled(timeout=10000)
            await browser.close()
            print('PASS: verification, pending, interactive, fixed, teaching and approval states')
    finally: HTML.unlink(missing_ok=True)

if __name__=='__main__':asyncio.run(main())
