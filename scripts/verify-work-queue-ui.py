"""Exercise real workflow controls against isolated HTTP fixtures, never real tasks."""
import asyncio
import argparse
import json
import re
from playwright.async_api import async_playwright, expect

async def check(base):
    async with async_playwright() as pw:
        browser = await pw.chromium.launch()
        try:
            page = await browser.new_page(viewport={"width": 1000, "height": 800})
            errors, writes = [], []
            page.on("pageerror", lambda e: errors.append(str(e)))
            component = await (await page.request.get(base + "/src/components/WorkExecution.vue")).text()
            vue = re.search(r'from "([^"]*/vue.js[^\"]*)"', component).group(1)
            store = await (await page.request.get(base + "/src/stores/assistant.ts")).text()
            pinia = re.search(r'from "([^"]*pinia[^\"]*)"', store).group(1)
            def run(id, status, actor="member", **kw):
                return dict(id=id, definitionId="d", status=status, actor=actor, createdAt="2026-11-30T00:00:00Z", stages=[], snapshot={}, error="", **kw)
            running = run("active", "RUNNING", "owner")
            queued = run("queued", "QUEUED", queuePosition=2)
            fixture = dict(id="share", viewer="member", permission="RUN", outdated=False, resources=[],
                           work=dict(id="work", sessionId="session", title="订单汇总", status="RUNNING", stages=[]),
                           fixed=dict(definition=dict(id="d",version=1,verified=False,implementation=dict(title="订单汇总",steps=[])), runs=[queued, running]))
            async def route_api(route):
                path = route.request.url.split("/api", 1)[1]
                if route.request.method == "POST":
                    writes.append(path)
                    if path.endswith("/queued/cancel"):
                        fixture["fixed"]["runs"] = [running]
                    elif path.endswith("/failed/resume"):
                        assert route.request.post_data_json.get("requestId")
                        fixture["fixed"]["runs"] = [run("recovered", "QUEUED", queuePosition=1, parentRunId="failed"), failed]
                    else:
                        raise AssertionError("Unexpected action: " + path)
                    await route.fulfill(json={})
                elif path == "/work-shares/share":
                    await route.fulfill(json=fixture)
                else:
                    await route.fulfill(json=[])
            await page.route(re.compile(re.escape(base) + "/api/"), route_api)
            html = """<html><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><div id="app"></div><script type="module">
import {createApp,h,reactive} from 'VUE';import {createPinia} from 'PINIA';import Panel from '/src/components/WorkExecution.vue';
window.fixture=reactive(FIXTURE);createApp({render:()=>h(Panel,{work:fixture.work,shared:fixture,projectId:'project',resources:[],onState:(_,state)=>fixture.fixed=state})}).use(createPinia()).mount('#app');
</script></html>""".replace("VUE",vue).replace("PINIA",pinia).replace("FIXTURE",json.dumps(fixture,ensure_ascii=False))
            await page.route("**/__queue-check", lambda route: route.fulfill(body=html,content_type="text/html"))
            await page.goto(base + "/__queue-check")
            await expect(page.locator(".queue-summary summary")).to_contain_text("2")
            await page.locator(".queue-summary summary").click()
            await expect(page.get_by_role("button",name="取消本轮")).to_have_count(1)
            await page.get_by_role("button",name="取消本轮").click()
            await expect(page.locator(".queue-summary summary")).to_contain_text("1")
            failed = run("failed","FAILED",canResume=True, quality={"status":"FAILED","checks":[{"stepId":"a","type":"JSON_REQUIRED","passed":False,"message":"缺少字段 /total"}]})
            fixture["fixed"]["runs"]=[failed]
            await page.evaluate("value=>{fixture.fixed=value;fixture.work.status='FAILED'}",fixture["fixed"])
            await expect(page.locator(".quality-summary")).to_have_text("成果检查未通过")
            await page.get_by_text("查看未通过项",exact=True).click()
            await expect(page.get_by_text("缺少字段 /total",exact=True)).to_be_visible()
            await page.evaluate("fixture.permission='VIEW'")
            await expect(page.get_by_role("button",name="从未完成步骤继续")).to_have_count(0)
            await page.evaluate("fixture.permission='RUN'")
            await page.get_by_role("button",name="从未完成步骤继续").click()
            await expect(page.locator(".quality-summary")).to_contain_text("已复用原执行")
            for width in (1000,390):
                await page.set_viewport_size({"width":width,"height":800})
                assert await page.evaluate("document.documentElement.scrollWidth<=innerWidth")
            assert writes == ["/work-shares/share/runs/queued/cancel","/work-shares/share/runs/failed/resume"],writes
            assert not errors,errors
            print("PASS: queue visibility, own cancellation, viewer restrictions, quality failures, recovery, desktop/mobile")
        finally:
            await browser.close()

if __name__ == "__main__":
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url",default="http://127.0.0.1:5174")
    asyncio.run(check(parser.parse_args().base_url.rstrip("/")))
