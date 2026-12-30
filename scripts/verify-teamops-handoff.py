"""Verify one authorized WeLink instruction through the real team and personal workbenches.

Requires the packaged backend, built frontend, Java 21, Python 3.11+ and Playwright Chromium.
Runs on loopback and a disposable H2 database. No intranet credentials or external services.
"""
import argparse
import json
import os
from datetime import UTC, datetime, timedelta
from pathlib import Path
import runpy
import secrets
import tempfile
from urllib.parse import urlsplit

from playwright.sync_api import expect, sync_playwright

HERE = Path(__file__).resolve().parent
helpers = runpy.run_path(str(HERE / "verify-teamops-enterprise.py"))
Client, backend = helpers["Client"], helpers["backend"]


def button(root, name):
    return root.get_by_role("button", name=name, exact=True)


def test_auth_timeout():
    # Keep the normal 30s budget unless a slow CI worker opts in for local password hashing.
    return 1000 * max(1, min(180, int(os.environ.get("STUDIO_TEST_AUTH_SECONDS", "30"))))


def workbench(browser, origin, dist, username, password, width, errors):
    context = browser.new_context(base_url=origin, locale="zh-CN", timezone_id="Asia/Shanghai",
                                  viewport={"width": width, "height": 840}, service_workers="block")
    response = context.request.post("/api/auth/login", data=dict(username=username, password=password),
                                    timeout=test_auth_timeout())
    assert response.ok and response.json()["username"] == username

    # Serve the local production bundles at the Java origin. Only real API requests go to Java.
    def serve(route):
        url = urlsplit(route.request.url)
        if url.scheme + "://" + url.netloc != origin:
            return route.abort()
        if url.path.startswith("/api/"):
            return route.continue_()
        asset = (dist / (url.path.lstrip("/") or "index.html")).resolve()
        if asset.is_relative_to(dist) and asset.is_file():
            return route.fulfill(path=asset)
        return route.fulfill(status=404)

    context.route("**/*", serve)
    page = context.new_page()
    page.set_default_timeout(15000)
    # Playwright streams the production bundles over its own pipe before running the UI checks.
    page.set_default_navigation_timeout(1000 * max(1, min(180, int(os.environ.get("STUDIO_TEST_NAV_SECONDS", "15")))))
    page.on("pageerror", lambda error: errors.append(str(error)))
    # Vue may catch an exception in an immediate watcher and log it instead of
    # dispatching a pageerror. A later task revision can hide this first-open bug.
    page.on("console", lambda msg: errors.append("ReferenceError in the production web client")
            if msg.type == "error" and "ReferenceError" in msg.text else None)
    return page


def fits(page):
    assert page.evaluate("""() => [document.documentElement,
        ...document.querySelectorAll('.tf-drawer, .el-dialog, .meeting-list, .rule-fields, .connector-detail, .connections, .connections section, .picker')]
        .every(el => el.scrollWidth <= el.clientWidth + 1)""")


def check_chat(employee, task, tenant, project, adapter, group_id=None):
    from teamops_bridge._chat import relay

    class LocalRelay:
        def request(self, path, body=None):
            return adapter.call("/" + path, body)

    secret = "alice-private@example.org"
    fragment = "已完成 65%，待确认两处差异 " + secret
    leaked = []
    employee.on("request", lambda request: leaked.append(True) if secret in (request.post_data or "") else None)
    button(task, "从 WeLink 摘取").click()
    dialog = employee.get_by_role("dialog", name="从 WeLink 摘取")
    with employee.expect_response(lambda r: r.url.endswith("/chat-transfer") and r.request.method == "POST") as started:
        button(dialog, "接收一次机器人转交").click()
    slot = started.value.json()
    with employee.expect_response(lambda r: r.url.endswith(slot["id"] + "/close")) as closed:
        response = relay(LocalRelay(), "E2", fragment, group_id=group_id)
        assert response == {"state": "READY", "projectId": project}
        expect(dialog.get_by_label("选中的聊天内容")).to_have_value(fragment, timeout=10000)
    assert closed.value.ok
    expect(dialog).to_contain_text("群消息已关联「验收项目」")
    assert employee.request.get("/api/teamops/" + tenant + "/chat-transfer/" + slot["id"]).json()["state"] == "EXPIRED"
    button(dialog, "在本机遮盖敏感信息并预览").click()
    cleaned = dialog.get_by_label("准备填入的文字").input_value()
    assert secret not in cleaned and "[邮箱已隐藏]" in cleaned and "65%" in cleaned
    fits(employee)
    button(dialog, "填入草稿").click()
    expect(task.get_by_label("进展说明", exact=True)).to_have_value(cleaned)
    assert not leaked
    print("PASS explicit encrypted relay, browser redaction, slot removal and draft-only insertion", flush=True)
    return leaked


