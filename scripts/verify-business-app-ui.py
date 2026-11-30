"""Read-only browser verification of real seeded app and all result renderers."""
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
  page=await browser.new_page(viewport={'width':1440,'height':1000})
  errors=[];page.on('response',lambda r: print('HTTP',r.status,r.url,flush=True) if r.status>=400 else None);page.on('pageerror',lambda e:errors.append(str(e)))
  r=await page.request.post(BASE+'/api/auth/login',data={'username':'test1','password':accounts['test1']});assert r.ok
  results={}
  spreadsheet_urls=[];page.on('request',lambda r:spreadsheet_urls.append(r.url) if '/spreadsheet?' in r.url else None)
  for key in ['project','formats']:
   share=demo['flows'][key]['shareId']
   for _ in range(60):
    state=await (await page.request.get(BASE+'/api/work-shares/'+share)).json()
    run=state['fixed']['runs'][0]
    if run['status'] not in ['RUNNING','QUEUED']:break
    await asyncio.sleep(2)
   results[key]={'status':run['status'],'error':run.get('error'),'stages':[(s['title'],s['status']) for s in run.get('stages',[])]}
   print(key,results[key],flush=True)
   if run['status']!='SUCCEEDED':continue
   await page.goto(BASE+'/#/work-share/'+share)
   await expect(page.get_by_role('heading',name=state['work']['title'],exact=True)).to_be_visible(timeout=20000)
   await expect(page.locator('.work-application-input')).to_be_visible(timeout=20000)
   assert await page.locator('.work-application-input textarea:visible').count()==1
   assert await page.get_by_role('button',name='输入',exact=True).count()==0
   if key=='project':
    await page.wait_for_timeout(3000)
    await page.screenshot(path=str(ROOT/'.run/business-debug.png'),full_page=True)
    await expect(page.locator('.task-app')).to_be_visible(timeout=20000)
    await page.screenshot(path=str(ROOT/'.run/business-project-wbs.png'),full_page=True)
    await page.get_by_label('展开成果',exact=True).click()
    await expect(page.locator('.presentation-workbench .task-app')).to_be_visible()
    await page.wait_for_timeout(500)
    await page.screenshot(path=str(ROOT/'.run/business-task-expanded.png'),full_page=True)
    box=await page.locator('.presentation-workbench .presentation-view').bounding_box()
    assert box['width']<=1281,box
    await page.set_viewport_size({'width':390,'height':844})
    await expect(page.locator('.task-app')).to_be_visible()
    assert not await page.evaluate('document.documentElement.scrollWidth>innerWidth')
    await page.screenshot(path=str(ROOT/'.run/business-task-expanded-mobile.png'),full_page=True)
    await page.set_viewport_size({'width':1440,'height':1000})
    await page.goto(BASE+'/#/work-share/'+share)
    await expect(page.locator('.task-app')).to_be_visible(timeout=20000)
    await page.get_by_role('button',name='看板',exact=True).click();await expect(page.locator('.task-board')).to_be_visible()
    await page.screenshot(path=str(ROOT/'.run/business-project-board.png'),full_page=True)
    await page.get_by_role('button',name='甘特图',exact=True).click();await expect(page.locator('.business-chart canvas')).to_be_visible()
    await page.screenshot(path=str(ROOT/'.run/business-project-gantt.png'),full_page=True)
    await page.get_by_role('button',name='任务分解',exact=True).click()
    await page.get_by_label('筛选任务').fill('批量导入');await expect(page.locator('.el-table__body').get_by_text('批量导入问题修复',exact=True)).to_be_visible()
    await page.get_by_label('筛选任务').fill('')
    await page.set_viewport_size({'width':390,'height':844});await page.screenshot(path=str(ROOT/'.run/business-project-mobile.png'),full_page=True)
    results['mobileOverflow']=await page.evaluate('document.documentElement.scrollWidth>innerWidth')
    await page.set_viewport_size({'width':1440,'height':1000})
   else:
    buttons=page.locator('.business-stages button')
    await expect(buttons).to_have_count(7)
    for i in range(await buttons.count()):
     title=(await buttons.nth(i).inner_text()).replace('\n',' ')
     await buttons.nth(i).click()
     await page.wait_for_timeout(1400)
     if i in (4,5):
      await expect(page.locator('.office-editor-wrap iframe')).to_be_visible(timeout=45000)
      await expect(page.locator('.office-editor-state')).to_have_count(0,timeout=45000)
     elif i==2: await expect(page.locator('.diagram-canvas svg')).to_be_visible(timeout=15000)
     elif i==3: await expect(page.locator('.presentation-view iframe')).to_be_visible()
     elif i==6:
      history=page.get_by_label('成果历史',exact=True)
      if await history.count() and await history.locator('option').count()>2:
       old_run=json.loads((ROOT/'.run/dynamic-demo-verification.json').read_text())[0]['runId']
       await history.select_option(old_run)
      await expect(page.locator('.spreadsheet-pager .inline-csv tbody tr').first).to_be_visible(timeout=15000)
      await expect(page.locator('.result-empty')).to_have_count(0)
      results['excelInlinePreview']=True
      results['excelHistoricalPreview']=await page.locator('.result-note').filter(has_text='历史执行快照').count()>0
      if results['excelHistoricalPreview']:
       row=page.locator('.spreadsheet-pager tbody tr').filter(has_text='批量导入问题复核')
       await expect(row).to_contain_text('受阻')
       await expect(row).to_contain_text('30')
     elif i==0: await expect(page.locator('.business-chart canvas')).to_be_visible(timeout=15000)
     await page.screenshot(path=str(ROOT/f'.run/business-format-{i}.png'),full_page=True)
     results[title]=(await page.locator('.work-results').inner_text())[:700]
  results['spreadsheetRequests']=spreadsheet_urls
  assert any('version=' in u for u in spreadsheet_urls),spreadsheet_urls
  results['pageErrors']=errors
  (ROOT/'.run/business-app-ui-verification.json').write_text(json.dumps(results,ensure_ascii=False,indent=2))
  assert not errors,errors
  await browser.close()
asyncio.run(main())
