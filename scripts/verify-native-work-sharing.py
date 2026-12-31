"""Real browser journey with separate role sessions; no mocked model or run records."""
import asyncio
import json
import sys
from pathlib import Path
from playwright.async_api import async_playwright

ROOT=Path(__file__).resolve().parents[1]
BASE='http://127.0.0.1:5174'
DEMO=json.loads((ROOT/'.run/native-work-sharing-demo.json').read_text())
ACCOUNTS=dict(line.split('=',1) for line in (ROOT/'.finflow-test-accounts').read_text().splitlines() if line and not line.startswith('#'))

async def state(page, share):
    r=await page.request.get(BASE+'/api/work-shares/'+share)
    assert r.ok, await r.text()
    return await r.json()

async def login(browser, user, share):
    context=await browser.new_context(viewport={'width':1440,'height':960})
    page=await context.new_page()
    await page.goto(BASE+'/#/work-share/'+share)
    await page.get_by_placeholder('请输入账号').fill(user)
    await page.get_by_placeholder('请输入密码').fill(ACCOUNTS[user])
    await page.get_by_role('button',name='登录',exact=True).click()
    await page.locator('.work-results').wait_for()
    return context,page

async def execute(page, key, message):
    share=DEMO['flows'][key]['shareId']
    await page.goto(BASE+'/#/work-share/'+share)
    await page.locator('.work-results').wait_for()
    initial=await state(page,share)
    prior=next((r for r in initial['fixed']['runs'] if r['inputText']==message),None)
    if prior and prior['status']=='SUCCEEDED':
        await page.locator('.work-results table').wait_for(timeout=15000)
        await page.screenshot(path=str(ROOT/'.run'/('native-'+key+'-'+initial['viewer']+'.png')))
        print(key+': reusing already verified successful demo input',flush=True);return prior
    if prior:
        assert '--retry-failed' in sys.argv and prior['status']=='FAILED' and prior['stages'][-1]['status']=='FAILED' and prior['stages'][-1]['output'] is None, 'Previous attempt exists; inspect it before explicitly retrying.'
        print(key+': explicitly retrying after inspecting the saved ledger; existing record IDs must be retained',flush=True)
    await page.get_by_role('textbox',name='向 Agent 发送消息').fill(message)
    async with page.expect_response(lambda r:'/work-shares/'+share+'/messages' in r.url and r.request.method=='POST', timeout=180000) as response:
        await page.get_by_role('button',name='发送',exact=True).click()
    submitted=await response.value
    assert submitted.ok,await submitted.text()
    turn=await submitted.json()
    assert turn['intent']=='RUN' and turn['runId'],turn
    run_id=turn['runId']
    previous=None
    for _ in range(240):
        data=await state(page,share)
        run=next(r for r in data['fixed']['runs'] if r['id']==run_id)
        signature=(run['status'],[(s['id'],s['status']) for s in run['stages']])
        if signature!=previous: print(key+': '+str(signature),flush=True);previous=signature
        if run['status'] not in ['QUEUED','RUNNING','WAITING_INPUT','CANCEL_REQUESTED']:
            assert run['status']=='SUCCEEDED',run['error']
            await page.get_by_text('本轮已完成，成果已更新。',exact=True).first.wait_for(timeout=15000)
            await page.screenshot(path=str(ROOT/'.run'/('native-'+key+'-'+data['viewer']+'.png')))
            assert run['definitionId']==DEMO['flows'][key]['definitionId']
            await page.locator('.work-results table').wait_for(timeout=15000)
            await page.screenshot(path=str(ROOT/'.run'/('native-'+key+'-'+data['viewer']+'.png')))
            return run
        await asyncio.sleep(2)
    raise AssertionError('Real model execution did not finish within 8 minutes')