def bind_group(page, bridge, project):
    drawer = open_connections(page)
    button(drawer, "关联 WeLink 群").click()
    dialog = page.get_by_role("dialog", name="关联 WeLink 群")
    dialog.get_by_label("群备注").fill("预算复核小组")
    button(dialog, "生成配对码").click()
    code = dialog.get_by_label("群配对码").input_value()
    assert len(code) == 32
    assert dialog.locator("input[aria-label=群配对码]").evaluate("el => getComputedStyle(el).fontSize") == "14px"
    fits(page)
    link = bridge.call("/pair", dict(code=code, employeeId="E1", groupId="group-budget", verifiedAdmin=True))
    assert link["projectId"] == project
    button(dialog, "刷新关联").click()
    expect(button(dialog, "解除关联")).to_be_visible()
    page.keyboard.press("Escape")
    expect(dialog).not_to_be_visible()
    expect(drawer).to_contain_text("预算复核小组")
    page.keyboard.press("Escape")
    expect(drawer).not_to_be_visible()
    print("PASS project manager paired the verified group", flush=True)


def bind_calendar(page, calendar, project):
    start = datetime.now(UTC)
    event = dict(externalId="instance-1", seriesId="budget-reviews", organizerEmployeeId="E1", version=1,
                 title="预算工作会", startsAt=start.isoformat(), endsAt=(start+timedelta(hours=1)).isoformat(),
                 timeZone="Asia/Shanghai", cancelled=False)
    calendar.call("/calendar", event)
    button(page.locator(".meeting-agenda"), "关联项目").click()
    dialog = page.get_by_role("dialog", name="关联日程与项目")
    dialog.get_by_role("radio", name="整个周期").check()
    dialog.get_by_role("combobox", name="日程关联项目").click()
    page.locator("li[role=option]:visible").filter(has_text="验收项目").click()
    fits(page)
    with page.expect_response(lambda r: r.url.endswith("/calendar-binding")) as response:
        button(dialog, "确认关联").click()
    assert response.value.json()["projectId"] == project
    expect(dialog).not_to_be_visible()
    second = dict(event, externalId="instance-2", startsAt=(start+timedelta(days=7)).isoformat(),
                  endsAt=(start+timedelta(days=7, hours=1)).isoformat())
    calendar.call("/calendar", second)
    print("PASS organizer associated the recurring appointment once", flush=True)


def open_connections(page):
    button(page.get_by_role("navigation", name="团队工作台"), "项目").click()
    button(page, "项目连接").click()
    drawer = page.get_by_role("dialog", name="项目连接", exact=True)
    expect(drawer).to_contain_text("验收项目")
    return drawer


