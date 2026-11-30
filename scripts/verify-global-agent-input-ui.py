"""Read-only check: application and global Agent drafts stay separate."""
import asyncio,json
from pathlib import Path
from playwright.async_api import async_playwright,expect
ROOT=Path(__file__).resolve().parents[1]
BASE='http://127.0.0.1:5174'
async def main():
 demo=json.loads((ROOT/'.run/business-app-demos.json').read_text())
 accounts=dict(line.split('=',1) for line in (ROOT/'.finflow-test-accounts').read_text().splitlines() if line and not line.startswith('#'))
 async with async_playwright() as pw:
  browser=await pw.chromium.launch()
  page=await browser.new_page(viewport={'width':1600,'height':1000})
  assert (await page.request.post(BASE+'/api/auth/login',data={'username':'test1','password':accounts['test1']})).ok
  await page.goto(BASE)
  await page.locator('.project-shell').wait_for()
  await page.evaluate("""id => {const p=document.querySelector('#app').__vue_app__.config.globalProperties.$pinia._s.get('projects');p.select(p.projects.find(x=>x.id===id))}""",demo['projectId'])
  await page.locator('.work-navigator article button').filter(has_text='业务成果展示').first.click()
  await expect(page.locator('.work-application-input textarea')).to_be_visible()
  launcher=page.get_by_title('打开 AI 助手',exact=True)
  if await launcher.is_visible():await launcher.click()
  sidebar=page.locator('.assistant-drawer textarea')
  canvas=page.locator('.work-application-input textarea')
  await expect(sidebar).to_be_visible();await expect(sidebar).to_be_enabled()
  await canvas.fill('业务输入草稿')
  await sidebar.fill('全局 Agent 草稿')
  await expect(canvas).to_have_value('业务输入草稿')
  await expect(sidebar).to_have_value('全局 Agent 草稿')
  await expect(page.locator('.assistant-drawer button[aria-label="发送"]')).to_be_enabled()
  box=await sidebar.bounding_box()
  assert box['y']+box['height']<=1000,box
  await page.screenshot(path=str(ROOT/'.run/global-agent-restored.png'),full_page=True)
  await sidebar.fill('');await canvas.fill('')
  await page.get_by_title('收起助手',exact=True).click()
  await page.get_by_title('打开 AI 助手',exact=True).click()
  await expect(sidebar).to_be_visible()
  await page.goto(BASE+'/#/work-share/'+demo['flows']['formats']['shareId'])
  await expect(page.locator('.work-application-input textarea')).to_be_visible()
  if await launcher.is_visible():await launcher.click()
  await expect(sidebar).to_be_visible()
  await expect(sidebar).to_be_enabled()
  # Controlled failure response verifies UI retention, independent of provider availability.
  async def fail_turn(route):
   await route.fulfill(status=200,content_type='application/json',body=json.dumps({'id':'ui-failure','text':'保留失败草稿','reply':'模型请求受限（429）','intent':'','status':'FAILED','runId':'','createdAt':'2026-11-26T00:00:00Z'}))
  await page.route('**/work-shares/*/messages',fail_turn)
  await canvas.fill('保留失败草稿')
  await page.locator('.work-application-input button[type=submit]').click()
  await expect(page.locator('.work-application-input [role=alert]')).to_contain_text('429')
  await expect(canvas).to_have_value('保留失败草稿')
  await expect(page.locator('.work-application-input button[type=submit]')).to_be_enabled()
  await page.unroute('**/work-shares/*/messages',fail_turn)
  print('PASS: failed input retained; global and application composers visible; drafts independent; send enabled; collapse/reopen and shared view verified')
  await browser.close()
asyncio.run(main())
