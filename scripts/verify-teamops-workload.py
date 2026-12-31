"""Verify manager and staff workflows in the production Vue app against real Java + H2.

Only disposable local users, no enterprise tools or outbound sends. Requires a Java 21
JAR, a built frontend, Python 3.11+ and Playwright Chromium. Optionally capture
the non-sensitive synthetic screens with --screenshots.
"""
import argparse
from datetime import UTC, datetime, timedelta
from pathlib import Path
import runpy
import secrets
import tempfile

from playwright.sync_api import expect, sync_playwright

web = runpy.run_path(str(Path(__file__).resolve().with_name("verify-teamops-handoff.py")))
helper, button = web["helpers"], web["button"]
approved = helper["approved"]


def close(page, dialog):
    page.keyboard.press("Escape")
    expect(dialog).not_to_be_visible()


def fit(page, panel, shots, label):
    web["fits"](page)
    bounds = panel.evaluate("""el => {
        const r = el.getBoundingClientRect();
        return [r.left, r.right, innerWidth, el.clientWidth, el.scrollWidth,
            parseFloat(getComputedStyle(el.querySelector('h2, h3')).fontSize)];
    }""")
    left, right, width, box, content, heading = bounds
    assert left >= -1 and right <= width + 1 and content <= box + 1 and heading >= 16, bounds
    if shots:
        panel.screenshot(path=shots / (label + ".png"), animations="disabled")


def capture_method(admin, member, lead, staff, api, project, shots):
    task = admin.call(api + "/tasks", approved(title="结算数据核对流程", projectId=project, owner="alice",
        reviewer="organizer", dueAt=(datetime.now(UTC) + timedelta(days=4)).isoformat(), criteria="按地区核对合计"))["task"]
    path = api + "/tasks/" + task["id"] + "/actions"
    task = member.call(path, approved(action="CLAIM", version=task["version"]))["task"]
    task = member.call(path, approved(action="SUBMIT", note="分地区汇总；检查异常清单；请勿公开 https://secret.invalid",
        noEvidenceReason="现场核验", version=task["version"]))["task"]
    queue = lead.locator("section.today")
    expect(button(queue,"等我验收 1")).to_be_visible()
    expect(lead.locator("section.workload")).to_have_count(0)
    admin.call(path, approved(action="ACCEPT", version=task["version"]))
    button(staff,"从本周验收整理经验").click()
    library = staff.get_by_role("region",name="项目方法库")
    expect(library.get_by_label("验收时间")).to_have_value("true")
    button(library,"整理经验").click()
    button(library,"提取到空白步骤").click()
    library.get_by_label("方法名称",exact=True).fill("回款差异")
    expect(library.get_by_label("操作步骤",exact=True)).to_have_value("分地区汇总\n检查异常清单")
    expect(button(library,"申请发布")).to_be_disabled()
    library.get_by_role("checkbox",name="我已移除敏感信息").check()
    with staff.expect_response(lambda r: r.request.method=="POST" and r.url.endswith("/playbooks")) as requested:
        button(library,"申请发布").click()
    proposal = requested.value.json()
    assert proposal["state"] == "PENDING" and "secret.invalid" not in str(proposal)
    assert not member.call(api + "/playbooks")["items"]
    button(queue,"方法待审核 1").click()
    review = lead.get_by_role("region",name="项目方法库")
    expect(review.locator("article.method")).to_contain_text("检查异常清单")
    fit(lead,review,shots,"method-review")
    button(review,"审核发布").click()
    assert not member.call(api + "/playbooks")["items"]
    with lead.expect_response(lambda r: r.request.method=="POST" and r.url.endswith("/playbooks/"+proposal["id"]+"/actions")) as published:
        button(lead,"确认发布").click()
    assert published.value.json()["state"] == "PUBLISHED"
    assert member.call(api + "/playbooks")["items"][0]["id"] == proposal["id"]
    button(lead.get_by_role("navigation",name="团队工作台"),"今日").click()
    expect(queue).to_be_visible()
    expect(button(queue,"方法待审核 1")).to_have_count(0)
    print("PASS approved source, employee extraction, pending visibility, explicit review and publication",flush=True)


