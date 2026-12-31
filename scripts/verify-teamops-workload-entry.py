"""Exercise member tasks, manager Today, the manager-only roster and bookmarks in a production build.

Requires the packaged Java 21 JAR, built Vue app and Playwright Chromium.
Only the disposable loopback server is used. No external integrations.
"""
import argparse
from datetime import datetime, UTC, timedelta
from pathlib import Path
import runpy
import secrets
import tempfile
from urllib.parse import parse_qs, urlsplit

from playwright.sync_api import expect, sync_playwright

day = runpy.run_path(str(Path(__file__).resolve().with_name("verify-teamops-day.py")))
web, helper, approved, button = (day[key] for key in ("web", "helper", "approved", "button"))
TITLE = "按区域核对回款差异和异常名单"
REVIEW_LATER = "复核区域数据口径"
OTHER = "整理采购明细"


def layout(page):
    web["fits"](page)
    overflow = page.evaluate("""() => [...document.querySelectorAll(
        '.mast, .nav-bar, .nav-bar nav, .frame, .today, .workload, .listing'
    )].filter(el => el.scrollWidth > el.clientWidth + 1).map(el => el.className || el.tagName)""")
    assert not overflow, (page.viewport_size, overflow)


def open_board(page, *, direct=False, from_today=False):
    nav = page.get_by_role("navigation", name="团队工作台", exact=True)
    entry = button(nav, "团队分工")
    # Clicking alone auto-scrolls hidden tabs into view and would miss the regression.
    expect(entry).to_be_in_viewport(ratio=1)
    if not direct:
        layout(page)
        expect(page.locator("section.workload")).to_have_count(0)
        if from_today:
            jump = page.get_by_test_id("today-workload-link")
            expect(jump).to_have_accessible_name("查看团队分工")
            jump.focus()
            expect(jump).to_be_focused()
            jump.press("Enter")
        else:
            entry.click()
    expect(page.get_by_role("heading", level=1, name="团队分工", exact=True)).to_be_visible()
    expect(entry).to_have_attribute("aria-current", "page")
    expect(page.locator("section.today")).to_have_count(0)
    return page.locator('section.workload[aria-label="团队分工"]')


def member_home(page):
    nav = page.get_by_role("navigation", name="团队工作台", exact=True)
    expect(button(nav, "团队任务")).to_have_attribute("aria-current", "page")
    expect(button(nav, "今日")).to_have_count(0)
    expect(button(nav, "团队分工")).to_have_count(0)
    main = page.locator("main.frame")
    expect(main.locator("h1")).to_have_text("团队任务")
    expect(main.get_by_test_id("team-tasks-home")).to_have_accessible_name("我的周报")
    expect(main.get_by_label("按任务状态筛选")).to_have_value("OPEN")
    expect(button(main, "与我相关")).to_have_attribute("aria-pressed", "false")
    expect(main.locator(".listing")).to_contain_text(TITLE)
    expect(main.locator(".listing")).to_contain_text(REVIEW_LATER)
    expect(main).to_contain_text("68%")
    expect(main).not_to_contain_text(OTHER)
    expect(main).not_to_contain_text("没有部门或项目管理权限")
    expect(main.locator("section.today, section.workload, .scope-help, button.person")).to_have_count(0)
    expect(page.get_by_test_id("today-workload-link")).to_have_count(0)
    for action in ("新建任务", "定目标", "催办", "改派", "安排新任务", "查看我的任务", "查看团队任务", "团队周报"):
        expect(button(main, action)).to_have_count(0)
    layout(page)