def verify_connections(page, employee, base, project):
    root = base + "/projects/" + project
    drawer = open_connections(page)
    calendar = drawer.get_by_role("region", name="我的 Outlook 日程")
    expect(calendar).to_contain_text("预算工作会")
    button(calendar, "解除关联").click()
    button(calendar, "确认解除").click()
    expect(calendar).not_to_contain_text("预算工作会")
    assert not any(e.get("projectId") for e in page.request.get(base + "/agenda").json()["upcoming"])

    page.set_viewport_size({"width": 360, "height": 840})
    button(calendar, "选择日程").click()
    picker = page.get_by_role("dialog", name="选择 Outlook 日程")
    picker.get_by_label("日程标题").fill("预算")
    button(picker, "搜索").click()
    expect(button(picker, "关联整个周期")).to_have_count(2)
    fits(page)
    button(picker, "关联整个周期").first.click()
    expect(picker).not_to_be_visible()
    expect(calendar).to_contain_text("整个周期")
    assert all(e["projectId"] == project for e in page.request.get(base + "/agenda").json()["upcoming"])

    wetask = drawer.get_by_role("region", name="WeTask 项目")
    assert employee.request.get(root + "/wetask-binding").status in (403, 404)
    for round_number in range(2):
        button(wetask, "选择 WeTask 项目").click()
        wetask.get_by_role("combobox", name="选择 WeTask 项目").click()
        page.locator("li[role=option]:visible").filter(has_text="OPS-1").click()
        fits(page)
        with page.expect_response(lambda r: r.url.endswith("/wetask-binding") and r.request.method == "POST") as saved:
            button(wetask, "确认绑定").click()
        assert saved.value.json()["source"] == "SELECTED"
        expect(wetask).to_contain_text("预算项目 · OPS-1")
        if not round_number:
            button(wetask, "解除 WeTask 绑定").click()
            button(wetask, "确认解除").click()
            expect(button(wetask, "选择 WeTask 项目")).to_be_visible()

    for label in ["会前简报", "进度变化", "项目风险"]:
        switch = drawer.get_by_role("switch", name=label, exact=True)
        expect(switch).to_have_attribute("aria-checked", "false")
        switch.click()
        expect(switch).to_have_attribute("aria-checked", "true")
    fits(page)
    assert page.request.get(root + "/subscriptions").json() == dict(brief=True, progress=True, risk=True, version=3)
    page.keyboard.press("Escape")
    expect(drawer).not_to_be_visible()
    page.set_viewport_size({"width": 1360, "height": 840})
    drawer = open_connections(page)
    expect(drawer).to_contain_text("预算项目 · OPS-1")
    expect(drawer.get_by_role("switch", name="项目风险")).to_have_attribute("aria-checked", "true")
    button(drawer, "整理会议").click()
    capture = page.get_by_role("dialog", name="整理会议", exact=True)
    expect(capture).to_contain_text("验收项目")
    page.keyboard.press("Escape")
    expect(capture).not_to_be_visible()
    fits(page)
    print("PASS mobile series search, unsubscribe/rebind, WeTask authorization, preferences and fixed project", flush=True)
    return drawer