def concurrent_canvas(lead, team, report, canvas, made, document_route, original, heading, shots, errors):
    second = lead.context.new_page()
    second.set_default_timeout(40000)
    second.set_default_navigation_timeout(120000)
    second.on("pageerror", lambda error: errors.append(str(error)))
    second.goto(team)
    prompt = second.get_by_label("查询团队进展",exact=True)
    prompt.fill("生成周报")
    prompt.press("Enter")
    # Reports contain an as-of timestamp. Open the exact same frozen snapshot
    # in both tabs, forwarding the original POST body to the real Java API.
    # No response is intercepted, and all reads, writes and retries use the UI.
    second.route(made.url, lambda route: route.continue_(post_data=made.request.post_data), times=1)
    with second.expect_response(lambda r:r.url == made.url) as duplicate:
        button(second.locator(".work-report"), "编辑副本").click()
    assert duplicate.value.ok and duplicate.value.json()["resourceId"] == made.json()["resourceId"]
    other = second.get_by_role("dialog", name="成果画布", exact=True)
    other_source = other.get_by_label("Markdown 原文", exact=True)
    source = canvas.get_by_label("Markdown 原文", exact=True)
    expect(other_source).to_have_value(original)
    local = original.replace(heading,"本地标题",1) + "\n本地补充 · 联系财务\n"
    remote = original.replace(heading,"项目标题",1)
    source.fill(local)
    # A failed reload (after confirming discard) must not clear the cache.
    key="finflow:document:deliverables:"+made.json()["resourceId"]
    cached=lead.evaluate("key=>sessionStorage.getItem(key)",key)
    assert cached
    lead.route("**"+document_route,lambda route:route.abort(),times=1)
    lead.once("dialog",lambda d:d.accept())
    button(canvas,"重新载入最新版本").click()
    expect(canvas).to_contain_text("网络连接暂时中断")
    expect(source).to_have_value(local)
    assert lead.evaluate("key=>sessionStorage.getItem(key)",key)==cached
    # Exhaust real per-tab storage in the disposable test browser only.
    try:
        assert lead.evaluate("""() => {
            try {
                for(let i=0;i<256;i++) sessionStorage.setItem("quota-test-"+i,"x".repeat(32768));
            } catch (e) { return e.name==="QuotaExceededError" }
            return false;
        }""")
        source.fill(local+"另存附件"*9000)
        expect(canvas).to_contain_text("草稿未暂存")
        expect(canvas).not_to_contain_text("草稿暂存于本标签页")
        assert lead.evaluate("key=>sessionStorage.getItem(key)",key)==cached
        with lead.expect_download() as manual:
            button(canvas,"下载草稿").click()
        assert manual.value.path().read_text(encoding="utf-8")==local+"另存附件"*9000
    finally:
        lead.evaluate("() => { for(let i=0;i<256;i++) sessionStorage.removeItem('quota-test-'+i) }")
    source.fill(local)
    expect(canvas).to_contain_text("草稿暂存于本标签页")
    print("PASS failed reload kept the session draft, quota warning and manual recovery",flush=True)
    other_source.fill(remote)
    button(other,"保存文档").click()
    expect(other).to_contain_text("第 4 版 · 已保存")
    lead.set_viewport_size({"width":360,"height":840})
    with lead.expect_response(lambda r:r.request.method=="PUT" and r.url.endswith(document_route)) as stale:
        button(canvas,"保存文档").click()
    assert stale.value.request.post_data_json["expectedVersion"] == 3 and not stale.value.ok
    comparison=canvas.get_by_role("region",name="文档版本对照")
    expect(comparison).to_contain_text("还有 1 处待选择")
    expect(button(canvas,"保存文档")).to_be_disabled()
    expect(button(comparison,"生成合并草稿")).to_be_disabled()
    expect(comparison.locator("h3")).to_be_focused()
    fit(lead,canvas,shots,"weekly-conflict-mobile")
    assert comparison.evaluate("""el=>[el,...el.querySelectorAll('fieldset,.pair,footer')]
        .every(x=>x.scrollWidth<=x.clientWidth+1)""")
    button(comparison,"返回本地草稿").click()
    expect(source).to_have_value(local)
    source.press("Control+s")
    expect(button(canvas,"保存文档")).to_be_disabled()
    assert lead.request.get(document_route).json()["content"] == remote

    # Reopen the *same* v3 draft against v4. Even when the report refreshes,
    # continuing the draft must never send a new copy or reuse a newer snapshot.
    lead.once("dialog",lambda d:d.accept())
    button(canvas,"关闭画布").click()
    expect(canvas).not_to_be_visible()
    assert lead.evaluate("key=>sessionStorage.getItem(key)",key)==cached
    copies=[]
    def track_copy(request):
        if request.method=="POST" and request.url==made.url:
            copies.append(request.url)
    lead.on("request",track_copy)
    try:
        with lead.expect_response(lambda r:r.request.method=="GET" and r.url.endswith(document_route)) as reopened:
            button(lead,"继续上次草稿").click()
        assert reopened.value.ok, reopened.value.status
        restored=reopened.value.json()
        assert restored["id"]==made.json()["resourceId"] and restored["version"]==4 and restored["content"]==remote
        expect(comparison).to_contain_text("还有 1 处待选择")
        assert not copies, "Resuming a private draft must not create a new copy"
    except Exception:
        if shots:
            lead.screenshot(path=shots/"weekly-reopen-failure.png")
        raise
    finally:
        lead.remove_listener("request",track_copy)
    comparison.get_by_role("radio", name="保留服务器段落").check()
    expect(comparison.get_by_label("合并预览全文")).to_contain_text("本地补充")
    button(comparison,"生成合并草稿").click()
    expect(source).to_have_value(remote+"\n本地补充 · 联系财务\n")
    with lead.expect_download() as backup:
        button(canvas,"下载合并前的本地稿").click()
    assert backup.value.path().read_text(encoding="utf-8") == local
    assert lead.request.get(document_route).json()["version"] == 4

    # A third update can arrive after comparing. Require another merge.
    newer = remote.replace("项目标题","再次修正标题",1)
    other_source.fill(newer)
    button(other,"保存文档").click()
    expect(other).to_contain_text("第 5 版 · 已保存")
    button(canvas,"保存文档").click()
    expect(comparison).to_contain_text("没有冲突段落")
    result = newer+"\n本地补充 · 联系财务\n"
    button(comparison,"生成合并草稿").click()
    expect(source).to_have_value(result)
    button(canvas,"保存文档").click()
    expect(canvas).to_contain_text("第 6 版 · 已保存")
    assert lead.request.get(document_route).json()["content"] == result
    assert lead.request.get(document_route+"?requestedVersion=4").json()["content"] == remote
    second.close()
    print("PASS two tabs: rejected stale PUT, explicit choice, restored draft, backup, second race and merged v6",flush=True)


