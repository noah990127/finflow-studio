"""Exercise workbench shortcuts and hand off decisions without leaving personal work.

Uses the real packaged JAR, an isolated H2 database and built Vue application.
Requires Python 3.11+, Playwright, Chromium and JDK 21. No third-party accounts.
"""
import argparse
from datetime import UTC, datetime, timedelta
from pathlib import Path
import runpy
import secrets
import tempfile
import time

from playwright.sync_api import expect, sync_playwright

HERE = Path(__file__).resolve().parent
checks = runpy.run_path(str(HERE / "verify-teamops-decisions.py"))
helper = checks["helpers"]
button, fits, process = checks["button"], checks["fits"], checks["process"]
approved = helper["approved"]


def measure(page, scenario, budget):
    """Count real UI clicks and SPA transitions, without logging URLs or content."""
    page.evaluate("""() => {
      window.effort = {clicks:0, routes:0}
      if (window.effortInstalled) return
      window.effortInstalled = true
      addEventListener('click', e => { if (e.isTrusted && e.detail) window.effort.clicks++ }, true)
      addEventListener('hashchange', () => window.effort.routes++)
    }""")
    start = time.monotonic()

    def complete():
        effort = page.evaluate("window.effort")
        assert effort and 0 < effort["clicks"] <= budget and effort["routes"] == 0, (scenario, effort)
        print(f"EFFORT {scenario} clicks={effort['clicks']} route_changes={effort['routes']} "
              f"automated_ms={round(1000*(time.monotonic()-start))}", flush=True)

    return complete


