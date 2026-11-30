"""Mutating integration test limited to the isolated seeded project demo; never use production data."""
import asyncio,json,uuid,importlib.util
from pathlib import Path
from playwright.async_api import async_playwright,expect
ROOT=Path(__file__).resolve().parents[1];BASE='http://127.0.0.1:5174'
async def main():
 d=json.loads((ROOT/'.run/business-app-demos.json').read_text());flow=d['flows']['project'];share=flow['shareId']
 accounts=dict(l.split('=',1) for l in (ROOT/'.finflow-test-accounts').read_text().splitlines() if l and not l.startswith('#'))
 async with async_playwright() as pw:
  browser=await pw.chromium.launch();page=await browser.new_page(viewport={'width':1440,'height':1000})
  await page.request.post(BASE+'/api/auth/login',data={'username':'test1','password':accounts['test1']})
  state=await (await page.request.get(BASE+'/api/work-shares/'+share)).json()
  definition=state['fixed']['definition'];implementation=definition['implementation']
  implementation['inputGuide']='直接描述需要调整的任务。例如：把批量导入问题标为已完成，进度改为100%，其余任务保持不变。成果会同步更新Excel底稿与任务视图。'
  path=f"/api/projects/{d['projectId']}/works/{flow['sessionId']}/implementation"
  r=await page.request.put(BASE+path,data={'implementation':implementation,'expected_version':definition['version']});assert r.ok,await r.text();new=await r.json()
  r=await page.request.put(BASE+f"/api/projects/{d['projectId']}/works/{flow['sessionId']}/share",data={'definitionId':new['id'],'inputResourceId':d['inputId'],'grants':state['grants']});assert r.ok,await r.text()
  flow['definitionId']=new['id'];(ROOT/'.run/business-app-demos.json').write_text(json.dumps(d,ensure_ascii=False,indent=2))
  requests=[]
  page.on('request',lambda r: requests.append(r.post_data_json) if r.method=='POST' and r.url.endswith('/messages') else None)
  await page.goto(BASE+f'/#/work-share/{share}')
  await expect(page.locator('.input-guide')).to_contain_text('批量导入',timeout=20000)
  await page.locator('.work-application-input textarea').fill('把批量导入问题修复标为已完成，进度改为100%，其他任务和日期保持不变。')
  await page.locator('.work-application-input button[type=submit]').click()
  await expect(page.locator('.input-reply')).to_be_visible(timeout=120000)
  for _ in range(75):
   state=await (await page.request.get(BASE+'/api/work-shares/'+share)).json()
   run=state['fixed']['runs'][0]
   if run['definitionId']==new['id'] and run['status'] not in ['RUNNING','QUEUED']:break
   await asyncio.sleep(2)
  assert run['status']=='SUCCEEDED',run.get('error')
  output=next(s['output'] for s in run['stages'] if s['id']=='wbs')
  view=await (await page.request.get(BASE+f"/api/work-shares/{share}/resources/{output['resourceId']}/download?version={output['version']}" )).json()
  task=next(t for t in view['tasks'] if t['id']=='T22');assert task['status']=='已完成' and task['progress']==100,task
  assert len(view['tasks'])==7
  ledger=await (await page.request.get(BASE+f"/api/work-shares/{share}/resources/{d['ledgerId']}/spreadsheet?sheet=任务")).json()
  rows=[dict(zip(ledger['columns'],r)) for r in ledger['rows']]
  row=next(r for r in rows if r['id']=='T22');assert row['status']=='已完成' and row['progress']=='100',row
  assert row['end']=='2026-11-28'
  duplicate=await page.request.post(BASE+f'/api/work-shares/{share}/messages',data=requests[0]);assert duplicate.ok
  assert (await duplicate.json())['runId']==run['id']
  await expect(page.locator('.task-app')).to_be_visible(timeout=20000)
  await page.screenshot(path=str(ROOT/'.run/business-input-updated.png'),full_page=True)
  result={'status':'passed','runId':run['id'],'task':task,'ledgerMatches':True,'duplicateRequestSameRun':True,'visibleInputs':await page.locator('textarea:visible').count()}
  (ROOT/'.run/business-input-verification.json').write_text(json.dumps(result,ensure_ascii=False,indent=2));print(json.dumps(result,ensure_ascii=False))
  await browser.close()
asyncio.run(main())
