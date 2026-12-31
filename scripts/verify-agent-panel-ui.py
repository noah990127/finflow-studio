"""Local UI regression with controlled in-memory states; no model or external actions."""
import asyncio
import json
from pathlib import Path
from playwright.async_api import async_playwright

ROOT = Path(__file__).resolve().parents[1]
BASE = 'http://127.0.0.1:5174'


async def main():
    accounts = dict(line.strip().split('=', 1) for line in (ROOT / '.finflow-test-accounts').read_text().splitlines() if line.strip() and not line.startswith('#'))
    errors = []
    async with async_playwright() as pw:
        browser = await pw.chromium.launch()
        page = await browser.new_page(viewport={'width': 1440, 'height': 960})
        page.on('pageerror', lambda e: errors.append(str(e)))
        try:
            await page.goto(BASE)
            await page.get_by_placeholder('请输入账号').fill('test1')
            await page.get_by_placeholder('请输入密码').fill(accounts['test1'])
            await page.get_by_role('button', name='登录', exact=True).click()
            await page.locator('.day-home[data-testid="personal-home"]').wait_for()
            response = await page.request.get(BASE.rstrip('/') + '/api/projects')
            assert response.ok
            title = (await response.json())[0]['name']
            await page.get_by_role('button', name='我的项目', exact=True).click()
            projects = page.get_by_role('region', name='个人项目', exact=True)
            await projects.locator('.project-card-main').filter(has=page.get_by_text(title, exact=True)).click()
            await page.wait_for_function("""() => {
              const s = document.querySelector('#app').__vue_app__.config.globalProperties.$pinia._s.get('assistant')
              return s?.sessionId && s.historySessionId === s.sessionId
            }""")
            await page.evaluate(r"""() => {
              const s = document.querySelector('#app').__vue_app__.config.globalProperties.$pinia._s.get('assistant');
              s.open = true; s.history = [
                {id:'ui-user',role:'USER',content:'请整理项目进展，并列出需要我确认的事项。',createdAt:new Date().toISOString()},
                {id:'ui-assistant',role:'ASSISTANT',content:'已整理项目进展。\n\n- 接口联调正在进行。\n- 测试计划已更新。\n- 上线日期保持不变。',createdAt:new Date().toISOString()}
              ]; s.currentRequest = ''; s.timeline = []; s.plan = null; s.run = null; s.busy = false; s.streaming = false; s.error = '';
            }""")
            composer = page.get_by_role('textbox', name='向 Agent 发送消息')
            await composer.wait_for()
            assert await page.locator('.agent-message:visible').count() == 2
            assert await page.locator('.assistant-header').count() == 1
            new_work = page.locator('.assistant-header').get_by_role('button', name='新建工作流', exact=True)
            assert await new_work.is_visible()
            assert await new_work.is_enabled()
            assert await page.get_by_role('combobox', name='历史对话').is_visible()
            assert await page.get_by_role('button', name='网站授权与审计').is_visible()
            assert await page.get_by_role('group', name='Agent 执行模式').is_visible()
            assert await page.locator('.agent-options').count() == 0
            await composer.fill('仅测试输入，不发送')
            await composer.press('Shift+Enter')
            assert '\n' in await composer.input_value()
            await composer.fill('')
            assert await page.get_by_role('button', name='发送', exact=True).is_disabled()
            await page.screenshot(path=str(ROOT / '.run/agent-unified-normal.png'))
            old_session = await page.evaluate("document.querySelector('#app').__vue_app__.config.globalProperties.$pinia._s.get('assistant').sessionId")
            await new_work.click()
            await page.wait_for_function("old => document.querySelector('#app').__vue_app__.config.globalProperties.$pinia._s.get('assistant').sessionId !== old", arg=old_session)
            await page.wait_for_function("document.activeElement?.getAttribute('aria-label') === '向 Agent 发送消息'")
            assert await page.get_by_role('heading', name='开始一项工作', exact=True).is_visible()
            assert await page.get_by_role('button', name='梳理当前项目', exact=True).is_visible()
            assert await page.get_by_role('button', name='编排分析流程', exact=True).count() == 0
            assert await page.get_by_role('button', name='检查工作流', exact=True).count() == 0
            assert await page.evaluate("old => document.querySelector('#app').__vue_app__.config.globalProperties.$pinia._s.get('assistant').sessions.some(s => s.id === old)", old_session)
            await page.evaluate("""() => {
              const s = document.querySelector('#app').__vue_app__.config.globalProperties.$pinia._s.get('assistant');
              s.currentRequest = '继续核对任务安排'; s.streaming = true;
              s.timeline = [{id:'ui-live',eventType:'agent.message',detail:'正在核对本轮输入与最新任务台账。',title:'核对任务',time:new Date().toISOString(),kind:'thinking',tone:'info'}];
            }""")
            await page.locator('.assistant-live-reply').wait_for()
            assert await new_work.is_disabled()
            assert await page.get_by_role('button', name='中止执行', exact=True).is_visible()
            assert not await page.locator('#assistant-process-entries').is_visible()
            await page.get_by_role('button', name='工作过程', exact=False).click()
            assert await page.locator('#assistant-process-entries').is_visible()
            await page.get_by_role('button', name='工作过程', exact=False).click()
            await page.set_viewport_size({'width':390,'height':844})
            assert await page.evaluate('document.documentElement.scrollWidth <= innerWidth')
            header = await page.locator('.assistant-header').bounding_box()
            action = await new_work.bounding_box()
            assert action['y'] >= header['y'] and action['x'] + action['width'] <= 390
            bounds = await page.get_by_role('button', name='中止执行', exact=True).bounding_box()
            assert bounds['y'] + bounds['height'] <= 844
            await page.screenshot(path=str(ROOT / '.run/agent-unified-running-mobile.png'))
            await page.evaluate("""() => {
              const s = document.querySelector('#app').__vue_app__.config.globalProperties.$pinia._s.get('assistant');
              s.streaming = false; s.interrupted = false;
              s.plan = {status:'WAITING_CONFIRMATION',steps:[{id:'ui-step',order:0,tool:'browser.delegate',description:'授权访问 https://example.com，仅用于本次验证。',requiresConfirmation:true,status:'PENDING'}]};
            }""")
            await page.get_by_role('region', name='待确认操作').wait_for()
            await page.get_by_role('button', name='允许访问', exact=True).scroll_into_view_if_needed()
            assert await page.get_by_role('button', name='允许访问', exact=True).is_visible()
            # Do not click approvals or submit; these are visual fixtures only.
            await page.screenshot(path=str(ROOT / '.run/agent-unified-approval-mobile.png'))
            assert not errors, errors
            print(json.dumps({'result':'PASS','checks':['restored messages and composer','visible history and mode controls','removed workflow shortcuts','independent new workflow','newline and empty-send guard','streaming','collapsed progress','stop visibility','approval visibility','mobile bounds'],'browserErrors':errors}))
        finally:
            await browser.close()


asyncio.run(main())
