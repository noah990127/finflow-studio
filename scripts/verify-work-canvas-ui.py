"""Exercise the real canvas components with isolated, read-only API fixtures."""
import asyncio
import json
import re
from pathlib import Path
from playwright.async_api import async_playwright, expect

ROOT = Path(__file__).resolve().parents[1]
BASE = 'http://127.0.0.1:5174'


async def main():
    async with async_playwright() as pw:
        browser = await pw.chromium.launch()
        try:
            page = await browser.new_page(viewport={'width': 1000, 'height': 900})
            errors = []
            page.on('pageerror', lambda e: errors.append(str(e)))
            source = await (await page.request.get(BASE + '/src/components/AgentWorkOverview.vue')).text()
            vue = re.search(r'from "([^"]*/vue.js[^\"]*)"', source).group(1)
            source = await (await page.request.get(BASE + '/src/stores/assistant.ts')).text()
            pinia = re.search(r'from "([^"]*pinia[^\"]*)"', source).group(1)
            resources = [dict(id=k, projectId='project', name=k+'.md', mediaType='text/markdown', resourceType='FILE', group='OUTPUT', currentVersion=2) for k in ('sources', 'report')]
            stages = [dict(id=k, title=t, status='SUCCEEDED', inputs=[], outputs=[]) for k, t in [('prepare', '整理资料'), ('write', '撰写报告'), ('finish', '归档检查')]]
            stages[0]['outputs'] = [dict(resourceId='sources', version=2, role='PRIMARY')]
            stages[1]['outputs'] = [dict(resourceId='report', version=2, role='PRIMARY')]
            stages[1]['inputs'] = [dict(resourceId='sources', version=2)]
            stages[2]['summary'] = '归档检查已完成，无新增文件。'
            work = dict(id='work', sessionId='session', title='资料整理与分析', goal='先整理资料，再撰写报告，最后检查归档。', status='SUCCEEDED', createdAt='2026-11-01T00:00:00Z', stages=stages)
            contracts = [dict(id=s['id'], title=s['title'], stepIds=[k], outcomes=[dict(stepId=k, role='PRIMARY')]) for s, k in zip(stages[:2], ('sources', 'report'))]
            contracts.append(dict(id='finish', title='归档检查', stepIds=[], outcomes=[]))
            definition = dict(id='definition', version=1, implementation=dict(steps=[dict(id=k, outputName=k+'.md') for k in ('sources', 'report')], businessStages=contracts, results=[dict(stepId=k, title=t, scope='PER_RUN') for k, t in [('sources', '整理后的资料'), ('report', '分析报告')]]))
            runs = [dict(id='run'+str(v), definitionId='definition', status='SUCCEEDED', createdAt=f'2026-11-{v+10}T00:00:00Z', businessStages=stages, stages=[dict(id=k, status='SUCCEEDED', inputs=[], output=dict(resourceId=k, version=v)) for k in ('sources', 'report')]) for v in (2, 1)]
            shared = dict(id='share', viewer='viewer', permission='RUN', project=dict(id='project', name='验证'), work=work, fixed=dict(definition=definition, runs=runs), resources=resources)

            async def api(route):
                assert route.request.method == 'GET', 'Canvas verification must not execute tasks'
                match = re.search(r'/resources/(sources|report)/native(?:\?version=(\d+))?$', route.request.url)
                if match:
                    key, version = match.group(1), int(match.group(2) or 2)
                    await route.fulfill(json=dict(content=f'# {key} version {version}\n\n对应步骤的完整内容。', name=key+'.md', version=version, format='markdown'))
                else:
                    await route.fulfill(json=[])

            await page.route(re.compile(BASE + r'/api/'), api)
            html = '''<html><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><body><div id="app"></div><script type="module">
import {createApp,h,reactive} from 'VUE'; import {createPinia} from 'PINIA';
import Panel from '/src/components/AgentWorkOverview.vue'; import '/src/style.css'; import '/src/styles/assistant.css'; import '/src/styles/foundation.css';
window.fixture=reactive(FIXTURE);
createApp({render:()=>h(Panel,{project:fixture.project,shared:fixture,resources:fixture.resources})}).use(createPinia()).mount('#app');
</script></body></html>'''.replace('VUE', vue).replace('PINIA', pinia).replace('FIXTURE', json.dumps(shared, ensure_ascii=False))
            await page.route('**/__canvas-check', lambda r: r.fulfill(body=html, content_type='text/html'))
            await page.goto(BASE + '/__canvas-check')
            nav = page.get_by_role('navigation', name='业务工序')
            await expect(nav).not_to_be_visible()
            await page.locator('.work-progress-disclosure > summary').click()
            await expect(nav.locator('button')).to_have_count(3)
            await expect(page.locator('.stage-summary')).to_contain_text('归档检查已完成')
            await nav.get_by_role('button', name=re.compile('撰写报告')).click()
            await expect(page.locator('.native-rendered')).to_contain_text('report version 2')
            await page.get_by_label('成果历史').select_option('run1')
            await expect(page.locator('.native-rendered')).to_contain_text('report version 1')
            await nav.get_by_role('button', name=re.compile('整理资料')).click()
            await expect(page.locator('.native-rendered')).to_contain_text('sources version 2')
            await expect(page.get_by_label('成果历史')).to_have_value('')
            await nav.get_by_role('button', name=re.compile('撰写报告')).click()
            await page.locator('.supporting-artifacts > summary').filter(has_text='参考资料').click()
            await expect(page.locator('.stage-input')).to_contain_text('sources.md')
            await page.locator('.supporting-artifacts > summary').filter(has_text='参考资料').click()
            await page.evaluate("fixture.fixed.runs.unshift({...fixture.fixed.runs[0],id:'running',status:'RUNNING',createdAt:'2026-11-25T00:00:00Z'})")
            await expect(page.locator('.result-progress')).to_have_text('正在处理')
            await expect(page.locator('.native-rendered')).to_contain_text('report version 2')
            await page.evaluate("fixture.fixed.runs.shift()")
            for width in (1000, 390):
                await page.set_viewport_size({'width': width, 'height': 900})
                assert await page.evaluate('document.documentElement.scrollWidth <= innerWidth')
                field = page.locator('.work-application-input textarea')
                await field.fill('11')
                await field.focus()
                assert await field.evaluate("e => getComputedStyle(e).outlineStyle === 'none' && getComputedStyle(e).boxShadow.includes('inset')")
                box = await field.bounding_box()
                send = await page.locator('.work-application-input .send-button').bounding_box()
                assert send['y'] >= box['y'] and send['y'] + send['height'] <= box['y'] + box['height']
                assert (await nav.bounding_box())['y'] < (await page.locator('.work-results').bounding_box())['y']
                await page.locator('.work-progress-disclosure > summary').click()
                await page.screenshot(path=str(ROOT / f'.run/work-panel-compact-{width}.png'))
                await page.locator('.work-progress-disclosure > summary').click()
            # Many steps and long titles scroll inside the process strip, not the page.
            await page.evaluate("""fixture.work.title = '较长的工作名称，用于检查窄屏中的标题和执行入口是否仍然清晰';
                fixture.fixed.runs[0].businessStages.push(...Array.from({length: 6}, (_, i) => ({id:'extra'+i,title:'后续业务步骤'+(i+1),status:'PENDING',inputs:[],outputs:[]})))""")
            await expect(nav.locator('button')).to_have_count(9)
            await nav.locator('button').last.click()
            await expect(nav.locator('button').last).to_have_attribute('aria-current', 'step')
            await expect(page.locator('.work-empty:visible')).to_contain_text('完成后，成果将在这里展示。')
            assert await page.evaluate('document.documentElement.scrollWidth <= innerWidth')
            assert await nav.evaluate('el => el.scrollWidth <= el.clientWidth')
            await page.locator('.work-progress-disclosure > summary').click()
            await expect(nav).not_to_be_visible()
            await page.screenshot(path=str(ROOT / '.run/work-panel-compact-mobile.png'))
            assert not errors, errors
            print('PASS: workflow above results; stage-specific files and inputs; exact history; running result retention; desktop/mobile; no task submitted')
        finally:
            await browser.close()


asyncio.run(main())
