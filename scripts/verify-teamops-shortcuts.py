"""Exercise first team setup, everyday navigation and tenant isolation on disposable real accounts.

Run after building the Java backend and frontend. No shared organization or enterprise service is used.
"""
import argparse
from datetime import UTC, datetime, timedelta
from pathlib import Path
import runpy
import secrets
import tempfile

from playwright.sync_api import expect, sync_playwright

HERE = Path(__file__).resolve().parent
web = runpy.run_path(str(HERE / "verify-teamops-handoff.py"))
helper = web["helpers"]
Client, approved = helper["Client"], helper["approved"]
button = web["button"]


def fits(page):
    web["fits"](page)
    overflow = page.evaluate("""() => Array.from(document.querySelectorAll(
        '.nav-bar,nav[aria-label="团队工作台"],.start,.lookup,.choices,.choice,.finder,.headline,.actions,.intro'
        )).filter(el => el.clientWidth && el.scrollWidth > el.clientWidth + 1).map(el => el.className)""")
    assert not overflow, overflow


def verify(browser, dist, port, passwords, screenshots):
    origin, errors = f"http://127.0.0.1:{port}", []
    auth_timeout = web["test_auth_timeout"]() / 1000
    admin = Client(port, auth_timeout=auth_timeout).login("organizer", passwords[0])
    for name, password in zip(["alice", "lin"], passwords[1:]):
        ticket = admin.call("/api/auth/invitations", dict(username=name, reset=False))
        Client(port, auth_timeout=auth_timeout).call("/api/auth/accept-invite", dict(token=ticket["token"], password=password))
    lead = web["workbench"](browser, origin, dist, "organizer", passwords[0], 360, errors)
    lead.goto("/#/team")
    button(lead, "新建组织").click()
    lead.get_by_label("组织名称", exact=True).fill("预算与规划团队")
    button(lead, "创建组织").click()
    with lead.expect_response(lambda r: r.url.endswith("/tenants") and r.request.method == "POST") as created:
        button(lead, "确认创建").click()
    tenant = created.value.json()["id"]
    root = "/api/teamops/" + tenant
    start = lead.get_by_role("region", name="开始团队协作")
    expect(start).to_contain_text("先添加一位成员")
    nav = lead.get_by_role("navigation", name="团队工作台")
    lookup = button(lead, "快速查找")
    for width in (360, 1360):
        lead.set_viewport_size(dict(width=width, height=840))
        fits(lead)
        if screenshots:
            lead.screenshot(path=screenshots / f"start-{width}.png")
    button(start, "粘贴名单").click()
    bulk = lead.get_by_role("dialog", name="批量添加成员", exact=True)
    bulk.get_by_label("成员名单").fill("账号\t姓名\nalice\t陈静\nlin\t李林\nalice\t陈静")
    button(bulk, "核对名单").click()
    expect(button(bulk, "确认添加 2 人")).to_be_visible()
    assert len(admin.call(root + "/directory")["members"]) == 1
    button(bulk, "确认添加 2 人").click()
    expect(bulk).not_to_be_visible()
    button(nav, "今日").click()
    expect(start).to_contain_text("3 人已加入")
    assert not admin.call(root + "/tasks")["total"]
    print("PASS new organization, reviewed paste, no writes before confirmation and live next step", flush=True)

    def find(text, page=lead):
        button(page, "快速查找").click()
        field = page.get_by_label("查找团队工作")
        field.fill(text)
        return field

    prompt = lead.get_by_label("查询团队进展")
    prompt.fill("绑定例会")
    expect(button(lead, "核对会议操作")).to_be_visible()
    expect(lead.locator(".brief .suggest[role=status]")).to_contain_text("确认后才会更改绑定")
    prompt.fill("绑定 WeTask")
    button(lead, "打开项目连接").click()
    project = lead.get_by_role("dialog", name="新建项目", exact=True)
    expect(project).to_contain_text("保存后将打开")
    project.get_by_label("项目名称", exact=True).fill("季度预算")
    button(project, "创建项目").click()
    button(lead, "确认创建项目").click()
    drawer = lead.get_by_role("dialog", name="项目连接", exact=True)
    expect(drawer).to_contain_text("季度预算")
    expect(drawer).to_contain_text("WeTask")
    lead.keyboard.press("Escape")
    expect(drawer).not_to_be_visible()
    assert len(admin.call(root + "/directory")["projects"]) == 1
    # Element Plus can hide the drawer before the overlay's exit transition ends.
    expect(lead.locator(".el-overlay:visible")).to_have_count(0)
    lead.keyboard.press("Control+k")
    first = lead.get_by_label("查找团队工作")
    first.fill("绑定WeTask")
    first.press("Enter")
    expect(drawer).to_contain_text("季度预算")
    lead.keyboard.press("Escape")
    expect(drawer).not_to_be_visible()
    print("PASS typed intent opens project creation, then the only managed connection without extra selection", flush=True)

    second = admin.call(root + "/projects", approved(name="采购计划", owner="organizer", memberIds=["lin"]))
    task = admin.call(root + "/tasks", approved(title="整理采购需求", owner="lin", projectId=second["id"],
                      criteria="逐项核对", dueAt=(datetime.now(UTC)+timedelta(days=3)).isoformat()))["task"]
    expect(lead.locator(".projects")).to_contain_text("采购计划", timeout=15000)
    lead.set_viewport_size(dict(width=360, height=820))
    find("绑定周期会议").press("Enter")
    picker = lead.get_by_label("搜索可管理的项目")
    expect(picker).to_be_visible()
    fits(lead)
    picker.fill("采购")
    picker.press("Enter")
    expect(drawer).to_contain_text("采购计划")
    fits(lead)
    lead.keyboard.press("Escape")
    expect(drawer).not_to_be_visible()
    print("PASS explicit choice when more than one project is managed", flush=True)

    filters = []
    lead.on("request", lambda req: filters.append(req.url) if root + "/tasks?" in req.url else None)
    field = find("李林")
    entry = lead.locator(".choice").filter(has_text="李林 · lin")
    expect(entry).to_be_visible()
    if screenshots:
        lead.screenshot(path=screenshots / "find.png")
    fits(lead)
    entry.click()
    expect(lead.locator("button.task")).to_contain_text("整理采购需求")
    assert any("owner=lin" in url for url in filters)
    find("陈静").press("ArrowDown")
    lead.locator(".choice").filter(has_text="陈静 · alice").click()
    expect(lead.locator(".listing")).to_contain_text("没有符合筛选条件")
    assert any("owner=alice" in url for url in filters)
    find("采购需求").press("Enter")
    expect(lead.get_by_label("搜索任务", exact=True)).to_have_value("采购需求")
    expect(lead.locator("button.task")).to_have_count(1)
    assert admin.call(root + "/tasks")["total"] == 1
    print("PASS people, project and task search, including repeat filters on one tab", flush=True)

    member = web["workbench"](browser, origin, dist, "lin", passwords[2], 360, errors)
    member.goto("/#/team")
    expect(member.locator("main h1")).to_have_text("团队任务")
    expect(button(member, "与我相关")).to_have_attribute("aria-pressed", "false")
    plain = find("批量添加成员", member)
    expect(member.locator(".choice")).to_have_count(1)
    expect(member.locator(".choice")).to_contain_text("搜索相关任务")
    plain.fill("认领任务")
    plain.press("Enter")
    expect(member.locator("button.task")).to_contain_text("整理采购需求")
    expect(button(member, "与我相关")).to_have_attribute("aria-pressed", "true")
    fits(member)
    worker = Client(port, auth_timeout=auth_timeout).login("lin", passwords[2])
    assert worker.call(root + "/tasks/" + task["id"])["task"]["status"] == "PENDING_CLAIM"
    print("PASS member sees no administrator actions, quick navigation does not claim or modify work", flush=True)

    for page, name, personal in [(member, "我的周报", True), (lead, "我的周报", True), (lead, "团队周报", False)]:
        with page.expect_request(lambda req: req.url.endswith(root + "/brief") and req.method == "POST") as sent:
            find(name, page).press("Enter")
        body = sent.value.post_data_json
        assert body["mine"] is personal and not body.get("owner") and not body.get("projectId")
        response = page.locator(".brief .response")
        expect(response).to_contain_text("周报草稿")
        expect(response).to_contain_text("与我相关的任务" if personal else "我可见的团队任务")
        expect(page.locator("main h1")).to_have_text("团队任务" if personal else "团队进展")
        if personal:
            expect(button(page, "与我相关")).to_have_attribute("aria-pressed", "true")
        if not personal or page == member:
            expect(response).to_contain_text("整理采购需求")
        fits(page)
    print("PASS weekly reports distinguish personal participation from team visibility and clear old filters", flush=True)

    for page in (member, lead):
        prompt = page.get_by_label("查询团队进展")
        prompt.fill("本周进展")
        prompt.press("Enter")
        response = page.locator(".brief .response")
        expect(response).to_contain_text("本周更新（周一至今）")
        expect(response).to_contain_text("整理采购需求")
        button(response, "复制简报").click()
        expect(response.locator("[role=status]")).to_contain_text("复制")
        manual = page.get_by_label("简报与引用链接")
        if manual.count():
            assert "本周更新（周一至今）" in manual.input_value()
        fits(page)
        drill = button(response, "查看本周更新明细")
        drill.focus()
        drill.press("Enter")
        expect(page.get_by_label("按任务状态筛选")).to_have_value("THIS_WEEK")
        expect(page.locator("button.task").filter(has_text="整理采购需求")).to_be_visible()
    print("PASS calendar-week reports retain their Monday boundary through copy and drill-down", flush=True)

    other = admin.call("/api/teamops/tenants", approved(name="另一团队"))
    lead.goto("/#/team?tenant=" + other["id"])
    expect(lead.locator(".tenant-picker")).to_contain_text("另一团队")
    lead.goto("/#/team?tenant=" + tenant + "&task=" + task["id"])
    expect(lead.locator(".tenant-picker")).to_contain_text("预算与规划团队")
    lead.goto("/#/team")
    expect(lead.locator(".tenant-picker")).to_contain_text("另一团队")
    lead.goto("/#/team?tenant=no-such-organization")
    expect(lead.get_by_role("alert")).to_contain_text("无法访问这个组织")
    assert not errors, errors
    print("PASS tenant preference is session scoped and cannot override direct or denied links", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", default="java")
    parser.add_argument("--jar", type=Path, default=helper["DEFAULT_JAR"])
    parser.add_argument("--dist", type=Path, default=HERE.parent / "frontend" / "dist")
    parser.add_argument("--chromium")
    parser.add_argument("--screenshots", type=Path)
    args = parser.parse_args()
    if not __debug__ or not args.jar.is_file() or not (args.dist / "index.html").is_file():
        parser.error("Build the Java and frontend packages first and run without -O")
    if args.screenshots:
        args.screenshots.mkdir(parents=True, exist_ok=True)
    passwords = [secrets.token_urlsafe(28) for _ in range(3)]
    with tempfile.TemporaryDirectory(prefix="teamops-first-") as tmp:
        with web["backend"](args.java, args.jar.resolve(), Path(tmp), passwords[0]) as port, sync_playwright() as pw:
            with pw.chromium.launch(executable_path=args.chromium) as browser:
                verify(browser, args.dist.resolve(), port, passwords, args.screenshots)


if __name__ == "__main__":
    main()
