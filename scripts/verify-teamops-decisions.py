"""Check the decision lifecycle in two real browsers against a disposable Java/H2 service.

Run after packaging the JAR and building the frontend. Requires Java 21, Python 3.11+
and Playwright Chromium. --unavailable-model also exercises explicit model permission
and manual fallback with the worker deliberately unavailable. No live model is used.
"""
import argparse
from datetime import UTC, datetime, timedelta
from pathlib import Path
import runpy
import secrets
import tempfile

from playwright.sync_api import expect, sync_playwright

HERE = Path(__file__).resolve().parent
handoff = runpy.run_path(str(HERE / "verify-teamops-handoff.py"))
helpers = handoff["helpers"]
workbench, button, fits = handoff["workbench"], handoff["button"], handoff["fits"]


def process(page, action, note, expected, choice=None, context=None):
    button(page.locator(".record"), action).click()
    dialog = page.get_by_role("dialog", name=action, exact=True)
    if context:
        expect(dialog).to_contain_text(context)
    if choice:
        dialog.get_by_role("radio", name=choice, exact=True).check()
    dialog.get_by_label("处理说明", exact=True).fill(note)
    fits(page)
    with page.expect_response(lambda r: "/decisions/" in r.url and r.url.endswith("/actions")) as saved:
        button(dialog, "确认" + action).click()
    assert saved.value.ok and saved.value.json()["decision"]["status"] == expected
    expect(dialog).not_to_be_visible()
    print("PASS", action, flush=True)


def manual_fallback(employee, requests, task, question):
    button(employee, "让 Agent 拟方案").click()
    preview = employee.locator(".brief")
    for value in (task["title"], task["criteria"], question):
        expect(preview).to_contain_text(value)
    fits(employee)
    assert not requests
    with employee.expect_response(lambda r: r.url.endswith("/decision-brief")) as result:
        button(preview, "确认生成").click()
    assert result.value.status == 409
    assert len(requests) == 1
    body = requests[0]
    assert body.pop("requestId")
    assert body == dict(question=question, taskVersion=task["version"], confirmed=True)
    expect(preview.get_by_role("alert")).to_contain_text("手动填写", timeout=10000)
    button(preview, "收起").click()
    expect(employee.get_by_label("方案 1", exact=True)).to_have_value("本期补录")
    expect(employee.get_by_label("建议", exact=True)).to_have_value("本期完成核对更利于审计。")
    print("PASS model confirmation, minimal payload and preserved manual draft after real outage", flush=True)