def toggle_mine(page, api, mine):
    related = button(page.locator(".listing"), "与我相关")

    def matching_request(request):
        url = urlsplit(request.url)
        query = parse_qs(url.query)
        return (url.path == api + "/tasks" and query.get("filter") == ["OPEN"]
                and query.get("mine") == (["true"] if mine else None))

    with page.expect_request(matching_request):
        if mine:
            related.click()
        else:
            related.focus()
            related.press("Enter")
    expect(related).to_have_attribute("aria-pressed", str(mine).lower())
    listing = page.locator(".listing")
    expect(listing).to_have_attribute("aria-busy", "false")
    expect(listing).to_contain_text(TITLE)
    expect(listing).not_to_contain_text(OTHER)
    if mine:
        expect(listing).not_to_contain_text(REVIEW_LATER)
    else:
        expect(listing).to_contain_text(REVIEW_LATER)
    layout(page)


def weekly(page, *, mine):
    today = page.locator("main.frame > header.title" if mine else "section.today")
    expect(button(today, "团队周报" if mine else "我的周报")).to_have_count(0)
    with page.expect_request(lambda r: r.url.endswith("/brief") and r.method == "POST") as request:
        button(today, "我的周报" if mine else "团队周报").click()
    scope = request.value.post_data_json
    assert scope["mine"] is mine and not scope.get("owner") and not scope.get("projectId")
    report = page.locator(".brief .response")
    expect(report).to_contain_text(TITLE)
    if mine:
        expect(report).not_to_contain_text(OTHER)
        expect(report).not_to_contain_text(REVIEW_LATER)
        expect(button(page, "与我相关")).to_have_attribute("aria-pressed", "true")
        expect(page.locator(".listing")).not_to_contain_text(REVIEW_LATER)
    else:
        expect(report).to_contain_text(OTHER)
    button(page, "关闭回答").click()
    expect(report).not_to_be_visible()


def check_long_names(page, shots):
    # Stress the display labels without changing a tenant or an account in the backend.
    page.evaluate("""() => {
        scrollTo(0, 0)
        document.querySelector('.tenant-picker > span').textContent = '集团数据与智能平台基础软件开发团队'.repeat(3)
        document.querySelector('.account > span').textContent = 'employee_account_'.repeat(3)
    }""")
    failures = {}
    for width in (841, 1121, 1280):
        page.set_viewport_size({"width": width, "height": 840})
        controls = page.locator(".nav-bar nav button, .nav-bar .find")
        expect(controls).to_have_count(5)
        covered = controls.evaluate_all("""buttons => buttons.flatMap(button => {
            const {left, top, width, height} = button.getBoundingClientRect()
            const visible = width > 0 && height > 0 && [2, width/2, width-2].every(dx =>
                button.contains(document.elementFromPoint(left+dx, top+height/2)))
            return visible ? [] : [button.title || button.textContent]
        })""")
        if covered:
            failures[width] = covered
        if shots:
            page.locator(".mast").screenshot(path=shots / f"navigation-{width}.png", animations="disabled")
    assert not failures, failures
    print("PASS all four tabs and search remain clickable with long tenant and account labels", flush=True)