async def main():
    errors=[]
    async with async_playwright() as pw:
        browser=await pw.chromium.launch()
        contexts=[]
        try:
            before=DEMO['flows']['before']['shareId']
            context,member=await login(browser,'test3',before);contexts.append(context)
            member.on('pageerror',lambda e: errors.append(str(e)))
            assert await member.get_by_role('button',name='分享工作流',exact=True).count()==0
            first=await execute(member,'before','请更新我登记的灰度回滚演练议题，没有则新增：接口联调已完成，希望会上明确上线前演练范围和回滚条件。')
            assert first['actor']=='test3'
            context,second=await login(browser,'test4',before);contexts.append(context)
            await execute(second,'before','请更新我的批量导入阻塞议题，没有则新增：现在有两个阻塞问题，回归执行到80%，希望会议上确认是否影响11月28日上线。')
            context,secretary=await login(browser,'test1',before);contexts.append(context)
            secretary.on('pageerror',lambda e: errors.append(str(e)))
            await execute(secretary,'minutes','读取11月25日例会口水稿，整理正式纪要并写回会议空间台账。保留未决事项，不替大家补充承诺。')
            await execute(secretary,'tasks','请核对最新台账与会议纪要是否一致，保留已有任务的ID和未决事项，不重复新增。接口联调已完成、回归受阻；如状态已正确则不重复改动，只输出当前任务情况。')
            context,leader=await login(browser,'test2',DEMO['flows']['tasks']['shareId']);contexts.append(context)
            leader.on('pageerror',lambda e: errors.append(str(e)))
            assert await leader.get_by_role('textbox',name='向 Agent 发送消息').is_visible()
            assert await leader.get_by_role('button',name='开始执行',exact=True).count()==0
            assert await leader.locator('.agent-composer-readonly').count()==0
            s=await state(leader,DEMO['flows']['tasks']['shareId'])
            assert s['permission']=='VIEW' and len(s['fixed']['runs'])>=1
            await leader.locator('.work-results table').wait_for()
            r=await leader.request.post(BASE+'/api/work-shares/'+s['id']+'/runs',data={'requestId':'readonly-check','text':'must not execute'})
            assert r.status==403,await r.text()
            ledger=await leader.request.get(BASE+'/api/work-shares/'+s['id']+'/resources/'+DEMO['ledgerId']+'/spreadsheet?sheet='+ '任务')
            assert ledger.ok,await ledger.text()
            content=await ledger.json();text=json.dumps(content,ensure_ascii=False)
            assert all(term in text for term in ['接口联调','完成','受阻','回滚','待明确']),text
            assert all(len(row)==len(content['columns']) for row in content['rows']), 'Cell updates must not duplicate preview columns'
            task_column=content['columns'].index('任务');status_column=content['columns'].index('状态')
            assert len({row[task_column] for row in content['rows']})==len(content['rows']), 'Repeated execution must retain existing IDs, not duplicate tasks'
            assert next(row[status_column] for row in content['rows'] if row[task_column]=='接口联调')=='完成'
            assert next(row[status_column] for row in content['rows'] if row[task_column]=='上线回归验证')=='受阻'
            minutes=await leader.request.get(BASE+'/api/work-shares/'+s['id']+'/resources/'+DEMO['ledgerId']+'/spreadsheet?sheet=会议纪要')
            assert (await minutes.json())['totalRows']==1, 'Retry must not duplicate the meeting'
            await leader.locator('.source-list').get_by_role('button',name='项目协作台账.xlsx',exact=False).click()
            await leader.locator('.spreadsheet-pager').wait_for()
            await leader.get_by_role('combobox').select_option('任务')
            await leader.locator('.inline-csv').get_by_text('接口联调',exact=True).wait_for()
            await leader.screenshot(path=str(ROOT/'.run/native-leader-table.png'))
            await leader.set_viewport_size({'width':390,'height':844})
            assert await leader.evaluate('document.documentElement.scrollWidth <= innerWidth')
            await leader.screenshot(path=str(ROOT/'.run/native-share-mobile.png'))
            # Creator manages native sharing from the original work overview, not another app.
            await secretary.goto(BASE)
            await secretary.locator('.day-home[data-testid="personal-home"]').wait_for()
            await secretary.get_by_role('button',name='我的项目',exact=True).click()
            projects=secretary.get_by_role('region',name='个人项目',exact=True)
            await projects.locator('.project-card-main').filter(has=secretary.get_by_text('客服系统上线例会 · 原生工序分享',exact=True)).click()
            await secretary.get_by_role('combobox',name='选择工作流').select_option(label='会前议题登记')
            await secretary.get_by_role('button',name='分享工作流',exact=True).click()
            await secretary.get_by_role('dialog',name='分享工作流').wait_for()
            await secretary.get_by_role('textbox',name='成员账号').nth(3).wait_for()
            assert await secretary.get_by_role('textbox',name='成员账号').count()==4
            await secretary.get_by_role('button',name='保存分享',exact=True).click()
            await secretary.get_by_text('已保存分享权限',exact=True).wait_for()
            await secretary.screenshot(path=str(ROOT/'.run/native-share-dialog.png'))
            assert not errors,errors
            summary={'result':'PASS','projectId':DEMO['projectId'],'checks':['two participant natural-language submissions','same native fixed definitions and real model runs','secretary minutes and task updates','leader read-only permissions','native Excel preview','native share settings','mobile layout'],'browserErrors':errors}
            (ROOT/'.run/native-sharing-verification.json').write_text(json.dumps(summary,ensure_ascii=False,indent=2))
            print(json.dumps(summary,ensure_ascii=False),flush=True)
        finally:
            for c in contexts:await c.close()
            await browser.close()

if __name__=='__main__':asyncio.run(main())