def verify(browser, dist, port, tenant, project, passwords, tokens, on_progress=None, project_connections=False):
    origin, errors = f"http://127.0.0.1:{port}", []
    base = "/api/teamops/" + tenant
    manager = workbench(browser, origin, dist, "organizer", passwords[0], 1360, errors)
    employee = workbench(browser, origin, dist, "alice", passwords[1], 360, errors)
    manager.goto("/#/team?tenant=" + tenant)
    adapter = Client(port, "/internal/teamops/" + tenant + "/welink", tokens["welink"])
    if on_progress:
        bind_group(manager, adapter, project)
    button(manager.get_by_role("navigation", name="团队工作台"), "会议").click()
    calendar = Client(port, "/internal/teamops/" + tenant + "/outlook", tokens["outlook"])
    bind_calendar(manager, calendar, project)
    schedule = manager.request.get(base + "/agenda").json()["upcoming"]
    assert len(schedule) == 2 and all(a["projectId"] == project and a["binding"] == "SERIES" for a in schedule)
    if project_connections:
        drawer = verify_connections(manager, employee, base, project)
        button(drawer, "会后自动派单").click()
    else:
        button(manager, "会后自动派单").click()
        manager.get_by_role("combobox", name="关联项目").click()
        manager.locator("li[role=option]:visible").filter(has_text="验收项目").click()
    enabled = manager.get_by_label("启用会后自动派单")
    expect(enabled).not_to_be_checked()
    enabled.check()
    expect(manager.get_by_label("默认期限（自然日）")).to_have_value("3")
    criteria = "给出预算复核结果并说明差异"
    manager.get_by_label("默认验收标准").fill(criteria)
    fits(manager)
    button(manager, "确认启用").click()
    expect(enabled).not_to_be_visible()
    if project_connections:
        expect(drawer).to_contain_text("已启用")
        manager.keyboard.press("Escape")
        expect(drawer).not_to_be_visible()
        button(manager.get_by_role("navigation", name="团队工作台"), "会议").click()
    print("PASS host authorized automatic assignment for one project", flush=True)

    # Open the mobile personal workspace first. No reload or deep link after the event.
    with employee.expect_response(lambda r: "/api/teamops/inbox?" in r.url) as initial:
        employee.goto("/#/")
    assert initial.value.json()["total"] == 0
    inbox = button(employee.locator(".project-manager-toolbar"), "团队待办")
    expect(inbox).not_to_be_visible()
    source = dict(externalId="meeting-handoff", hostEmployeeId="E1", participantEmployeeIds=["E2"],
                  calendarId="instance-1", title="预算工作会", consent=True,
                  transcript="主持人：陈静跟进预算复核。\n同事：陈静跟进库存核对。",
                  verifiedHostLines=[1], heldAt=datetime.now(UTC).isoformat(), timeZone="Asia/Shanghai")
    result = adapter.call("/meetings", source)
    assert result["assignedCount"] == 1 and result["status"] == "DRAFT"
    assert adapter.call("/meetings", source)["replayed"]
    inbox.click()
    item = employee.locator("button.inbox-task")
    expect(item).to_have_count(1)
    expect(item).to_contain_text("预算复核")
    item.click()
    task = employee.locator(".tf-drawer:visible").filter(has=employee.locator("h2"))
    expect(task).to_contain_text(criteria)
    expect(task).not_to_contain_text("库存核对")
    fits(employee)
    assert employee.request.get(base + "/meetings").json()["total"] == 0
    print("PASS single assignment appeared in the open mobile workbench, private minutes withheld", flush=True)

    draft = button(manager, "打开 WeLink 草稿 预算工作会")
    expect(draft).to_contain_text("已派 1 项", timeout=12000)
    button(manager, "会前简报").click()
    brief = manager.get_by_role("dialog", name="会前简报")
    expect(brief).to_contain_text("陈静")
    expect(brief).to_contain_text("预算复核")
    expect(brief).not_to_contain_text("库存核对")
    fits(manager)
    manager.keyboard.press("Escape")
    expect(brief).not_to_be_visible()
    print("PASS meeting brief reflected the project task without other transcript lines", flush=True)
    if project_connections:
        soon = datetime.now(UTC) + timedelta(minutes=20)
        calendar.call("/calendar", dict(externalId="budget-follow-up", seriesId="budget-reviews",
                      organizerEmployeeId="E1", version=1, title="复核跟进", startsAt=soon.isoformat(),
                      endsAt=(soon+timedelta(hours=1)).isoformat(), timeZone="Asia/Shanghai", cancelled=False))
    draft.click()
    manager.locator(".meeting-action").get_by_role("button", name="查看任务").click()
    panel = manager.locator(".tf-drawer:visible")
    expect(panel).to_contain_text("待认领")
    button(panel, "发布到 WeTask").click()
    expect(manager.locator(".connector-detail")).to_contain_text("OPS-1")
    if project_connections:
        wetask = Client(port, "/internal/teamops/" + tenant + "/wetask", tokens["wetask"])
        binding_path = base + "/projects/" + project + "/wetask-binding"
        with manager.expect_response(lambda r: "/connectors/wetask/" in r.url and r.request.method == "POST") as sent:
            button(manager.locator(".el-dialog:visible"), "确认发布").click()
        assert sent.value.json()["state"] == "QUEUED"
        assert not manager.request.get(binding_path).json()["editable"]
        job = wetask.call("/claim", {})["job"]
        assert job["payload"]["projectKey"] == "OPS-1" and job["payload"]["ownerEmployeeId"] == "E2"
        receipt = dict(id=job["id"], lease=job["lease"], outcome="SENT", externalId="WT-budget")
        assert wetask.call("/receipt", receipt)["state"] == "SENT"
        assert not manager.request.get(binding_path).json()["editable"]
        assert wetask.call("/claim", {})["job"] is None
        print("PASS approved WeTask dispatch, receipt and protected project binding", flush=True)
    else:
        button(manager.locator(".el-dialog"), "取消").click()
    dashboard = manager.context.new_page()
    dashboard.on("pageerror", lambda error: errors.append(str(error)))
    dashboard.goto("/#/team?tenant=" + tenant)
    overall = dashboard.locator(".overall")
    expect(overall).to_contain_text("总进展 0%", timeout=12000)
    button(task, "认领任务").click()
    expect(panel).to_contain_text("进行中", timeout=12000)
    button(task, "更新进展").click()
    if on_progress:
        leaked = on_progress(employee, task, tenant, project, adapter, "group-budget")
    else:
        task.get_by_label("进展说明", exact=True).fill("已复核 65%，待确认两处差异")
    button(task, "确认更新进展").click()
    expect(panel.locator("progress")).to_have_attribute("value", "65", timeout=12000)
    expect(panel).to_contain_text("待确认两处差异")
    if on_progress:
        expect(panel).to_contain_text("[邮箱已隐藏]")
        expect(panel).not_to_contain_text("alice-private@example.org")
        assert not leaked
    expect(overall).to_contain_text("总进展 65%", timeout=12000)
    fits(dashboard)
    fits(manager)
    print("PASS manager received claim and 65% progress without refreshing", flush=True)

    if project_connections:
        link, = wetask.call("/links")["items"]
        assert link["externalId"] == "WT-budget" and link["projectKey"] == "OPS-1"
        update = dict(eventId="budget-76", externalId=link["externalId"], projectKey=link["projectKey"],
                      employeeId="E2", sourceVersion=1, version=link["version"], action="PROGRESS",
                      progress=76, note="第二轮核对完成")
        assert wetask.call("/progress", update)["outcome"] == "APPLIED"
        assert wetask.call("/progress", update)["outcome"] == "DUPLICATE"
        expect(overall).to_contain_text("总进展 76%", timeout=12000)
        expect(task).to_contain_text("第二轮核对完成", timeout=12000)
        expect(panel.locator("progress")).to_have_attribute("value", "76", timeout=12000)
        print("PASS one WeTask update reflected in both workbenches, replay ignored", flush=True)

    button(task, "更多操作").click()
    employee.get_by_role("menuitem", name="上报阻塞").click()
    task.get_by_label("遇到什么困难，需要谁协助？").fill("缺少字段映射")
    button(task, "确认上报阻塞").click()
    expect(dashboard.locator(".attention")).to_contain_text("1 项等我协调", timeout=12000)
    if project_connections:
        notices = manager.context.new_page()
        notices.on("pageerror", lambda error: errors.append(str(error)))
        notices.goto("/#/team?tenant=" + tenant)
        button(notices, "通知").click()
        item = notices.locator("button.notice")
        item.filter(has_text="会前简报可查看").click()
        summary = notices.get_by_role("dialog", name="会前简报", exact=True)
        expect(summary).to_contain_text("预算复核")
        notices.keyboard.press("Escape")
        expect(summary).not_to_be_visible()
        for label, key in [("任务有进展", "WEEK"), ("任务阻塞或逾期", "RISK")]:
            button(notices, "通知").click()
            with notices.expect_response(lambda r: "/tasks?" in r.url and "filter=" + key in r.url
                                         and "projectId=" + project in r.url) as filtered:
                item.filter(has_text=label).click()
            assert filtered.value.json()["total"] == 1
            expect(notices.get_by_role("dialog", name="通知", exact=True)).not_to_be_visible()
        notices.close()
        print("PASS automatic brief, progress and risk notifications opened the right project", flush=True)
    button(panel, "协调意见").click()
    panel.get_by_label("协调意见", exact=True).fill("请数据组提供字段映射")
    button(panel, "确认协调意见").click()
    expect(dashboard.locator(".attention")).to_contain_text("1 项已协调待反馈", timeout=12000)
    expect(task).to_contain_text("请数据组提供字段映射", timeout=12000)
    expect(task).to_contain_text("缺少字段映射")
    button(task, "解除阻塞").click()
    print("PASS dashboard requested coordination, owner saw guidance and resumed", flush=True)

    button(task, "提交验收").click()
    task.get_by_label("提交说明", exact=True).fill("预算已复核，两处差异已解释")
    task.get_by_label("无需交付物时请说明原因").fill("已在会上汇报结果")
    button(task, "确认提交验收").click()
    expect(overall).to_contain_text("总进展 100%", timeout=12000)
    expect(overall).to_contain_text("已验收 0 / 1 项")
    expect(overall.locator(".track i")).to_have_attribute("style", "width: 0%;")
    expect(button(overall, "1 项待验收")).to_be_visible()
    expect(dashboard.locator(".attention")).to_contain_text("1 项等我验收")
    button(panel, "验收通过").click()
    button(panel, "确认验收通过").click()
    expect(task).to_contain_text("已验收", timeout=12000)
    assert manager.request.get(base + "/tasks").json()["total"] == 1
    expect(overall).to_contain_text("已验收 1 / 1 项", timeout=12000)
    expect(overall.locator(".track i")).to_have_attribute("style", "width: 100%;")
    expect(button(overall, "1 项待验收")).not_to_be_visible()
    if project_connections:
        assert manager.request.get(binding_path).json()["editable"]
    assert not errors, errors
    print("PASS independent acceptance reached the employee's task", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", default="java")
    parser.add_argument("--jar", type=Path, default=helpers["DEFAULT_JAR"])
    parser.add_argument("--dist", type=Path, default=HERE.parent / "frontend" / "dist")
    parser.add_argument("--chromium", help="Optional path to a local Chromium executable")
    parser.add_argument("--chat", action="store_true", help="Also test one-shot relay, requires cryptography")
    parser.add_argument("--project-connections", action="store_true", help="Bind a permitted WeTask project in the browser")
    args = parser.parse_args()
    if not __debug__ or not args.jar.is_file() or not (args.dist / "index.html").is_file():
        parser.error("Build the backend JAR and frontend first, then run without -O")
    passwords = [secrets.token_urlsafe(32) for _ in range(2)]
    tokens = {name: secrets.token_hex(32) for name in helpers["PROVIDERS"]}
    with tempfile.TemporaryDirectory(prefix="teamops-handoff-") as tmp:
        work = Path(tmp).resolve()
        with backend(args.java, args.jar.resolve(), work, passwords[0]) as port:
            tenant, project = helpers["bootstrap"](port, *passwords)
        policy = helpers["write_policy"](work, tenant, project, tokens)
        if args.chat or args.project_connections:
            settings = json.loads(policy.read_text(encoding="utf-8"))
            organization = settings["tenants"][tenant]
            if args.chat:
                organization["chatEnabled"] = True
            if args.project_connections:
                # Run the regular notification scheduler on a shorter interval in this disposable app only.
                (work / "application.properties").write_text(
                    "finflow.teamops.scan-start-ms=1000\nfinflow.teamops.scan-ms=1000\n", encoding="utf-8")
                del organization["projects"]
                organization["wetaskProjects"] = {"OPS-1": "预算项目"}
            policy.write_text(json.dumps(settings), encoding="utf-8")
        with backend(args.java, args.jar.resolve(), work, passwords[0], policy) as port, sync_playwright() as playwright:
            browser = playwright.chromium.launch(executable_path=args.chromium)
            try:
                verify(browser, args.dist.resolve(), port, tenant, project, passwords, tokens,
                       check_chat if args.chat else None, args.project_connections)
            finally:
                browser.close()


if __name__ == "__main__":
    main()
