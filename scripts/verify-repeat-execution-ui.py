"""Verify explicit execute twice without editing the natural-language input."""
import asyncio,json
from pathlib import Path
from playwright.async_api import async_playwright,expect
ROOT=Path(__file__).resolve().parents[1]
BASE='http://127.0.0.1:5174'
async def main():
 demo=json.loads((ROOT/'.run/business-app-demos.json').read_text())
 share=demo['flows']['formats']['shareId']
 accounts=dict(line.split('=',1) for line in (ROOT/'.finflow-test-accounts').read_text().splitlines() if line and not line.startswith('#'))
 async with async_playwright() as pw:
  browser=await pw.chromium.launch()
  page=await browser.new_page(viewport={'width':1440,'height':1000})
  assert (await page.request.post(BASE+'/api/auth/login',data={'username':'test1','password':accounts['test1']})).ok
  async def state():return await (await page.request.get(BASE+'/api/work-shares/'+share)).json()
  before=await state();last=before['fixed']['runs'][0]['id'];runs=[]
  await page.goto(BASE+'/#/work-share/'+share)
  for _ in range(2):
   button=page.get_by_role('button',name='执行',exact=True)
   await expect(button).to_be_enabled(timeout=20000)
   async with page.expect_response(lambda r:'/runs/repeat' in r.url and r.request.method=='POST') as submitted:
    await button.click()
   response=await submitted.value
   assert response.ok,await response.text()
   run=await response.json();assert run['id']!=last
   for poll in range(120):
    current=await state();done=next(r for r in current['fixed']['runs'] if r['id']==run['id'])
    if done['status'] in ['SUCCEEDED','FAILED','CANCELED']:break
    await asyncio.sleep(1)
   assert done['status']=='SUCCEEDED',done.get('error')
   runs.append(done);last=done['id']
   await expect(button).to_be_enabled(timeout=15000)
  assert runs[0]['inputText']==runs[1]['inputText']
  assert runs[0]['snapshot']==runs[1]['snapshot']
  await page.screenshot(path=str(ROOT/'.run/repeat-execution.png'),full_page=True)
  result={'status':'passed','runs':[r['id'] for r in runs],'sameInput':True,'sameSnapshot':True}
  (ROOT/'.run/repeat-execution-verification.json').write_text(json.dumps(result,ensure_ascii=False,indent=2))
  print(json.dumps(result))
  await browser.close()
asyncio.run(main())
