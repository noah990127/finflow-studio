"""Verify draft editing, project plans and organization history on a disposable Java/H2 instance.

Build the JAR and production frontend first. Requires Python 3.11+, Playwright,
Chromium and Java 21. No company systems or real employee data are used.
"""
import argparse
from pathlib import Path
import runpy
import secrets
import tempfile

from playwright.sync_api import expect, sync_playwright

HERE = Path(__file__).resolve().parent
checks = runpy.run_path(str(HERE / "verify-teamops-handoff.py"))
helper = checks["helpers"]
button, fits = checks["button"], checks["fits"]


def verify(browser, port, passwords, dist):
    tenant, project = helper["bootstrap"](port, *passwords)
    base = "/api/teamops/" + tenant
    lead = helper["Client"](port).login("organizer", passwords[0])
    staff = helper["Client"](port).login("alice", passwords[1])
    lead.call(base + "/units", helper["approved"](name="协作组", kind="TEAM"))
    errors = []
    page = checks["workbench"](browser, f"http://127.0.0.1:{port}", dist, "organizer", passwords[0], 1280, errors)
    page.goto("/#/team?tenant=" + tenant)
    prompt = page.get_by_label("查询团队进展", exact=True)
    prompt.fill("请陈静明天下午3点前交付报表，验收标准：数据已复核。")
    button(page, "生成任务草稿").click()
    form = page.get_by_role("dialog", name="安排任务", exact=True)
    expect(form.get_by_label("验收标准", exact=True)).to_have_value("数据已复核", timeout=20000)
    form.locator("summary").filter(has_text="前置任务").click()
    date = form.get_by_label("截止时间", exact=True).input_value()[:10]
    form.get_by_label("计划开始时间", exact=True).fill(date + "T09:00")
    form.get_by_role("combobox", name="任务来源").select_option("integration")
    form.get_by_placeholder("仅填写可共享的编号").fill("ref-321")
    with page.expect_response(lambda r: r.url.endswith("/tasks") and r.request.method == "POST") as created:
        button(form, "保存草稿").click()
    first = created.value.json()["task"]
    assert first["status"] == "DRAFT" and first["sourceId"] == "ref-321"
    panel = page.get_by_role("dialog", name="任务详情", exact=True)
    for version, label in enumerate(["", "逐行核对，附汇总表"], start=2):
        page.set_viewport_size({"width": 360, "height": 800})
        button(panel, "编辑草稿").click()
        draft = page.get_by_role("dialog", name="编辑任务草稿", exact=True)
        expect(draft.get_by_label("计划开始时间", exact=True)).to_have_value(date + "T09:00")
        draft.get_by_label("验收标准", exact=True).fill(label)
        fits(page)
        with page.expect_response(lambda r: r.url.endswith(first["id"] + "/actions")) as saved:
            button(draft, "保存草稿").click()
        revised = saved.value.json()["task"]
        assert revised["version"] == version and revised["sourceId"] == "ref-321"
        assert revised["criteria"] == label and revised["plannedStartAt"] == first["plannedStartAt"]
        expect(draft).not_to_be_visible()
        expect(panel.locator(".task-log strong").filter(has_text="修改草稿")).to_have_count(version - 1)
        assert staff.call("/api/teamops/inbox")["total"] == 0
    button(panel, "编辑草稿").click()
    button(page, "核对并派发").click()
    expect(page.locator(".el-message-box")).to_contain_text("ref-321")
    with page.expect_response(lambda r: r.url.endswith(first["id"] + "/actions")) as confirmed:
        button(page, "确认派发").click()
    assert confirmed.value.json()["task"]["status"] == "PENDING_CLAIM"
    employee = staff.call(base + "/tasks/" + first["id"])
    assert employee["task"]["criteria"] == "逐行核对，附汇总表"
    assert not any(h["action"] == "SAVE_DRAFT" for h in employee["history"])
    print("PASS repeated mobile saves, stable origin and schedule, no premature notification, explicit assignment", flush=True)

    page.reload()
    page.set_viewport_size({"width": 1280, "height": 820})
    navigation = page.get_by_role("navigation", name="团队工作台")
    button(navigation, "项目").click()
    button(page.locator(".projects"), "编辑").click()
    editor = page.get_by_role("dialog", name="编辑项目", exact=True)
    editor.locator("summary").filter(has_text="参与部门").click()
    editor.get_by_label("项目类型", exact=True).fill("客户交付")
    editor.get_by_role("combobox", name="优先级").select_option("P1")
    editor.get_by_text("选择归属部门以外的协同部门", exact=True).click()
    page.locator("li.el-select-dropdown__item:visible").filter(has_text="协作组").click()
    editor.get_by_label("项目验收说明", exact=True).fill("通过客户评审")
    fits(page)
    with page.expect_response(lambda r: r.url.endswith("/projects") and r.request.method == "POST") as saved:
        button(editor, "保存").click()
    assert saved.value.ok
    result = saved.value.json()
    assert result["id"] == project and result["plan"]["priority"] == "P1" and len(result["plan"]["unitIds"]) == 1
    assert not staff.call(base + "/directory")["projects"][0]["plan"]["unitIds"]
    expect(editor).not_to_be_visible()
    button(page, "切换组织").click()
    page.get_by_role("menuitem", name="组织与成员", exact=True).click()
    button(page, "变更历史").click()
    history = page.get_by_role("dialog", name="组织变更历史")
    history.get_by_role("combobox", name="记录类型").select_option("project")
    history.get_by_role("combobox", name="查询对象").click()
    page.locator("li.el-select-dropdown__item:visible").filter(has_text="验收项目").click()
    expect(history).to_contain_text("通过客户评审")
    expect(history).to_contain_text("第 1 版")
    expect(history).to_contain_text("第 2 版")
    page.set_viewport_size({"width": 360, "height": 800})
    fits(page)
    assert not errors, errors
    print("PASS project planning, no implicit access grants, historical versions and mobile layout", flush=True)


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
    with tempfile.TemporaryDirectory(prefix="teamops-planning-") as tmp:
        with helper["backend"](args.java, args.jar.resolve(), Path(tmp), passwords[0]) as port, sync_playwright() as pw:
            browser = pw.chromium.launch(executable_path=args.chromium)
            try:
                verify(browser, port, passwords, args.dist.resolve())
            finally:
                browser.close()


if __name__ == "__main__":
    main()
