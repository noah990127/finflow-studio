"""Read-only shared sidebar layout checks; no Agent tasks are submitted."""
import asyncio
import json
from pathlib import Path

from playwright.async_api import async_playwright

ROOT = Path(__file__).resolve().parents[1]
URL = 'http://127.0.0.1:5174/#/work-share/79c285f8-e70c-4d50-b667-8816709e38f8'


async def main():
    accounts = dict(line.split('=', 1) for line in (ROOT / '.finflow-test-accounts').read_text().splitlines() if line and not line.startswith('#'))
    async with async_playwright() as pw:
        browser = await pw.chromium.launch()
        try:
            page = await browser.new_page(viewport={'width': 1440, 'height': 960})
            errors = []
            page.on('pageerror', lambda error: errors.append(str(error)))
            await page.goto(URL)
            await page.get_by_placeholder('请输入账号').fill('test3')
            await page.get_by_placeholder('请输入密码').fill(accounts['test3'])
            await page.get_by_role('button', name='登录', exact=True).click()
            sidebar = page.locator('.shared-selection .resource-sidebar')
            rows = sidebar.locator('.source-list > button')
            await rows.first.wait_for()
            assert await rows.count() >= 2
            assert (await rows.first.bounding_box())['height'] <= 40
            assert await sidebar.locator('.work-navigator').evaluate("el => getComputedStyle(el).borderBottomWidth") == '0px'
            await rows.first.click()
            await page.wait_for_function("document.querySelector('.source-list > button[aria-current=true]')")
            back = page.get_by_role('button', name='返回工作', exact=True)
            await back.wait_for()
            assert await page.get_by_role('button', name='返回工序', exact=True).count() == 0
            assert (await page.locator('.source-preview-topbar').bounding_box())['height'] <= 56
            await back.click()
            await page.locator('.work-results').wait_for()
            assert await back.count() == 0
            await page.locator('.work-results .native-rendered').wait_for()
            await page.screenshot(path=str(ROOT / '.run/work-canvas-live-desktop.png'))
            await rows.first.click()
            await back.wait_for()
            await sidebar.screenshot(path=str(ROOT / '.run/shared-sidebar-desktop.png'))
            await page.screenshot(path=str(ROOT / '.run/shared-sidebar-page.png'))
            # Stress only the rendered DOM, without altering saved resources.
            await rows.first.locator('strong').evaluate("el => el.textContent = 'Long filename for layout verification '.repeat(10)")
            assert await rows.first.evaluate("el => el.scrollWidth <= el.clientWidth")
            await sidebar.locator('.source-list').evaluate("el => { const row = el.firstElementChild; for (let i=0; i<40; i++) el.append(row.cloneNode(true)); }")
            assert await sidebar.locator('.source-list').evaluate("el => el.clientHeight > 150 && el.scrollHeight > el.clientHeight")
            await page.locator('.assistant-collapse-button').click()
            await page.set_viewport_size({'width': 390, 'height': 844})
            await page.get_by_role('button', name='项目导航', exact=True).click()
            await sidebar.screenshot(path=str(ROOT / '.run/shared-sidebar-mobile.png'))
            assert await page.evaluate('document.documentElement.scrollWidth <= innerWidth')
            assert await rows.first.evaluate("el => el.scrollWidth <= el.clientWidth")
            await page.get_by_role('button', name='项目导航', exact=True).click()
            title = page.locator('.source-preview-topbar strong')
            await title.evaluate("el => el.textContent = 'Long preview filename '.repeat(20)")
            assert await page.locator('.source-preview-topbar').evaluate("el => el.scrollWidth <= el.clientWidth")
            assert await page.locator('.source-preview-topbar').evaluate("el => el.getBoundingClientRect().right <= innerWidth")
            await page.screenshot(path=str(ROOT / '.run/shared-source-mobile.png'))
            await back.click()
            await page.locator('.work-results').wait_for()
            await page.locator('.work-results .native-rendered').wait_for()
            await page.screenshot(path=str(ROOT / '.run/work-canvas-live-mobile.png'))
            assert not errors, errors
            print(json.dumps({'result': 'PASS', 'checks': ['compact rows', 'single divider', 'selection', 'long names', 'scrolling', 'mobile'], 'browserErrors': errors}))
        finally:
            await browser.close()


asyncio.run(main())
