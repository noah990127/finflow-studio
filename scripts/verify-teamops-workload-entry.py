"""Exercise the visible 团队分工 entry and deep link in a production build.

Requires the packaged Java 21 JAR, built Vue app and Playwright Chromium.
Only the disposable loopback server is used. No external integrations.
"""
import argparse
from datetime import datetime, UTC, timedelta
from pathlib import Path
import runpy
import secrets
import tempfile
from urllib.parse import urlsplit

from playwright.sync_api import expect, sync_playwright

day = runpy.run_path(str(Path(__file__).resolve().with_name("verify-teamops-day.py")))
web, helper, approved, button = (day[key] for key in ("web", "helper", "approved", "button"))
TITLE = "按区域核对回款差异和异常名单"
OTHER = "整理采购明细"


def layout(page):
    web["fits"](page)
    overflow = page.evaluate("""() => [...document.querySelectorAll(
        '.mast, .nav-bar, .nav-bar nav, .frame, .workload, .listing'
    )].filter(el => el.scrollWidth > el.clientWidth + 1).map(el => el.className || el.tagName)""")
    assert not overflow, (page.viewport_size, overflow)


def open_board(page, *, direct=False):
    nav = page.get_by_role("navigation", name="团队工作台", exact=True)
    entry = button(nav, "团队分工")
    # Clicking alone auto-scrolls hidden tabs into view and would miss the regression.
    expect(entry).to_be_in_viewport(ratio=1)
    if not direct:
        layout(page)
        entry.click()
    expect(page.get_by_role("heading", level=1, name="团队分工", exact=True)).to_be_visible()
    expect(entry).to_have_attribute("aria-current", "page")
    return page.locator('section.workload[aria-label="团队分工"]')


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
    invite = admin.call("/api/auth/invitations", dict(username="lin", reset=False))
    helper["Client"](port, auth_timeout=120).call("/api/auth/accept-invite",
                                                 dict(token=invite["token"], password=secrets.token_urlsafe(32)))
    admin.call(api + "/members", approved(username="lin", displayName="李林", role="MEMBER",
                                          unitId="", enabled=True, version=0))
    second = admin.call(api + "/projects", approved(name="采购计划", owner="organizer", memberIds=["lin"]))
    admin.call(api + "/tasks", approved(title=OTHER, owner="lin", projectId=second["id"],
                                        criteria="逐项核对", dueAt=due))
    member.call(api + "/workload", expect=403)
    assert member.call(api + "/tasks")["total"] == 1
    lead.context.close()

    lead = fresh("organizer", passwords[0], 1366)
    staff = fresh("alice", passwords[1], 1366)
    staff.on("request", lambda r: restricted.append(urlsplit(r.url).path)
             if "/workload" in urlsplit(r.url).path and "/api/teamops/" in r.url else None)
    for page, manager in ((lead, True), (staff, False)):
        page.goto("/#/team")
        expect(button(page.locator(".nav-bar"), "今日")).to_have_attribute("aria-current", "page")
        expect(button(page.locator(".nav-bar"), "团队分工")).to_be_in_viewport()
        page.get_by_role("link", name="个人工作台", exact=True).click()
        expect(page.get_by_test_id("personal-home")).to_be_visible()
        page.goto(direct)
        for width in (None, 1366, 360):
            if width:
                page.set_viewport_size({"width": width, "height": 840})
                button(page.locator(".nav-bar"), "今日").click()
                expect(page).to_have_url(origin + "/#/team?tenant=" + tenant)
            panel = open_board(page, direct=width is None)
            expect(page).to_have_url(origin + direct)
            expect(page.locator(".current-role")).to_have_text("组织管理员" if manager else "成员")
            if manager:
                expect(panel).to_contain_text(TITLE)
                expect(panel).to_contain_text(OTHER)
                expect(panel).to_contain_text("68%")
                capture(page, f"manager-{width or 'direct'}")
                person = panel.locator("button.person").filter(has_text="陈静")
                person.click()
                expect(person).to_have_attribute("aria-pressed", "true")
                expect(panel).to_contain_text(TITLE)
                expect(panel).not_to_contain_text(OTHER)
                expect(button(panel, "安排新任务")).to_be_visible()
                if width == 1366:
                    with page.expect_request(lambda r: r.url.endswith("/brief") and r.method == "POST") as draft:
                        button(panel, "生成个人日报").click()
                    assert draft.value.post_data_json["owner"] == "alice"
                    expect(page.locator(".brief .response")).to_contain_text(TITLE)
                    button(page, "关闭回答").click()
            else:
                expect(panel).to_have_count(0)
                main = page.locator("main.frame")
                expect(main).to_contain_text("当前没有部门或项目管理权限")
                expect(main.locator(".listing")).to_contain_text(TITLE)
                expect(main).not_to_contain_text(OTHER)
                capture(page, f"member-{width or 'direct'}")
                button(main, "组织与成员").click()
                expect(page.get_by_role("heading", level=1, name="组织与成员", exact=True)).to_be_visible()
            layout(page)
    assert not restricted, restricted
    print("PASS direct link, top navigation, 1366/360, manager drill-down and member isolation", flush=True)

    # The tenant role remains MEMBER. Only project ownership changes, on this same page.
    button(staff.locator(".nav-bar"), "团队分工").click()
    scope = staff.get_by_role("region", name="分工可见范围", exact=True)
    expect(scope).to_be_visible()
    refresh = button(staff, "刷新团队数据")
    admin.call(api + "/projects", approved(id=project, name="验收项目", owner="alice",
                                           memberIds=["alice", "organizer"], version=1))
    refresh.click()
    panel = staff.locator("section.workload")
    expect(panel).to_contain_text(TITLE)
    expect(panel).not_to_contain_text(OTHER)
    expect(panel.locator("button.person")).to_have_count(2)
    expect(panel).not_to_contain_text("李林")
    expect(staff.locator(".current-role")).to_have_text("成员")
    member.call(api + "/workload?projectId=" + second["id"], expect=403)
    capture(staff, "project-owner")
    admin.call(api + "/projects", approved(id=project, name="验收项目", owner="organizer",
                                           memberIds=["alice"], version=2))
    refresh.click()
    expect(scope).to_be_visible()
    expect(panel).to_have_count(0)
    expect(staff.locator(".listing")).to_contain_text(TITLE)
    member.call(api + "/workload", expect=403)
    print("PASS a MEMBER sees only their managed project and loses the roster on revocation", flush=True)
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
