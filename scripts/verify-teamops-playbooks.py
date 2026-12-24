"""Exercise method prefill and real task outcomes at narrow and desktop widths on disposable H2."""
import argparse
from datetime import UTC, datetime, timedelta
from pathlib import Path
import runpy
import secrets
import tempfile

from playwright.sync_api import expect, sync_playwright

HERE = Path(__file__).resolve().parent
ui = runpy.run_path(str(HERE / "verify-teamops-handoff.py"))
api = ui["helpers"]
approved, button = api["approved"], ui["button"]


def deliver(admin, employee, base, task, rework=False):
    def act(client, action, **fields):
        nonlocal task
        command = approved(action=action, version=task["version"], **fields)
        task = client.call(base + "/tasks/" + task["id"] + "/actions", command)["task"]

    act(employee, "CLAIM")
    act(employee, "SUBMIT", note="私有交付说明", noEvidenceReason="现场核验")
    if rework:
        act(admin, "RETURN", reason="请补齐核验范围")
        act(employee, "SUBMIT", note="已补充", noEvidenceReason="现场核验")
    act(admin, "ACCEPT")
    assert task["status"] == "ACCEPTED"
    return task


def check_layout(page, card):
    ui["fits"](page)
    assert card.evaluate("""card => [card, ...card.querySelectorAll('h3, summary, .body, button')]
        .every(el => el.scrollWidth <= el.clientWidth + 1)""")
    expect(card.locator("h3")).to_have_css("font-size", "16px")
    expect(card.locator("summary").first).to_have_css("font-size", "14px")
    expect(button(card, "预填任务")).to_have_css("font-size", "14px")
    expect(card.locator(".ux-caption").first).to_have_css("font-size", "12px")


def verify(browser, dist, port, passwords):
    tenant, project = api["bootstrap"](port, *passwords)
    base = "/api/teamops/" + tenant
    admin = api["Client"](port).login("organizer", passwords[0])
    employee = api["Client"](port).login("alice", passwords[1])
    due = datetime.now(UTC) + timedelta(days=4)
    initial = admin.call(base + "/tasks", approved(title="首次核验", projectId=project, owner="alice",
                         reviewer="organizer", priority="P2", dueAt=due.isoformat(), criteria="数量一致"))["task"]
    source = deliver(admin, employee, base, initial)
    content = dict(title="跨部门月度数据核验与交付标准" * 4, scenario="每月汇总各部门变动时使用",
                   steps="收集、核对和归档。\n" * 40, checks="核验总数与明细一致", pitfalls="提前核对月份")
    method = admin.call(base + "/playbooks", approved(taskId=source["id"], taskVersion=source["version"],
                        baseVersion=0, content=content, publish=True, validDays=30))
    errors = []
    page = ui["workbench"](browser, f"http://127.0.0.1:{port}", dist, "organizer", passwords[0], 360, errors)
    page.goto("/#/team?tenant=" + tenant)
    button(page.get_by_role("navigation", name="团队工作台"), "更多").click()
    button(page.get_by_role("navigation", name="团队工作台"), "方法库").click()
    card = page.get_by_role("region", name="项目方法库").locator("article.method")
    expect(card).to_contain_text("暂无关联任务")
    expect(card).not_to_contain_text("私有交付说明")
    card.locator("summary").first.focus()
    page.keyboard.press("Enter")
    expect(card.get_by_text("步骤与验收标准", exact=True)).to_be_visible()
    expect(card.locator(".body").first).to_be_visible()
    check_layout(page, card)
    with page.expect_response(lambda r: r.url.endswith("/playbooks/" + method["id"] + "/actions")) as prepared:
        button(card, "预填任务").click()
    receipt = prepared.value.json()["prefillId"]
    drawer = page.get_by_role("dialog", name="安排任务")
    expect(drawer).to_contain_text("项目方法第 1 版")
    expect(drawer.get_by_label("任务名称", exact=True)).to_have_value(content["title"])
    expect(drawer.get_by_label("验收标准", exact=True)).to_have_value(content["checks"])
    assert admin.call(base + "/playbooks")["outcomes"][method["id"]]["tasks"] == 0
    drawer.get_by_role("combobox", name="负责人", exact=True).click()
    page.locator("li[role=option]:visible").filter(has_text="陈静").click()
    drawer.locator("input[type=datetime-local]").first.fill(due.strftime("%Y-%m-%dT%H:%M"))
    ui["fits"](page)
    button(drawer, "核对并派发").click()
    with page.expect_response(lambda r: r.request.method == "POST" and r.url.endswith(base + "/tasks")) as created:
        button(page, "确认派发").click()
    task = created.value.json()["task"]
    assert task["sourceType"] == "playbook" and task["sourceId"] == receipt
    assert task["owner"] == "alice" and task["projectId"] == project
    detail = page.get_by_role("dialog", name="任务详情")
    expect(detail).to_be_visible()
    page.keyboard.press("Escape")
    expect(detail).not_to_be_visible()
    expect(card).to_contain_text("本版关联 1 项 · 已验收 0 项")
    deliver(admin, employee, base, task, rework=True)
    assert not employee.call(base + "/playbooks")["outcomes"]
    for width in (360, 1280):
        page.set_viewport_size({"width": width, "height": 840})
        summary = card.locator("summary").filter(has_text="已验收 1 项 · 返工 1 项")
        expect(summary).to_be_visible(timeout=30000)
        if not card.locator("details[open]").filter(has=summary).count():
            summary.focus()
            page.keyboard.press("Enter")
        expect(card.get_by_text("预填建单 1 项", exact=False)).to_be_visible()
        expect(card).to_contain_text("验收样本少于 5 项")
        expect(card).to_contain_text("共被退回 1 次")
        expect(card).not_to_contain_text("私有交付说明")
        check_layout(page, card)
        summary.focus()
        page.keyboard.press("Tab")
        expect(card.locator("summary").last).to_be_focused()
        summary.click()
        print(f"PASS {width}px method attribution, one returned and accepted task, disclosure and layout", flush=True)
    assert not errors, errors


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", default="java")
    parser.add_argument("--jar", type=Path, default=api["DEFAULT_JAR"])
    parser.add_argument("--dist", type=Path, default=HERE.parent / "frontend" / "dist")
    parser.add_argument("--chromium", help="Optional path to a local Chromium executable")
    args = parser.parse_args()
    if not __debug__ or not args.jar.is_file() or not (args.dist / "index.html").is_file():
        parser.error("Build the backend JAR and frontend first and run without -O")
    passwords = [secrets.token_urlsafe(32) for _ in range(2)]
    with tempfile.TemporaryDirectory(prefix="teamops-playbooks-") as tmp:
        with api["backend"](args.java, args.jar.resolve(), Path(tmp).resolve(), passwords[0]) as port, sync_playwright() as pw:
            browser = pw.chromium.launch(executable_path=args.chromium)
            try:
                verify(browser, args.dist.resolve(), port, passwords)
            finally:
                browser.close()


if __name__ == "__main__":
    main()