def verify(browser, dist, port, passwords, unavailable_model):
    tenant, project = helpers["bootstrap"](port, *passwords)
    base = "/api/teamops/" + tenant
    admin = helpers["Client"](port).login("organizer", passwords[0])
    due = datetime.now(UTC) + timedelta(days=10)
    task = admin.call(base + "/tasks", helpers["approved"](
        title="跟进预算复核，确认上月结转差异并核对各项目的实际支出、调整金额及影响说明",
        projectId=project, owner="alice", reviewer="organizer", priority="P2",
        description="预算复核", criteria="给出差异项说明", dueAt=due.isoformat()))["task"]
    origin, errors, requests = f"http://127.0.0.1:{port}", [], []
    manager = workbench(browser, origin, dist, "organizer", passwords[0], 1270, errors)
    employee = workbench(browser, origin, dist, "alice", passwords[1], 360, errors)
    employee.on("request", lambda r: requests.append(r.post_data_json) if r.url.endswith("/decision-brief") else None)
    manager.goto("/#/team?tenant=" + tenant)
    employee.goto("/#/team?tenant=" + tenant + "&task=" + task["id"])
    with employee.expect_response(lambda r: r.url.endswith("/decision-brief-config")) as config:
        button(employee, "发起或查看决策").click()
    assert config.value.ok and config.value.json()["enabled"] is unavailable_model
    question = "预算差异应采用哪种处理方式？本期尚未封账，需要兼顾月报时限与下期调整的成本。"
    employee.get_by_label("决策问题", exact=True).wait_for()
    if unavailable_model:
        expect(button(employee, "让 Agent 拟方案")).to_be_disabled()
    else:
        expect(button(employee, "让 Agent 拟方案")).to_have_count(0)
    for label, text in [
        ("决策问题", question), ("方案 1", "本期补录"), ("影响 1", "本期报表可完成核对。"),
        ("方案 2", "下期调整"), ("影响 2", "需要补充差异说明。"), ("建议", "本期完成核对更利于审计。"),
        ("决策期限", (due - timedelta(days=5)).strftime("%Y-%m-%dT%H:%M")),
    ]:
        employee.get_by_label(label, exact=True).fill(text)
    if unavailable_model:
        manual_fallback(employee, requests, task, question)
    else:
        expect(button(employee, "让 Agent 拟方案")).to_have_count(0)
        assert not requests
    assert admin.call(base + "/decisions")["total"] == 0
    fits(employee)
    button(employee, "提交决策").click()
    expect(employee.locator(".record h2")).to_have_text(question)
    expect(manager.locator(".today .lead")).to_contain_text(question, timeout=15000)
    assert admin.call(base + "/today")["decisionCount"] == 1
    # An open decision is independent of assignment, coordination and acceptance.
    expect(manager.locator(".cards button.DECISION span")).to_have_text("待跟进")
    expect(manager.locator(".cards button.DECISION strong")).to_have_text("0")
    button(manager, "通知").click()
    manager.locator(".el-drawer button.notice").first.click()
    expect(manager.locator(".record h2")).to_have_text(question)
    expect(button(manager, "待我处理")).to_contain_text("1")
    fits(manager)
    for selector, size in [("h2", 16), ("p", 14), ("summary", 14), (".tf-btn", 14), (".tf-link", 14), (".ux-caption", 12)]:
        assert manager.locator(".record " + selector).first.evaluate("el => getComputedStyle(el).fontSize") == f"{size}px"
    button(manager, "待我处理").focus()
    manager.keyboard.press("Tab")
    expect(button(manager, "我负责的")).to_be_focused()
    print("PASS mobile task to decision, desktop notification, typography and keyboard focus", flush=True)

    # Each action must reach its recipient through the revision poll without reloading.
    process(manager, "要求补充", "对本期数据范围有何影响？", "NEEDS_INFO")
    process(employee, "补充材料", "仅影响尚未封账的预算数据。", "PENDING", context="对本期数据范围有何影响？")
    process(manager, "作出决策", "按建议办理", "DECIDED", choice="方案 1", context="仅影响尚未封账的预算数据。")
    process(employee, "反馈结果", "补录已完成", "IN_REVIEW")
    process(manager, "退回修改", "请附上核对结论", "DECIDED", context="补录已完成")
    process(employee, "反馈结果", "补录后差异清零", "IN_REVIEW", context="请附上核对结论")
    process(manager, "复核通过", "核对完成", "CLOSED", context="补录后差异清零")
    expect(employee.locator(".record")).to_contain_text("已结束", timeout=12000)
    employee.locator(".record summary").click()
    expect(employee.locator(".record ol li")).to_have_count(8)
    fits(employee)
    button(manager, "已结束").click()
    expect(manager.locator(".decisions .entry")).to_have_count(1)
    manager.get_by_label("搜索决策", exact=True).fill("不匹配的搜索词")
    expect(manager.locator(".decisions aside")).to_contain_text("没有匹配的决策")
    manager.get_by_label("搜索决策", exact=True).fill("预算差异")
    expect(manager.locator(".decisions .entry")).to_have_count(1)
    decision, = admin.call(base + "/decisions")["items"]
    assert decision["choice"] == 0 and decision["result"] == "补录后差异清零"
    assert admin.call(base + "/today")["decisionCount"] == 0
    assert decision["status"] == "CLOSED" and decision["taskId"] == task["id"]
    assert admin.call(base + "/tasks/" + task["id"])["task"]["version"] == task["version"]
    button(employee, "决策列表").click()
    button(employee, "查看全部任务").click()
    button(employee, "发起决策").click()
    employee.get_by_role("combobox", name="关联任务").click()
    option = employee.get_by_role("option").filter(has_text=task["title"])
    expect(option).to_be_visible()
    fits(employee)
    option.click()
    employee.get_by_label("决策问题", exact=True).wait_for()
    fits(employee)
    assert not errors, errors
    print("PASS historical record, filters, task selector and unchanged source task", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", default="java")
    parser.add_argument("--jar", type=Path, default=helpers["DEFAULT_JAR"])
    parser.add_argument("--dist", type=Path, default=HERE.parent / "frontend" / "dist")
    parser.add_argument("--chromium", help="Optional path to a local Chromium executable")
    parser.add_argument("--unavailable-model", action="store_true", help="Enable local model configuration without a worker")
    args = parser.parse_args()
    if not __debug__ or not args.jar.is_file() or not (args.dist / "index.html").is_file():
        parser.error("Build the backend JAR and frontend first, then run without -O")
    passwords = [secrets.token_urlsafe(32) for _ in range(2)]
    with tempfile.TemporaryDirectory(prefix="teamops-decisions-") as tmp:
        work = Path(tmp).resolve()
        if args.unavailable_model:
            (work / "application.properties").write_text(
                "finflow.teamops.decision-model-base-url=https://localhost:8443/v1\n", encoding="utf-8")
        with helpers["backend"](args.java, args.jar.resolve(), work, passwords[0]) as port, sync_playwright() as playwright:
            browser = playwright.chromium.launch(executable_path=args.chromium)
            try:
                verify(browser, args.dist.resolve(), port, passwords, args.unavailable_model)
            finally:
                browser.close()


if __name__ == "__main__":
    main()
