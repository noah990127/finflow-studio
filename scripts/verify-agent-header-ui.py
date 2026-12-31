"""Read-only Agent header layout regression; never submits work or calls a model."""
import asyncio
import json
from pathlib import Path

from playwright.async_api import async_playwright

ROOT = Path(__file__).resolve().parents[1]
BASE = 'http://127.0.0.1:5174/'
SHARE = '168099bb-7217-45a8-8d51-507c6d2e1a74'


async def main():
    accounts = dict(line.split('=', 1) for line in (ROOT / '.finflow-test-accounts').read_text().splitlines() if line and not line.startswith('#'))
    results = []
    async with async_playwright() as pw:
        browser = await pw.chromium.launch()
        page = await browser.new_page(viewport={'width': 1440, 'height': 960})
        errors = []
        page.on('pageerror', lambda error: errors.append(str(error)))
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
            for shared in (False, True):
                if shared:
                    await page.goto(BASE + '#/work-share/' + SHARE)
                    await page.locator('.assistant-header-shared').wait_for(state='attached')
                await page.wait_for_function("document.querySelector('#app').__vue_app__.config.globalProperties.$pinia._s.has('assistant')")
                await page.evaluate("document.querySelector('#app').__vue_app__.config.globalProperties.$pinia._s.get('assistant').open = true")
                header = page.locator('.assistant-header')
                await header.wait_for()
                for width in (1440, 390):
                    await page.set_viewport_size({'width': width, 'height': 960 if width == 1440 else 844})
                    bounds = await header.bounding_box()
                    close = await page.locator('.assistant-collapse-button').bounding_box()
                    assert 10 <= bounds['x'] + bounds['width'] - close['x'] - close['width'] <= 20
                    assert await page.locator('.assistant-control-row').count() == (0 if shared else 1)
                    assert await page.get_by_role('button', name='网站授权与审计').count() == (0 if shared else 1)
                    assert bounds['height'] <= (76 if shared else 120), bounds
                    assert await page.evaluate('document.documentElement.scrollWidth <= innerWidth')
                    mode = 'shared' if shared else 'normal'
                    await page.screenshot(path=str(ROOT / f'.run/agent-header-{mode}-{width}.png'))
                    results.append({'mode': mode, 'width': width, 'headerHeight': bounds['height']})
                # Long names must truncate without moving the collapse control.
                await header.locator('.assistant-context-label').evaluate("el => el.textContent = '长标题回归验证'.repeat(30)")
                label = await header.locator('.assistant-context-label').bounding_box()
                close = await page.locator('.assistant-collapse-button').bounding_box()
                assert label['x'] + label['width'] <= close['x']
            assert not errors, errors
            print(json.dumps({'result': 'PASS', 'layouts': results, 'browserErrors': errors}))
        finally:
            await browser.close()


asyncio.run(main())