def verify(browser, port, passwords, args):
    tenant, project = helper["bootstrap"](port, *passwords, auth_timeout=120)
    admin = helper["Client"](port, auth_timeout=120).login("organizer", passwords[0])
    member = helper["Client"](port, auth_timeout=120).login("alice", passwords[1])
    api = "/api/teamops/" + tenant
    origin = f"http://127.0.0.1:{port}"
    direct = "/#/team?tenant=" + tenant + "&entry=workload"
    errors, restricted = [], []

    def fresh(user, password, width):
        page = web["workbench"](browser, origin, args.dist.resolve(), user, password, width, errors)
        page.set_default_timeout(30000)
        page.set_default_navigation_timeout(120000)
        return page

    def capture(page, name):
        layout(page)
        if args.screenshots:
            page.screenshot(path=args.screenshots / (name + ".png"), animations="disabled")

    lead = fresh("organizer", passwords[0], 1366)
    lead.goto("/#/")
    expect(lead.get_by_test_id("personal-home")).to_be_visible()
    button(lead.locator(".project-topbar"), "团队工作台").click()
    expect(button(lead.locator(".nav-bar"), "今日")).to_have_attribute("aria-current", "page")
    panel = open_board(lead)
    expect(panel.locator("button.person").filter(has_text="陈静")).to_contain_text("未见在手任务")
    expect(panel.get_by_label("查找分工成员")).to_be_visible()
    capture(lead, "empty")
    print("PASS empty project opens the roster without expanding a hidden panel", flush=True)

    due = (datetime.now(UTC) + timedelta(days=3)).isoformat()
    task = admin.call(api + "/tasks", approved(title=TITLE, projectId=project, owner="alice",
                      reviewer="organizer", dueAt=due, criteria="按地区核对合计"))["task"]
    path = api + "/tasks/" + task["id"] + "/actions"
    claimed = member.call(path, approved(action="CLAIM", version=task["version"]))["task"]
    member.call(path, approved(action="PROGRESS", version=claimed["version"],
                               note="已完成三地核验，华南数据待确认", progress=68))
    # Alice can see this as reviewer. It does not require her attention
    # before submission, so it must be absent from the personal scope.
    admin.call(api + "/tasks", approved(title=REVIEW_LATER, projectId=project, owner="organizer",
                                        reviewer="alice", dueAt=due, criteria="核对统计范围"))
    invite = admin.call("/api/auth/invitations", dict(username="lin", reset=False))
    helper["Client"](port, auth_timeout=120).call("/api/auth/accept-invite",
                                                 dict(token=invite["token"], password=secrets.token_urlsafe(32)))
    admin.call(api + "/members", approved(username="lin", displayName="李林", role="MEMBER",
                                          unitId="", enabled=True, version=0))
    second = admin.call(api + "/projects", approved(name="采购计划", owner="organizer", memberIds=["lin"]))
    admin.call(api + "/tasks", approved(title=OTHER, owner="lin", projectId=second["id"],
                                        criteria="逐项核对", dueAt=due))
    member.call(api + "/workload", expect=403)
    member.call(api + "/workload/tasks", expect=403)
    assert member.call(api + "/tasks")["total"] == 2
    assert member.call(api + "/tasks?mine=true")["total"] == 1
    lead.context.close()

    lead = fresh("organizer", passwords[0], 1366)
    staff = fresh("alice", passwords[1], 1366)
    staff.on("request", lambda r: restricted.append(urlsplit(r.url).path)
             if "/workload" in urlsplit(r.url).path and "/api/teamops/" in r.url else None)
    home = origin + "/#/team?tenant=" + tenant
    lead.goto(direct)
    for width in (None, 1366, 360):
        if width:
            lead.set_viewport_size({"width": width, "height": 840})
            button(lead.locator(".nav-bar"), "今日").click()
            expect(lead).to_have_url(home)
            expect(lead.locator("main.frame h1")).to_have_text("团队进展")
            expect(lead.locator("section.today")).to_be_visible()
            expect(lead.get_by_test_id("today-workload-link")).to_be_visible()
            expect(lead.get_by_test_id("team-tasks-home")).to_have_count(0)
            expect(button(lead, "查看我的任务")).to_have_count(0)
            expect(lead.locator("section.workload, button.person")).to_have_count(0)
            capture(lead, f"manager-today-{width}")
            if width == 1366:
                weekly(lead, mine=False)
        panel = open_board(lead, direct=width is None, from_today=width == 360)
        expect(lead).to_have_url(origin + direct)
        expect(lead.locator(".current-role")).to_have_text("组织管理员")
        expect(panel).to_contain_text(TITLE)
        expect(panel).to_contain_text(OTHER)
        expect(panel).to_contain_text("68%")
        expect(lead.locator(".listing button.task:visible")).to_have_count(0)
        capture(lead, f"manager-{width or 'direct'}")
        person = panel.locator("button.person").filter(has_text="陈静")
        person.click()
        expect(person).to_have_attribute("aria-pressed", "true")
        expect(panel).to_contain_text(TITLE)
        expect(panel).not_to_contain_text(OTHER)
        expect(panel).not_to_contain_text(REVIEW_LATER)
        expect(button(panel, "安排新任务")).to_be_visible()
        if width == 360:
            queue = panel.get_by_role("region", name="陈静的任务", exact=True)
            expect(queue).to_be_focused()
            capture(lead, "manager-person-360")
            button(queue, "返回团队").click()
            expect(person).to_be_focused()
            expect(person).to_have_attribute("aria-pressed", "false")
        if width == 1366:
            with lead.expect_request(lambda r: r.url.endswith("/brief") and r.method == "POST") as draft:
                button(panel, "生成个人日报").click()
            assert draft.value.post_data_json["owner"] == "alice"
            expect(lead.locator(".brief .response")).to_contain_text(TITLE)
            button(lead, "关闭回答").click()

    staff.goto("/#/team")
    member_home(staff)
    weekly(staff, mine=True)
    button(staff, "快速查找").click()
    staff.get_by_label("查找团队工作").fill("团队分工")
    expect(staff.locator(".finder .choice strong")).to_have_text(["搜索相关任务"])
    staff.keyboard.press("Escape")
    expect(staff.locator(".finder")).not_to_be_visible()
    for width in (1366, 360):
        staff.set_viewport_size({"width": width, "height": 840})
        staff.get_by_role("link", name="个人工作台", exact=True).click()
        expect(staff.get_by_test_id("personal-home")).to_be_visible()
        expect(staff.get_by_test_id("personal-work")).to_be_visible()
        expect(staff.get_by_test_id("personal-focus")).to_be_visible()
        staff.goto(direct)
        expect(staff).to_have_url(home)
        member_home(staff)
        capture(staff, f"member-{width}")
        toggle_mine(staff, api, True)
        toggle_mine(staff, api, False)
        state = staff.get_by_label("按任务状态筛选")
        state.select_option("IN_PROGRESS")
        expect(state).to_have_value("IN_PROGRESS")
        expect(staff.locator(".listing")).to_contain_text(TITLE)
        expect(staff.locator(".listing")).not_to_contain_text(REVIEW_LATER)
        state.select_option("OPEN")
        member_home(staff)
        button(staff, "决策记录").click()
        expect(staff.locator("main.frame h1")).to_have_text("决策记录")
        layout(staff)
        button(staff, "返回团队任务").click()
        member_home(staff)
    # A stale entry must not swallow the authorized task carried by the same bookmark.
    staff.goto(direct + "&task=" + task["id"])
    expect(staff).to_have_url(home + "&task=" + task["id"])
    detail = staff.get_by_role("dialog", name="任务详情", exact=True)
    expect(detail).to_contain_text(TITLE)
    staff.keyboard.press("Escape")
    expect(detail).not_to_be_visible()
    member_home(staff)
    assert not restricted, restricted
    print("PASS direct link, top navigation, 1366/360, manager drill-down and member isolation", flush=True)

    # The tenant role remains MEMBER. Only project ownership changes, on this same page.
    refresh = button(staff, "刷新团队数据")
    admin.call(api + "/projects", approved(id=project, name="验收项目", owner="alice",
                                           memberIds=["alice", "organizer"], version=1))
    refresh.click()
    expect(button(staff.locator(".nav-bar"), "团队分工")).to_be_visible()
    button(staff.locator(".nav-bar"), "今日").click()
    expect(staff.locator("main.frame h1")).to_have_text("团队进展")
    panel = open_board(staff, from_today=True)
    expect(panel).to_contain_text(TITLE)
    expect(panel).not_to_contain_text(OTHER)
    expect(panel.locator("button.person")).to_have_count(2)
    expect(panel).not_to_contain_text("李林")
    expect(staff.locator(".current-role")).to_have_text("项目负责人")
    member.call(api + "/workload?projectId=" + second["id"], expect=403)
    member.call(api + "/workload/tasks?projectId=" + second["id"], expect=403)
    capture(staff, "project-owner")
    # The same employee does not inherit the project from a different organization.
    other = admin.call("/api/teamops/tenants", approved(name="另一团队"))["id"]
    admin.call("/api/teamops/" + other + "/members", approved(username="alice", displayName="陈静",
               role="MEMBER", unitId="", enabled=True, version=0))
    other_home = origin + "/#/team?tenant=" + other
    staff.goto(other_home + "&entry=workload")
    expect(staff.locator(".tenant-picker")).to_contain_text("另一团队")
    expect(staff).to_have_url(other_home)
    expect(staff.locator("main.frame h1")).to_have_text("团队任务")
    expect(staff.locator("section.workload")).to_have_count(0)
    expect(button(staff.locator(".nav-bar"), "团队分工")).to_have_count(0)
    expect(staff.locator("main.frame")).not_to_contain_text(TITLE)
    expect(staff.locator("main.frame")).not_to_contain_text(REVIEW_LATER)
    assert not any(path.startswith("/api/teamops/" + other + "/workload") for path in restricted)
    staff.goto(direct)
    panel = open_board(staff, direct=True)
    expect(panel).to_contain_text(TITLE)
    panel.locator("button.person").filter(has_text="陈静").click()
    with staff.expect_request(lambda r: r.url.endswith("/brief") and r.method == "POST") as draft:
        button(panel, "生成个人日报").click()
    assert draft.value.post_data_json["owner"] == "alice"
    active_report = staff.locator(".brief .response")
    expect(active_report).to_contain_text(TITLE)
    prompt = staff.get_by_label("查询团队进展", exact=True)
    prompt.fill("生成周报")
    with staff.expect_request(lambda r: r.url.endswith("/brief") and r.method == "POST") as report_request:
        prompt.press("Enter")
    assert report_request.value.post_data_json["owner"] == "alice"
    expect(active_report).to_contain_text("周报草稿")
    expect(active_report).to_contain_text(TITLE)
    # Do not close the management report. Revocation must invalidate it, its filters and its roster.
    admin.call(api + "/projects", approved(id=project, name="验收项目", owner="organizer",
                                           memberIds=["alice"], version=2))
    refresh.click()
    expect(staff).to_have_url(home)
    member_home(staff)
    expect(active_report).to_have_count(0)
    expect(staff.locator("#assistant-scope")).to_have_count(0)
    member.call(api + "/workload", expect=403)
    member.call(api + "/workload/tasks", expect=403)
    print("PASS project-only elevation, tenant switch, revocation and return to the member queue", flush=True)
    check_long_names(lead, args.screenshots)
    assert not errors, errors


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, default=helper["DEFAULT_JAR"])
    parser.add_argument("--java", default="java")
    parser.add_argument("--dist", type=Path, default=Path(__file__).resolve().parents[1] / "frontend/dist")
    parser.add_argument("--chromium")
    parser.add_argument("--screenshots", type=Path)
    args = parser.parse_args()
    if not __debug__ or not args.jar.is_file() or not (args.dist / "index.html").is_file():
        parser.error("Build the backend and web client and run without -O")
    if args.screenshots:
        args.screenshots.mkdir(parents=True, exist_ok=True)
    passwords = [secrets.token_urlsafe(32) for _ in range(2)]
    expect.set_options(timeout=30000)
    with tempfile.TemporaryDirectory(prefix="teamops-entry-") as root:
        with helper["backend"](args.java, args.jar.resolve(), Path(root), passwords[0]) as port, sync_playwright() as pw:
            with pw.chromium.launch(executable_path=args.chromium) as browser:
                verify(browser, port, passwords, args)


if __name__ == "__main__":
    main()