def verify(browser, port, passwords, args):
    tenant, project = helper["bootstrap"](port, *passwords, auth_timeout=120)
    admin = helper["Client"](port, auth_timeout=120).login("organizer", passwords[0])
    member = helper["Client"](port, auth_timeout=120).login("alice", passwords[1])
    api, origin = "/api/teamops/" + tenant, f"http://127.0.0.1:{port}"
    team = "/#/team?tenant=" + tenant
    title = "数据交付评审 · 按区域核对回款差异和异常名单"
    created = admin.call(api + "/tasks", approved(title=title, unitId="", projectId=project, owner="alice",
        reviewer="organizer", dueAt=(datetime.now(UTC) + timedelta(days=1)).isoformat(), criteria="回款明细已复核"))["task"]
    path = api + "/tasks/" + created["id"]
    claimed = member.call(path + "/actions", approved(action="CLAIM", version=created["version"]))["task"]
    work = member.call(path + "/actions", approved(action="PROGRESS", version=claimed["version"],
        note="已完成三地核验，华南数据待确认", progress=68))["task"]
    member.call(api + "/workload", expect=403)
    assert admin.call(api + "/workload")["summary"]["open"] == 1
    errors = []
    lead, staff = [web["workbench"](browser, origin, args.dist.resolve(), name, secret, width, errors)
                   for name, secret, width in zip(("organizer","alice"), passwords, (1340,360))]
    for view in (lead, staff):
        view.set_default_timeout(40000)
        view.set_default_navigation_timeout(120000)
    lead.goto(team)
    panel = lead.locator("section.workload")
    jump = lead.get_by_test_id("today-workload-link")
    expect(jump).to_be_visible()
    expect(panel).to_have_count(0)
    jump.click()
    expect(panel).to_contain_text(title)
    expect(panel).to_contain_text("68%")
    expect(panel).to_contain_text("未见在手任务")
    scope = panel.get_by_label("分工统计范围")
    scope.focus()
    expect(scope).to_be_focused()
    lead.keyboard.press("Tab")
    expect(button(panel,"团队周报")).to_be_focused()
    fit(lead,panel,args.screenshots,"manager")
    scope.select_option("p:"+project)
    with lead.expect_request(lambda r: r.url.endswith("/brief") and r.method=="POST") as scoped:
        button(panel,"项目周报").click()
    assert scoped.value.post_data_json["projectId"] == project
    expect(lead.locator(".work-report .scope")).to_contain_text("验收项目")
    button(lead,"关闭回答").click()
    button(lead.locator(".listing"),"重置").click()
    person = panel.locator("button.person").filter(has_text="陈静")
    person.click()
    expect(person).to_have_attribute("aria-pressed","true")
    expect(button(panel,"安排新任务")).to_be_visible()
    lead.set_viewport_size({"width":360,"height":840})
    fit(lead,panel,args.screenshots,"manager-mobile")
    button(panel,"安排新任务").click()
    form = lead.get_by_role("dialog",name="安排任务",exact=True)
    expect(form).to_contain_text("陈静")
    expect(form).to_contain_text("验收项目")
    close(lead,form)
    lead.set_viewport_size({"width":1340,"height":930})
    prompt = lead.get_by_label("查询团队进展",exact=True)
    prompt.fill("谁有空接手？")
    prompt.press("Enter")
    expect(lead.get_by_role("heading",level=1,name="团队分工",exact=True)).to_be_visible()
    expect(panel.get_by_label("成员排序")).to_have_value("less")
    expect(panel.locator("button.person").first).to_contain_text("未见在手任务")
    print("PASS management scope, private staff boundary, roster, named assignment, mobile and chat",flush=True)

    person.click()
    expect(person).to_have_attribute("aria-pressed","true")
    button(panel,"催办").click()
    detail = lead.get_by_role("dialog",name="任务详情",exact=True)
    ask = detail.get_by_label("催办说明",exact=True)
    expect(ask).to_be_visible()
    assert admin.call(path)["task"]["version"] == work["version"]
    ask.fill("请反馈华南数据差异，需要协调哪些资源？")
    button(detail,"确认催办").click()
    expect(detail).to_contain_text("催办已写入负责人工作台，尚未确认已读")
    after = admin.call(path)
    assert after["task"]["progress"] == 68 and after["task"]["updatedAt"] == work["updatedAt"]
    assert sum(a["action"]=="REMIND" for a in after["history"]) == 1
    close(lead,detail)
    staff.goto(team)
    expect(staff.locator("main.frame h1")).to_have_text("团队任务")
    expect(staff.locator("section.today, section.workload")).to_have_count(0)
    expect(button(staff, "与我相关")).to_have_attribute("aria-pressed", "false")
    button(staff,"反馈困难 · "+title).click()
    editor = staff.get_by_role("dialog",name="任务详情",exact=True)
    expect(editor).to_contain_text("确认后任务将标为阻塞")
    editor.get_by_label("遇到什么困难，需要谁协助？").fill("华南分区缺少财务复核人，请协调同事")
    button(editor,"确认上报阻塞").click()
    expect(editor).to_contain_text("已阻塞 · 已保存")
    close(staff,editor)
    expect(panel).to_contain_text("华南分区缺少财务复核人")
    # Return from the dedicated roster to the daily coordination queue.
    button(lead.get_by_role("navigation",name="团队工作台"),"今日").click()
    expect(lead.locator("section.today")).to_be_visible()
    expect(panel).to_have_count(0)
    today = lead.locator("section.today")
    button(today,"等我协调 1").click()
    expect(lead.get_by_label("按任务状态筛选")).to_have_value("PRIORITY")
    expect(lead.locator("button.task")).to_contain_text(title)
    expect(lead.get_by_label("按任务状态筛选")).to_be_focused()
    expect(jump).to_be_visible()
    lead.set_viewport_size({"width":360,"height":840})
    fit(lead,today,args.screenshots,"today-mobile")
    lead.set_viewport_size({"width":1340,"height":930})
    current = admin.call(path)["task"]
    assert current["status"] == "BLOCKED" and "GUIDANCE" in current["actions"]
    # Let the responsive layout settle after returning from the mobile check.
    lead.evaluate("() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(() => resolve())))")
    respond = lead.locator(".listing .task-row").filter(has_text=title).get_by_role("button", name="回复求助")
    expect(respond).to_be_enabled()
    respond.focus()
    expect(respond).to_be_focused()
    respond.press("Enter")
    try:
        expect(detail).to_be_visible()
        expect(detail).to_contain_text("已阻塞")
        detail.get_by_label("协调意见",exact=True).fill("已协调财务同事，下午三点共同核对原表。")
    except Exception:
        if args.screenshots:
            lead.screenshot(path=args.screenshots/"guidance-failure.png")
        print("Could not open the authorized guidance form", detail.count(), errors, flush=True)
        raise
    button(detail,"确认协调意见").click()
    expect(detail).to_contain_text("协调意见已写入负责人工作台，尚未确认已读")
    close(lead,detail)
    assert admin.call(api + "/workload")["summary"]["feedback"] == 0
    latest = member.call(path)
    assert latest["task"]["status"] == "BLOCKED"
    assert any(h["action"]=="GUIDANCE" and "共同核对" in h["note"] for h in latest["history"])
    jump.click()
    expect(panel).to_contain_text(title)
    member.call(path + "/actions", approved(action="RESUME",version=latest["task"]["version"]))
    expect(panel.locator(".metrics [data-kind=NEEDS_HELP] strong")).to_have_text("0")
    expect(panel).to_contain_text("已解除阻塞，继续执行。")
    expect(panel).not_to_contain_text("华南分区缺少财务复核人")
    print("PASS manual reminder confirmation, staff issue, live update, guidance and owner-only recovery",flush=True)
    button(lead.get_by_role("navigation",name="团队工作台"),"今日").click()
    expect(lead.locator("section.today")).to_be_visible()
    capture_method(admin,member,lead,staff,api,project,args.screenshots)
    # Reuse the approved guide on an assignment which existed before publication.
    # The employee receives the current method without creating another task.
    previous=member.call(path)["task"]
    staff.goto("about:blank")
    staff.goto(team+"&task="+created["id"])
    summary=editor.locator(".guide > summary")
    expect(summary).to_contain_text("回款差异")
    summary.focus()
    summary.press("Enter")
    guide=editor.get_by_role("region",name="项目方法核对清单")
    expect(guide).to_contain_text("按地区核对合计")
    expect(guide).not_to_contain_text("secret.invalid")
    check=guide.get_by_role("checkbox",name="检查异常清单")
    # Expanding a guide can recheck its published version. A disabled input
    # cannot receive a keyboard event while that permission check is pending.
    expect(guide).to_have_attribute("aria-busy","false")
    expect(check).to_be_enabled()
    check.focus()
    expect(check).to_be_focused()
    check.press("Space")
    expect(check).to_be_checked()
    web["fits"](staff)
    assert guide.evaluate("el=>el.scrollWidth<=el.clientWidth+1 && parseFloat(getComputedStyle(el.querySelector('.step')).fontSize)>=14")
    if args.screenshots:
        guide.screenshot(path=args.screenshots/"task-method-narrow.png", animations="disabled")
    assert staff.evaluate("""()=>Object.keys(sessionStorage)
        .filter(k=>k.startsWith('finflow:method-checks:')).every(k=>sessionStorage.getItem(k)==='[1]')""")
    staff.reload()
    expect(summary).to_contain_text("已勾 1/")
    summary.click()
    expect(check).to_be_checked()
    button(guide,"清空勾选").click()
    expect(check).not_to_be_checked()
    after=member.call(path)["task"]
    assert (previous["progress"],previous["version"])==(after["progress"],after["version"])
    close(staff,editor)
    print("PASS approved method matched an existing task, keyboard, mobile, private checks, reload and clear",flush=True)
    prompt.fill("生成周报")
    prompt.press("Enter")
    report = lead.locator(".work-report")
    expect(report).to_contain_text("周报")
    expect(report).to_contain_text(title)
    expect(report).to_contain_text("已解除阻塞，继续执行。")
    expect(report).not_to_contain_text("华南分区缺少财务复核人")
    fit(lead,report,args.screenshots,"weekly")
    lead.set_viewport_size({"width":360,"height":840})
    fit(lead,report,args.screenshots,"weekly-mobile")
    with lead.expect_download() as download:
        button(report,"下载简报").click()
    html = download.value.path().read_text(encoding="utf-8")
    assert title in html and created["id"] in html and "<script" not in html.lower()
    assert "华南分区缺少财务复核人" not in html and "已解除阻塞，继续执行。" in html
    # Work on the real persisted personal copy, never on the source team task.
    baseline = admin.call(path)["task"]["version"]
    copy_route = "/api/assistant/canvases/personal-copy"
    with lead.expect_response(lambda r: r.request.method=="POST" and r.url.endswith(copy_route)) as made:
        button(report,"编辑副本").click()
    assert made.value.ok, made.value.status
    resource = made.value.json()["resourceId"]
    payload = made.value.request.post_data_json
    assert payload["kind"] == "REPORT_COPY" and payload["tenant"] == tenant
    assert title in payload["content"] and created["id"] in payload["content"]
    document_route = "/api/native-documents/deliverables/" + resource
    assert staff.request.get(document_route).status in {400,403,404}
    canvas = lead.get_by_role("dialog",name="成果画布",exact=True)
    expect(canvas).to_contain_text("私人副本")
    source = canvas.get_by_label("Markdown 原文",exact=True)
    original = payload["content"]
    expect(source).to_have_value(original)
    expect(button(canvas,"保存文档")).to_be_disabled()
    source.focus()
    source.evaluate("""el => {
        const i=el.value.indexOf('已解除阻塞');
        if (i<0) throw Error('Missing updated task note');
        el.setSelectionRange(i,i+'已解除阻塞'.length);
    }""")
    for action in ("改专业点","扩写","核对数据"):
        expect(button(canvas,action)).to_be_enabled()
    expect(canvas).to_contain_text("将选中 5 字发给工作台模型")
    expect(source).to_have_value(original)
    fit(lead,canvas,args.screenshots,"weekly-edit-mobile")
    # Inject an intentionally wrong suggestion on this one isolated request.
    # This tests the shipped editor controls, not the quality of a live model.
    suggestion_url = origin + "/api/assistant/canvases/" + resource + "/suggest"
    lead.route(suggestion_url, lambda r: r.fulfill(json={"text":"已解除 3 处阻塞"}), times=1)
    with lead.expect_request(suggestion_url) as asked:
        button(canvas,"改专业点").click()
    assert asked.value.post_data_json["text"] == "已解除阻塞"
    suggested = canvas.get_by_role("region", name="AI 建议")
    expect(suggested).to_contain_text("数字有变化")
    accept = button(suggested,"替换选区")
    confirm = suggested.get_by_role("checkbox", name="我已核对数字变化")
    expect(confirm).not_to_be_checked()
    expect(accept).to_be_disabled()
    confirm.check()
    expect(accept).to_be_enabled()
    confirm.uncheck()
    expect(accept).to_be_disabled()
    button(suggested,"保留原文").click()
    expect(source).to_have_value(original)
    expect(button(canvas,"保存文档")).to_be_disabled()
    print("PASS injected wrong figure: confirmation required, revocable and original retained",flush=True)
    button(canvas,"取消选区").click()
    lead.set_viewport_size({"width":1340,"height":930})
    heading = canvas.locator(".native-rendered h1").first
    old_heading = heading.inner_text()
    heading.dblclick()
    expect(heading).to_have_attribute("contenteditable","plaintext-only")
    heading.fill("交付周报 · 待负责人核对")
    heading.press("Enter")
    revised = original.replace(old_heading,"交付周报 · 待负责人核对",1)
    expect(source).to_have_value(revised)
    button(canvas,"保存文档").click()
    expect(canvas).to_contain_text("第 2 版 · 已保存")
    repeated = lead.request.post(copy_route,data=payload)
    assert repeated.ok and repeated.json()["resourceId"] == resource
    assert lead.request.get(document_route).json()["content"] == revised
    button(canvas,"原文与版本").click()
    expect(canvas.get_by_label("查看版本",exact=True)).to_have_value("1")
    expect(button(canvas,"恢复到草稿")).to_be_enabled()
    fit(lead,canvas,args.screenshots,"weekly-history")
    button(canvas,"恢复到草稿").click()
    expect(source).to_have_value(original)
    assert lead.request.get(document_route).json()["version"] == 2
    button(canvas,"保存文档").click()
    expect(canvas).to_contain_text("第 3 版 · 已保存")
    assert lead.request.get(document_route+"?requestedVersion=2").json()["content"] == revised
    concurrent_canvas(lead, team, report, canvas, made.value, document_route, original, old_heading, args.screenshots, errors)
    button(canvas,"关闭画布").click()
    expect(canvas).not_to_be_visible()
    assert admin.call(path)["task"]["version"] == baseline
    expect(report).not_to_contain_text("交付周报 · 待负责人核对")
    lead.set_viewport_size({"width":360,"height":840})
    print("PASS private report canvas, mobile selection, direct edits, idempotent save, recovery and task isolation",flush=True)
    report.get_by_title("核对原任务 · "+title,exact=True).first.click()
    expect(detail).to_contain_text(title)
    web["fits"](lead)
    assert not errors,errors
    print("PASS weekly report in chat, source navigation, printable HTML and 360px layout",flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar",type=Path,default=helper["DEFAULT_JAR"])
    parser.add_argument("--java",default="java")
    parser.add_argument("--dist",type=Path,default=Path(__file__).resolve().parents[1]/"frontend/dist")
    parser.add_argument("--chromium")
    parser.add_argument("--screenshots",type=Path)
    args = parser.parse_args()
    if not __debug__ or not args.jar.is_file() or not (args.dist / "index.html").is_file():
        parser.error("Build the backend and web client and run without -O")
    if args.screenshots:
        args.screenshots.mkdir(parents=True,exist_ok=True)
    passwords = [secrets.token_urlsafe(32) for _ in range(2)]
    expect.set_options(timeout=40000)
    with tempfile.TemporaryDirectory(prefix="teamops-load-") as root:
        with helper["backend"](args.java,args.jar.resolve(),Path(root),passwords[0]) as port,sync_playwright() as pw:
            with pw.chromium.launch(executable_path=args.chromium) as browser:
                verify(browser,port,passwords,args)


if __name__ == "__main__":
    main()