def verify(browser, port, passwords, dist):
    tenant, project = helper["bootstrap"](port, *passwords)
    base = "/api/teamops/" + tenant
    origin, errors = f"http://127.0.0.1:{port}", []
    admin = helper["Client"](port).login("organizer", passwords[0])
    staff = helper["Client"](port).login("alice", passwords[1])
    lead = checks["workbench"](browser, origin, dist, "organizer", passwords[0], 1280, errors)
    member = checks["workbench"](browser, origin, dist, "alice", passwords[1], 360, errors)
    team = "/#/team?tenant=" + tenant
    empty = admin.call("/api/teamops/tenants", approved(name="首次使用"))["id"]
    lead.goto("/#/team?tenant=" + empty)
    expect(lead.locator(".listing")).to_contain_text("先添加一位成员")
    expect(lead.locator(".overall")).to_have_count(0)
    member_form = measure(lead, "leader-open-member-form", 1)
    button(lead, "添加成员").click()
    dialog = lead.get_by_role("dialog", name="添加成员")
    expect(dialog).to_be_visible()
    member_form()
    button(dialog, "取消").click()
    print("PASS no empty metrics, one click from new organization to member form", flush=True)
    # Explicit job responsibility, no employee name. Do not silently select a project
    # or assign the second deliverable when confirming the first one.
    admin.call(base + "/members", approved(username="alice", displayName="陈静", role="MEMBER",
               unitId="", enabled=True, skills=["接口开发"], version=1))
    narrow = checks["workbench"](browser, origin, dist, "organizer", passwords[0], 360, errors)
    narrow.goto(team)
    narrow.get_by_label("查询团队进展", exact=True).fill(
        "让项目中负责接口开发的同事下周三前完成接口联调，周五前提交测试报告，存在资源问题及时向我反馈")
    button(narrow, "生成任务草稿").click()
    drawer = narrow.locator(".tf-drawer:visible")
    expect(drawer).to_contain_text("请先选择关联项目", timeout=15000)
    drawer.get_by_label("关联项目", exact=True).click()
    narrow.get_by_role("option").filter(has_text="验收项目").click()
    button(drawer, "整理为任务").click()
    expect(drawer).to_contain_text("待核对 2 项", timeout=20000)
    candidate = drawer.get_by_role("button").filter(has_text="匹配技能 接口开发")
    expect(candidate).to_contain_text("alice")
    due = drawer.get_by_label("截止时间", exact=True)
    first_due = datetime.fromisoformat(due.input_value())
    assert first_due.weekday() == 2
    fits(narrow)
    candidate.click()
    drawer.locator('button[aria-label^="第 2 项"]').click()
    expect(candidate).to_be_visible()
    assert datetime.fromisoformat(due.input_value()) - first_due == timedelta(days=2)
    fits(narrow)
    assert admin.call(base + "/tasks")["total"] == 0
    narrow.close()
    print("PASS two deadlines, project selection and separate assignee choices on mobile without dispatch", flush=True)
    lead.goto(team)
    member.goto("/#/")
    prompt = lead.get_by_label("查询团队进展", exact=True)
    expect(prompt).to_be_visible()
    requests = []
    lead.on("request", lambda r: requests.append(r.url) if r.url.endswith("/intake") else None)
    draft = measure(lead, "leader-prepare", 1)
    prompt.fill("请陈静明天下午3点前交付报表，验收标准：数据已复核。")
    button(lead, "生成任务草稿").click()
    criteria = lead.get_by_label("验收标准", exact=True)
    expect(criteria).to_have_value("数据已复核", timeout=20000)
    deadline = lead.get_by_label("截止时间", exact=True).input_value()
    assert deadline.endswith("T15:00")
    draft()
    criteria.fill("报表金额逐行核对并签字")
    button(lead, "返回输入").click()
    button(lead, "继续核对").click()
    expect(criteria).to_have_value("报表金额逐行核对并签字")
    assert len(requests) == 1
    button(lead, "核对并派发").click()
    expect(lead.locator(".el-message-box")).to_contain_text("报表金额逐行核对并签字")
    expect(lead.locator(".el-message-box")).to_contain_text("15:00")
    button(lead, "继续修改").click()
    assert admin.call(base + "/tasks")["total"] == 0
    dispatch = measure(lead, "leader-review-and-dispatch", 2)
    button(lead, "核对并派发").click()
    with lead.expect_response(lambda r: r.url.endswith("/tasks") and r.request.method == "POST") as assigned:
        button(lead, "确认派发").click()
    task = assigned.value.json()["task"]
    assert task["owner"] == "alice" and task["criteria"] == "报表金额逐行核对并签字"
    assert "数据已复核" not in task["description"]
    expect(prompt).to_have_value("")
    dispatch()
    print("PASS single intake, preserved review, cancellation did not write, explicit dispatch", flush=True)

    # Dispatch opens the task. Verify the receipt, then close it before using the list filters.
    detail = lead.get_by_role("dialog", name="任务详情", exact=True)
    expect(detail).to_contain_text(task["title"])
    lead.keyboard.press("Escape")
    expect(detail).not_to_be_visible()
    for width in (360, 1280):
        lead.set_viewport_size({"width": width, "height": 820})
        expect(lead.locator(".explorer .filters")).not_to_be_visible()
        button(lead, "搜索与筛选").click()
        expect(lead.get_by_label("搜索任务")).to_be_visible()
        fits(lead)
        button(lead, "收起筛选").click()
    def inbox(page):
        return button(page.locator(".project-manager-toolbar"), "团队待办")

    claim = measure(member, "member-claim-from-home", 3)
    inbox(member).click()
    member.locator(".inbox-task").filter(has_text="交付报表").click()
    panel = member.locator(".tf-drawer:visible").filter(has=member.locator(".task-progress"))
    button(panel, "认领任务").click()
    expect(button(panel, "求助")).to_be_enabled()
    claim()
    button(panel, "求助").click()
    expect(button(panel, "确认上报阻塞")).to_be_visible()
    button(panel, "返回").click()
    button(panel, "更新进展").click()
    note = "本周已核对 40%，还有余额待确认"
    panel.get_by_label("进展说明", exact=True).fill(note)
    expect(panel.locator("input[type=number]")).to_have_value("40")
    panel.get_by_text("补充时间、下一步或成果链接", exact=True).click()
    panel.get_by_label("成果链接（可选）", exact=True).fill("https://example.org/evidence")
    button(panel, "提交验收").click()
    expect(panel.get_by_label("提交说明", exact=True)).to_have_value(note)
    expect(panel.get_by_label("成果链接", exact=True)).to_have_value("https://example.org/evidence")
    panel.get_by_label("提交说明", exact=True).fill("本次提交的独立说明")
    button(panel, "求助").click()
    expect(panel.get_by_label("遇到什么困难，需要谁协助？")).to_have_value(note)
    button(panel, "提交验收").click()
    expect(panel.get_by_label("提交说明", exact=True)).to_have_value("本次提交的独立说明")
    button(panel, "更新进展").click()
    fits(member)
    assert admin.call(base + "/tasks/" + task["id"])["task"]["progress"] == 0
    sync = measure(member, "member-confirm-to-leader-refresh", 1)
    button(panel, "确认更新进展").click()
    expect(panel.locator("progress")).to_have_attribute("value", "40")
    expect(lead.locator(".overall")).to_contain_text("总进展 40%", timeout=18000)
    sync()
    print("PASS mobile progress, help and evidence drafts stayed local until submission", flush=True)
    member.keyboard.press("Escape")
    expect(panel).not_to_be_visible()
    due = (datetime.now(UTC) + timedelta(days=1)).isoformat()
    question = "本月账目采用哪种核对方式？"
    staff.call(base + "/decisions", approved(taskId=task["id"], decider="organizer",
               question=question, options=[dict(title="复核", impact="延长一天"), dict(title="抽查", impact="覆盖面较小")],
               recommendation="完整复核", dueAt=due))
    lead.keyboard.press("Escape")
    expect(lead.locator(".tf-drawer:visible")).to_have_count(0)
    prompt.fill("哪些事需要我拍板？")
    button(lead, "查询").click()
    expect(button(lead, "待我处理")).to_have_attribute("aria-pressed", "true")
    expect(lead.locator(".record h2")).to_have_text(question)
    lead.goto("/#/")
    assert admin.call("/api/teamops/inbox")["decisions"] == {"total": 1, "allTotal": 1, "items": []}
    inbox(lead).click()

    def respond(page, *args, **kwargs):
        row = page.locator(".inbox .decision-row")
        expect(row).to_contain_text(question, timeout=18000)
        row.click()
        expect(page.locator(".record h2")).to_have_text(question)
        fits(page)
        process(page, *args, **kwargs)
        expect(page.locator(".record")).not_to_be_visible()
        expect(row).not_to_be_visible(timeout=18000)
        assert page.url.endswith("/#/")

    respond(lead, "要求补充", "涉及多少笔？", "NEEDS_INFO")
    respond(member, "补充材料", "十八笔", "PENDING", context="涉及多少笔？")
    respond(lead, "作出决策", "逐条检查", "DECIDED", choice="方案 1", context="十八笔")
    respond(member, "反馈结果", "检查无误", "IN_REVIEW")
    respond(lead, "复核通过", "数据一致", "CLOSED")
    assert admin.call(base + "/tasks/" + task["id"])["task"]["progress"] == 40
    print("PASS both people handled every decision step inside their personal workbench", flush=True)

    # More than one page of eligible tasks. Keep the query while navigating real server pages.
    for i in range(21):
        admin.call(base + "/tasks", approved(title=f"月结检查第{i+1}项", owner="alice", criteria="交付记录",
                  reviewer="organizer", projectId=project, dueAt=due))
    member.goto(team)
    button(member, "决策记录").click()
    button(member, "发起决策").click()
    picker = member.get_by_role("combobox", name="关联任务")
    picker.click()
    picker.fill("月结检查")
    pager = member.locator(".task-pages:visible")
    expect(pager).to_contain_text("共 21 项")
    picker.press("PageDown")
    expect(pager).to_contain_text("2 / 2")
    expect(picker).to_have_value("月结检查")
    option = member.locator("li.decision-task-option:visible")
    expect(option).to_have_count(1)
    option.click()
    fits(member)
    expect(member.get_by_label("决策问题", exact=True)).to_be_visible()
    assert not errors, errors
    print("PASS eligible task selector second page with retained search", flush=True)

    # Verify standing consent independently of WeTask, including a new claim that must stay manual.
    worker = checks["workbench"](browser, origin, dist, "alice", passwords[1], 360, errors)
    worker.goto("/#/")
    inbox(worker).click()
    drafts = worker.locator(".automatic-drafts")
    drafts.locator("summary").click()
    button(drafts, "添加 AI 成员").click()
    editor = worker.get_by_role("dialog", name="AI 成员", exact=True)
    button(editor, "添加 周报助手").click()
    expect(button(editor, "编辑 周报助手")).to_be_visible()
    button(editor, "完成").click()
    button(drafts, "开启自动准备").click()
    fits(worker)
    endpoint = "/api/assistant/task-auto-drafts"
    assert not staff.call(endpoint)["projects"][0]["enabled"]
    button(drafts, "确认授权此项目").click()
    expect(button(drafts, "暂停自动准备")).to_be_enabled()
    enabled = staff.call(endpoint)
    assert enabled["projects"][0]["enabled"] and not enabled["activity"]
    assert not any(row["enabled"] for row in admin.call(endpoint)["projects"])
    guarded = admin.call(base + "/tasks", approved(title="现场签字确认", owner="alice", reviewer="organizer",
                         criteria="必须本人审批", projectId=project, dueAt=(datetime.now(UTC) + timedelta(hours=1)).isoformat()))["task"]
    worker.locator(".inbox-task").filter(has_text=guarded["title"]).click(timeout=25000)
    detail = worker.locator(".tf-drawer:visible").filter(has=worker.locator(".task-progress"))
    button(detail, "认领任务").click()
    expect(button(detail, "求助")).to_be_enabled()
    expect(detail).to_contain_text("需要人工操作", timeout=20000)
    worker.keyboard.press("Escape")
    expect(detail).not_to_be_visible()
    for _ in range(35):
        activity = staff.call(endpoint)["activity"]
        if activity and activity[0]["status"] == "MANUAL":
            break
        worker.wait_for_timeout(600)
    assert len(activity) == 1 and activity[0]["taskId"] == guarded["id"] and activity[0]["status"] == "MANUAL"
    button(drafts, "刷新记录").click()
    expect(drafts).to_contain_text("需要人工操作")
    button(drafts, "暂停自动准备").click()
    expect(button(drafts, "开启自动准备")).to_be_enabled()
    assert not staff.call(endpoint)["projects"][0]["enabled"]
    assert not errors, errors
    print("PASS 360px project-specific consent, old tasks excluded, unsafe task stays manual and pause", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, default=helper["DEFAULT_JAR"])
    parser.add_argument("--java", default="java")
    parser.add_argument("--dist", type=Path, default=HERE.parent / "frontend" / "dist")
    parser.add_argument("--chromium")
    args = parser.parse_args()
    if not __debug__ or not args.jar.is_file() or not (args.dist / "index.html").is_file():
        parser.error("Build the JAR and frontend first and run without -O")
    passwords = [secrets.token_urlsafe(32) for _ in range(2)]
    with tempfile.TemporaryDirectory(prefix="teamops-everyday-") as tmp:
        with helper["backend"](args.java, args.jar.resolve(), Path(tmp), passwords[0]) as port, sync_playwright() as pw:
            browser = pw.chromium.launch(executable_path=args.chromium)
            try:
                verify(browser, port, passwords, args.dist.resolve())
            finally:
                browser.close()


if __name__ == "__main__":
    main()
