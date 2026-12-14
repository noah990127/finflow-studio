"""Read-only access/navigation regression; never starts a workflow."""
import asyncio
import json
import os
import sys
from pathlib import Path

from playwright.async_api import async_playwright

ROOT = Path(__file__).resolve().parents[1]
BASE = 'http://127.0.0.1:5174/'
SHARE = '79c285f8-e70c-4d50-b667-8816709e38f8'


async def main():
    accounts = dict(line.split('=', 1) for line in (ROOT / '.finflow-test-accounts').read_text().splitlines() if line and not line.startswith('#'))
    env = dict(line.split('=', 1) for line in (ROOT / '.env').read_text().splitlines() if '=' in line and not line.startswith('#'))
    password = os.environ.get('FINFLOW_DEFAULT_PASSWORD', env.get('FINFLOW_DEFAULT_PASSWORD', 'Pr0d1234')).strip('"\'')
    async with async_playwright() as pw:
        browser = await pw.chromium.launch()
        try:
            page = await browser.new_page(viewport={'width': 1440, 'height': 960})
            denied = []
            page.on('response', lambda r: denied.append({'url': r.url, 'status': r.status}) if r.status == 403 else None)

            async def login(user, secret):
                await page.get_by_placeholder('请输入账号').fill(user)
                await page.get_by_placeholder('请输入密码').fill(secret)
                await page.get_by_role('button', name='登录', exact=True).click()
                await page.locator('.project-shell').wait_for()

            await page.goto(BASE + '#/work-share/' + SHARE)
            await login('default', password)
            await page.wait_for_function("!location.hash.includes('work-share')")
            if '--probe' in sys.argv:
                await page.wait_for_timeout(1000)
                print(json.dumps({'denied': denied, 'personalWorks': await page.locator('.workflow-picker option[value^="work:"]').count(), 'overviewVisible': await page.locator('.agent-work-overview').is_visible(), 'loadingMessage': await page.get_by_text('正在整理项目空间', exact=True).is_visible()}, ensure_ascii=False))
                return
            await page.locator('.agent-work-overview').wait_for()
            assert denied and all('/work-shares/' in r['url'] for r in denied)
            assert await page.get_by_text('无法打开该共享工作，已返回你的工作台。', exact=False).is_visible()
            await page.screenshot(path=str(ROOT / '.run/share-denied-recovery.png'))
            await page.get_by_role('button', name='退出登录', exact=True).click()
            await page.get_by_placeholder('请输入账号').wait_for()
            await page.goto(BASE + '#/work-share/' + SHARE)
            await login('test3', accounts['test3'])
            await page.locator('.work-results').wait_for()
            await page.get_by_role('button', name='退出登录', exact=True).click()
            await page.get_by_placeholder('请输入账号').wait_for()
            assert 'work-share' not in page.url
            denied.clear()
            await login('default', password)
            await page.locator('.agent-work-overview').wait_for()
            assert not denied, denied
            assert not await page.locator('.shared-selection').count()
            print(json.dumps({'result': 'PASS', 'checks': ['denied link returns to personal work', 'access remains denied', 'logout clears shared link', 'default opens without stale share requests']}))
        finally:
            await browser.close()


asyncio.run(main())
