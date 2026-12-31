"""Verify that a personal workbench can install, pair and manage the standard desktop helper.

Requires Linux amd64, OpenSSL, Java 21, Playwright Chromium and the trusted generic ZIP from
package-teamops-device.py --target linux-amd64. Pass --packages pointing to its release directory
and --desktop-python pointing to a Python 3.12 environment with desktop-browser-requirements.txt.
Uses temporary HOME, XDG settings, TLS and H2. No corporate tools, website automation or sends.
"""
import argparse
from contextlib import contextmanager
from datetime import datetime
from zoneinfo import ZoneInfo
from hashlib import file_digest
import json
import os
from pathlib import Path
import runpy
import secrets
import tempfile
from urllib.parse import urlsplit
from zipfile import ZipFile

from playwright.sync_api import expect, sync_playwright

HERE = Path(__file__).resolve().parent
auto = runpy.run_path(str(HERE / "verify-teamops-autostart.py"))
device, web, button = auto["device"], auto["web"], auto["button"]
post, approved, click = device["post"], device["approved"], device["click_post"]
TARGET = "databuddy-local-agent-linux-amd64.zip"
MEETINGS = "读取专用文件夹中的会议转写"
BROWSER = "在本机独立浏览器操作网页"
PERSONAL = "/api/teamops/personal/devices"


def read(client, path):
    response = client.get(path)
    assert response.ok, (path, response.status)
    return response.json()


def fits(page, element):
    # Wait for the actual drawer transition and control hit-testing, without submitting it.
    element.click(trial=True)
    web["fits"](page)
    box = element.evaluate("""el => {
        const b = el.getBoundingClientRect()
        return [el.clientWidth, el.scrollWidth, b.left, b.right, innerWidth]
    }""")
    width, content, left, right, viewport = box
    assert width and content <= width + 1 and left >= -1 and right <= viewport + 1, box


def open_settings(page, shots=None, name=None):
    entry = button(page, "桌面助手")
    expect(entry).to_be_visible()
    fits(page, entry)
    entry.focus()
    expect(entry).to_be_focused()
    if shots and name:
        page.screenshot(path=shots / (name + ".png"), animations="disabled")
    entry.press("Enter")
    drawer = page.get_by_role("dialog", name="桌面助手", exact=True)
    expect(button(drawer, "刷新助手状态")).to_be_visible()
    return drawer


def close_settings(page, drawer):
    page.keyboard.press("Escape")
    expect(drawer).not_to_be_visible()


@contextmanager
def download(page, drawer, args, root, cert, path):
    link = drawer.get_by_role("link", name="下载 Linux x64", exact=True)
    expected = path + "/packages/linux-amd64"
    expect(link).to_have_attribute("href", expected)
    fits(page, link)
    if args.screenshots:
        link.scroll_into_view_if_needed()
        page.screenshot(path=args.screenshots / f"install-{page.viewport_size['width']}.png",
                        animations="disabled", mask=[drawer.locator(".address")])
    with page.expect_download() as event:
        link.click()
    archive = event.value
    assert archive.suggested_filename == TARGET and urlsplit(archive.url).path == expected
    with archive.path().open("rb") as stream, (args.packages / TARGET).open("rb") as original:
        assert file_digest(stream, "sha256").digest() == file_digest(original, "sha256").digest()
    # Execute only the bytes verified against the local trusted test release.
    release = root / "release"
    with ZipFile(archive.path()) as package:
        for filename in ("local-agent", "Start.sh", "install.py", "runtime.pyz"):
            package.extract(filename, release)
    for filename in ("local-agent", "Start.sh"):
        (release / filename).chmod(0o700)
    desk = auto["Desktop"](root, release / "local-agent", cert)
    desk.agent = release / "Start.sh"
    desk.env["DATABUDDY_DESKTOP_PYTHON"] = str(args.desktop_python.absolute())
    try:
        yield desk
    finally:
        if desk.marker.exists():
            desk.agent = release / "local-agent"
            desk.command("pause")


def pair(page, drawer, desk, origin, path, other):
    expect(drawer.get_by_role("radio", name="本机 WeLink CLI", exact=True)).to_be_checked()
    drawer.get_by_role("radio", name="转写文件夹", exact=True).check()
    code = device["issue_code"](page, drawer, path, "EXPORT")
    fits(page, drawer.locator(".pairing-code"))
    with auto["start"](desk) as (child, prompt, transcript):
        prompt("HTTPS 地址", origin)
        prompt("设备名称", "验收专用办公电脑")
        prompt("一次性配对码", code)
        prompt("YES", "YES")
        prompt("等待网页确认配对")
        saved = json.loads((desk.profile / "device.dat").read_text())
        assert saved["unified"] and saved["secret"].encode() not in transcript and code.encode() not in transcript
        button(drawer, "刷新助手状态").click()
        item, = read(page.request, path)["devices"]
        assert item["state"] == "PENDING" and item["id"] == saved["deviceId"]
        expect(drawer.locator(".fingerprint")).to_have_text(item["fingerprint"])
        expect(drawer.get_by_label(MEETINGS)).not_to_be_checked()
        expect(drawer.get_by_label(BROWSER)).not_to_be_checked()
        approve = button(drawer, "确认配对")
        expect(approve).to_be_disabled()
        device_path = path + "/" + item["id"]
        assert other.post(device_path + "/approve", data=dict(confirmed=True, fingerprint=item["fingerprint"],
                                                               grants=item["grants"])).status == 403
        drawer.get_by_label("我已核对设备指纹").check()
        click(page, approve, device_path + "/approve")
        prompt("已在后台运行")
        assert child.wait(timeout=15) == 0
    desk.agent = desk.agent.parent / "local-agent"
    desk.check_entry(code, saved["secret"])
    auto["wait_for"](lambda: read(page.request, device_path + "/notifications")["supported"], "device polling")
    button(drawer, "刷新助手状态").click()
    expect(drawer.get_by_text("在线", exact=True)).to_be_visible()
    expect(drawer.get_by_text("在其他电脑安装桌面助手", exact=True)).to_have_count(0)
    expect(button(drawer, "配对另一台电脑")).not_to_be_visible()
    expect(drawer.get_by_role("link", name="下载 Linux x64", exact=True)).not_to_be_visible()
    expect(button(drawer, "开启桌面提醒")).to_be_visible()
    item, = read(page.request, path)["devices"]
    assert item["state"] == "ACTIVE" and item["online"] and item["grants"]["browser"] is False
    assert item["capabilities"] == [] and item["grants"]["meetings"] is False
    return device_path


def change(page, drawer, path, enabled):
    checkbox = drawer.get_by_label(MEETINGS)
    checkbox.set_checked(enabled)
    save = button(drawer, "保存权限")
    fits(page, save)
    click(page, save, path + "/permissions")
    expect(save).not_to_be_visible()
    item, = read(page.request, path.rsplit("/", 1)[0])["devices"]
    assert path.endswith("/" + item["id"]) and item["grants"]["meetings"] == enabled
    assert not item["grants"]["browser"] and not item["grants"]["send"]
    expect(checkbox).to_be_checked(checked=enabled)


def check_notification_shortcut(page):
    url = page.url
    contents = "尚未提交的报告内容 " + secrets.token_hex(6)
    button(page, "场景起草").click()
    scene = page.get_by_role("dialog", name="场景起草", exact=True)
    notes = scene.get_by_label("本次工作内容", exact=True)
    notes.fill(contents)
    button(scene, "开启桌面提醒").click()
    drawer = page.get_by_role("dialog", name="桌面助手", exact=True)
    expect(scene).not_to_be_visible()
    fits(page, button(drawer, "开启桌面提醒"))
    expect(drawer.get_by_label(MEETINGS)).to_be_checked()
    close_settings(page, drawer)
    button(page, "场景起草").click()
    expect(notes).to_have_value(contents)
    page.keyboard.press("Escape")
    expect(scene).not_to_be_visible()
    assert page.url == url
    print("PASS notification shortcut is actionable, preserving the unsubmitted scene draft", flush=True)


def create_team(admin, name):
    tenant = post(admin, "/api/teamops/tenants", approved(name=name))["id"]
    base = "/api/teamops/" + tenant
    # Permission to import comes from the team, never from pairing. The organizer
    # keeps ownership of the project so membership can be removed during this test.
    post(admin, base + "/members", approved(username="alice", displayName="陈静", role="LEADER",
                                             unitId="", enabled=True, version=0))
    project = post(admin, base + "/projects", approved(name=name + "项目", owner="organizer",
                                                        memberIds=["alice"]))["id"]
    return base, project


def same_device(client, paths, original, meetings):
    grants = None
    for path in paths:
        current, = read(client, path + "/summary")
        assert current["state"] == "ACTIVE" and current["online"]
        assert current["id"] == original["id"] and current["fingerprint"] == original["fingerprint"]
        assert current["grants"]["meetings"] is meetings
        assert not current["grants"]["browser"] and not current["grants"]["send"]
        if grants is not None:
            assert current["grants"] == grants
        grants = current["grants"]
        expected = {"LIST"} if path == PERSONAL else {"LIST", "IMPORT"}
        assert set(current["capabilities"]) == (expected if meetings else set())


def assert_jobs(client, path, expected):
    jobs = read(client, path)["jobs"]
    assert {job["id"] for job in jobs} == set(expected)
    assert all(job["state"] == "SUCCEEDED" for job in jobs)
    assert all("text" not in meeting for job in jobs for meeting in job.get("meetings") or [])


def create_export(exports, day, title):
    source = dict(id="meeting-" + day, title=title, heldAt=day + "T10:00:00+08:00",
                  text="陈静：会议正文 " + secrets.token_hex(8))
    (exports / (source["id"] + ".json")).write_text(json.dumps(source, ensure_ascii=False), encoding="utf-8")
    return source


def list_meetings(page, drawer, item, source):
    drawer.get_by_label("会议日期").fill(source["heldAt"][:10])
    listing = click(page, button(drawer, "获取会议列表"), item + "/jobs").json()["id"]
    expect(drawer.locator(".source")).to_contain_text(source["title"], timeout=25000)
    return listing


def import_draft(page, admin, drawer, item, project, source):
    base, _ = item.rsplit("/devices/", 1)
    listing = list_meetings(page, drawer, item, source)
    button(drawer.locator(".source"), "导入转写").click()
    drawer.get_by_label("关联项目").select_option(project)
    generate = button(drawer, "生成私密草稿")
    expect(generate).to_be_disabled()
    drawer.get_by_label("我已获得转写内容的导入授权").check()
    response = click(page, generate, item + "/jobs")
    payload = response.request.post_data_json
    assert payload["kind"] == "IMPORT" and payload["listJobId"] == listing
    assert payload["meetingId"] == source["id"] and payload["consent"] and not payload["allowModel"]
    expect(button(drawer, "打开草稿")).to_be_visible(timeout=25000)
    meeting, = read(page.request, base + "/meetings")["items"]
    detail = base + "/meetings/" + meeting["id"]
    draft = read(page.request, detail)
    assert draft["status"] == "DRAFT" and draft["projectId"] == project
    assert source["text"][-16:] in json.dumps(draft["segments"])
    assert not read(admin, base + "/meetings")["total"] and admin.get(detail).status == 403
    assert not read(page.request, base + "/tasks")["total"]
    return listing, response.json()["id"]


def revoke(page, drawer, item):
    drawer.locator("summary").filter(has_text="设备管理").click()
    button(drawer, "撤销授权").click()
    click(page, button(drawer, "确认撤销"), item + "/revoke")
    expect(button(drawer, "生成配对码")).to_be_visible()


def check_business_switch(page, alpha, beta, source_a, source_b):
    # Keep the shared computer, switch only the work history. The personal
    # view must never inherit the last team tab's import results.
    page.bring_to_front()
    drawer = open_settings(page)
    expect(button(drawer, "打开草稿")).to_have_count(0)
    button(drawer, "团队工作 · 导入会议与管理 Agent 授权").click()
    work = drawer.get_by_role("combobox", name="工作组织")
    for base, visible, hidden in ((alpha, source_a, source_b), (beta, source_b, source_a)):
        work.select_option(base.rsplit("/", 1)[1])
        expect(drawer).to_contain_text(visible["heldAt"][:10])
        expect(drawer).not_to_contain_text(hidden["heldAt"][:10])
        button(drawer, "查看列表").click()
        expect(drawer.locator(".source")).to_contain_text(visible["title"])
        expect(drawer).not_to_contain_text(hidden["title"])
        expect(button(drawer, "打开草稿")).to_be_visible()
        expect(drawer.get_by_label(MEETINGS)).to_be_checked()
        expect(button(drawer, "生成配对码")).not_to_be_visible()
    button(drawer, "返回个人操作").click()
    expect(work).to_have_count(0)
    expect(button(drawer, "打开草稿")).to_have_count(0)
    expect(drawer).to_contain_text("2026-05-13")
    close_settings(page, drawer)


def check_team_reuse(page, admin, exports, personal_job, errors):
    original, = read(page.request, PERSONAL)["devices"]
    pair_requests = []
    page.context.on("request", lambda req: pair_requests.append(req.url)
                    if req.method == "POST" and req.url.endswith(("/pairing", "/quick-pair")) else None)
    alpha, project_a = create_team(admin, "研发团队")
    beta, project_b = create_team(admin, "产品团队")
    a, b = alpha + "/devices", beta + "/devices"
    paths = PERSONAL, a, b
    private, first, second = (path + "/" + original["id"] for path in paths)
    same_device(page.request, paths, original, True)
    for path in paths:
        other = read(admin, path)
        assert not other["devices"] and not other["jobs"]
        assert admin.get(path + "/" + original["id"] + "/notifications").status == 403
    assert_jobs(page.request, PERSONAL, [personal_job])
    assert_jobs(page.request, a, [])
    assert_jobs(page.request, b, [])
    personal = open_settings(page)
    expect(personal.get_by_label("配对范围")).to_have_count(0)
    expect(personal.get_by_label(MEETINGS)).to_be_checked()
    close_settings(page, personal)

    # A new tab shares the employee's login and confirmed device choice. The
    # personal draft stays open in the first tab throughout both team operations.
    team = page.context.new_page()
    team.set_default_timeout(15000)
    team.on("pageerror", lambda error: errors.append(str(error)))
    team.goto("/#/team?tenant=" + alpha.rsplit("/", 1)[1])
    picker = button(team, "切换组织")
    expect(picker).to_contain_text("研发团队")
    drawer = open_settings(team)
    expect(button(drawer, "生成配对码")).not_to_be_visible()
    source_a = create_export(exports, "2026-05-14", "研发评审")
    jobs_a = import_draft(team, admin, drawer, first, project_a, source_a)
    close_settings(team, drawer)
    picker.click()
    team.get_by_role("menuitem").filter(has_text="产品团队").click()
    expect(picker).to_contain_text("产品团队")
    drawer = open_settings(team)
    expect(drawer).not_to_contain_text(source_a["title"])
    expect(button(drawer, "打开草稿")).to_have_count(0)
    # A valid device and current project do not make another organization's
    # previously listed meeting an admissible source for an import.
    stale = approved(kind="IMPORT", projectId=project_b, unitId="", meetingId=source_a["id"],
                     listJobId=jobs_a[0], consent=True, allowModel=False)
    assert team.request.post(second + "/jobs", data=stale).status in (403, 409)
    assert_jobs(page.request, b, [])
    source_b = create_export(exports, "2026-05-15", "产品发布会")
    jobs_b = import_draft(team, admin, drawer, second, project_b, source_b)
    assert_jobs(page.request, a, jobs_a)
    assert_jobs(page.request, b, jobs_b)
    assert_jobs(page.request, PERSONAL, [personal_job])
    for path in paths:
        assert_jobs(admin, path, [])
    print("PASS shared fingerprint, two teams, real LIST and IMPORT, isolated histories and private drafts", flush=True)
    check_business_switch(page, alpha, beta, source_a, source_b)
    team.bring_to_front()
    print("PASS switching business histories on the personal page did not change the selected computer", flush=True)

    post(admin, alpha + "/members", approved(username="alice", displayName="陈静", role="LEADER",
                                             unitId="", enabled=False, version=1))
    assert page.request.get(a).status == 403
    assert page.request.post(first + "/jobs", data=approved(kind="LIST", date="2026-05-16")).status == 403
    assert ["/api/teamops/" + row["id"] for row in read(page.request, "/api/teamops/tenants")] == [beta]
    same_device(page.request, (PERSONAL, b), original, True)
    after = create_export(exports, "2026-05-16", "退组后工作例会")
    next_job = list_meetings(team, drawer, second, after)
    assert_jobs(page.request, b, [*jobs_b, next_job])
    assert_jobs(page.request, PERSONAL, [personal_job])
    change(team, drawer, second, False)
    same_device(page.request, (PERSONAL, b), original, False)
    assert page.request.post(private + "/jobs", data=approved(kind="LIST", date="2026-05-16")).status == 403
    close_settings(team, drawer)
    team.close()
    personal = open_settings(page)
    expect(personal.get_by_label(MEETINGS)).not_to_be_checked()
    change(page, personal, private, True)
    same_device(page.request, (PERSONAL, b), original, True)
    own = create_export(exports, "2026-05-17", "个人复盘会")
    own_job = list_meetings(page, personal, private, own)
    assert_jobs(page.request, PERSONAL, [personal_job, own_job])
    assert_jobs(page.request, b, [*jobs_b, next_job])
    revoke(page, personal, private)
    for path in (PERSONAL, b):
        assert not any(row["state"] == "ACTIVE" for row in read(page.request, path)["devices"])
    assert page.request.post(second + "/jobs", data=approved(kind="LIST", date="2026-05-17")).status == 403
    assert not pair_requests
    close_settings(page, personal)
    print("PASS membership removal blocked only one team, continued personal/team execution and global grant/revoke", flush=True)
    return a, b


def verify_private_reads(page, goal, draft, job_id):
    # Explicit read intents stay off the model path and need no Studio team.
    panel = page.get_by_role("region", name="个人工作查询", exact=True)
    requested = []
    def capture(req):
        if req.method == "POST" and "/api/teamops/" in req.url:
            requested.append(req)
    page.on("request", capture)
    try:
        goal.fill("2026-05-13有哪些会议")
        button(page, "直接查询").click()
        expect(panel).to_contain_text("个人日程验收", timeout=25000)
        expect(panel.get_by_role("combobox")).to_have_count(0)
        fits(page, button(panel, "刷新"))
        assert_jobs(page.request, PERSONAL, [job_id])
        assert any(req.url.endswith("/personal/agenda/day") for req in requested)
        button(panel, "关闭").click()
        goal.fill("我有哪些 WeTask 待办")
        with page.expect_request(lambda req: req.url.endswith("/my-wetask-inbox")) as feed:
            button(page, "直接查询").click()
        assert "tenantId" not in feed.value.post_data_json
        expect(panel).to_contain_text("还没有可用的 WeTask 待办来源")
        expect(panel.get_by_role("combobox")).to_have_count(0)
        assert not any(req.url.endswith(("/brief", "/assistant")) for req in requested)
        button(panel, "关闭").click()
        goal.fill(draft)
    finally:
        page.remove_listener("request", capture)
    print("PASS personal queries reused the selected computer and private LIST without any team or duplicate job", flush=True)


def verify_calendar(page, exports):
    today = datetime.now(ZoneInfo("Asia/Shanghai")).date().isoformat()
    source = create_export(exports, today, "今日交付会" + "个人数据验证" * 16)
    entry = button(page, "我的会议")
    fits(page, entry)
    entry.focus()
    expect(entry).to_be_focused()
    entry.press("Enter")
    drawer = page.get_by_role("dialog", name="我的会议", exact=True)
    expect(drawer).to_contain_text(source["title"], timeout=25000)
    expect(drawer).not_to_contain_text(source["text"])
    expect(drawer.get_by_label("日期", exact=True)).to_have_value(today)
    expect(drawer.get_by_role("combobox")).to_have_count(0)
    fits(page, button(drawer, "刷新"))
    assert drawer.evaluate("e => e.scrollWidth <= e.clientWidth + 1")
    close_settings(page, drawer)


def verify(args, root, cert, origin, browser, password):
    errors = []
    def workbench(actor, secret, width):
        page = web["workbench"](browser, origin, args.dist.resolve(), actor, secret, width, errors)
        page.on("response", lambda response: errors.append(response.status) if response.status >= 500 else None)
        page.goto("/#/")
        return page

    lead = workbench("organizer", password, 1360)
    invite = post(lead.request, "/api/auth/invitations", dict(username="alice", reset=False))
    employee = secrets.token_urlsafe(32)
    with browser.new_context(base_url=origin) as guest:
        assert guest.request.get(PERSONAL + "/packages/linux-amd64").status == 401
        post(guest.request, "/api/auth/accept-invite", dict(token=invite["token"], password=employee))
    page = workbench("alice", employee, 360)
    assert not read(page.request, "/api/teamops/tenants")
    goal = page.get_by_label("个人工作目标", exact=True)
    draft = "暂不提交的私人草稿 " + secrets.token_hex(6)
    goal.fill(draft)
    start = page.url
    personal = open_settings(page, args.screenshots, "personal-home")
    with download(page, personal, args, root / "private", cert, PERSONAL) as desk:
        item = pair(page, personal, desk, origin, PERSONAL, lead.request)
        change(page, personal, item, True)
        # Verify an actual round trip to this specific helper, not just the "online" chip.
        fixture = desk.profile / "exports" / "2026-05-13_1000_个人日程验收.txt"
        marker = secrets.token_hex(8)
        fixture.write_text("私密正文 " + marker, encoding="utf-8")
        personal.get_by_label("会议日期").fill("2026-05-13")
        request = click(page, button(personal, "获取会议列表"), item + "/jobs").json()
        expect(personal.locator(".source")).to_contain_text("个人日程验收", timeout=25000)
        expect(button(personal, "导入转写")).to_have_count(0)
        jobs = read(page.request, PERSONAL)["jobs"]
        assert len(jobs) == 1 and jobs[0]["id"] == request["id"] and jobs[0]["state"] == "SUCCEEDED"
        assert marker not in json.dumps(jobs)
        close_settings(page, personal)
        expect(goal).to_have_value(draft)
        assert page.url == start and not read(page.request, "/api/teamops/tenants")
        assert not read(page.request, "/api/projects") and not read(lead.request, PERSONAL)["devices"]
        print("PASS no membership, personal download and standard install, grants, 360px and unsent draft", flush=True)

        verify_private_reads(page, goal, draft, request["id"])
        a, b = check_team_reuse(page, lead.request, desk.profile / "exports", request["id"], errors)
        expect(goal).to_have_value(draft)
        assert page.url == start

    lead.reload()
    lead.get_by_label("个人工作目标", exact=True).fill(draft)
    button(lead.locator(".project-shell.is-landing"), "准备草稿").click()
    composer = lead.get_by_label("向 Agent 发送消息", exact=True)
    expect(composer).to_have_value(draft)
    start = lead.url
    drawer = open_settings(lead, args.screenshots, "personal-project")
    with download(lead, drawer, args, root / "organization", cert, PERSONAL) as desktop:
        item = pair(lead, drawer, desktop, origin, PERSONAL, page.request)
        current, = read(lead.request, PERSONAL)["devices"]
        assert not any(row["id"] == current["id"] for row in read(page.request, b)["devices"])
        change(lead, drawer, item, True)
        close_settings(lead, drawer)
        assert lead.url == start
        same_device(lead.request, (PERSONAL, a, b), current, True)
        expect(composer).to_have_value(draft)
        verify_calendar(lead, desktop.profile / "exports")
        check_notification_shortcut(lead)
        expect(composer).to_have_value(draft)
        lead.set_viewport_size(dict(width=360, height=840))
        mobile = open_settings(lead, args.screenshots, "personal-mobile")
        expect(mobile.get_by_label(MEETINGS)).to_be_checked()
        close_settings(lead, mobile)
        verify_calendar(lead, desktop.profile / "exports")
        assert len(read(lead.request, PERSONAL)["jobs"]) == 1
        print("PASS personal calendar in desktop and 360px layouts, one LIST with two current teams", flush=True)
        expect(composer).to_have_value(draft)
        assert lead.url == start
        lead.set_viewport_size(dict(width=1360, height=840))
        button(lead.locator(".project-topbar"), "团队工作台").click()
        expect(lead.get_by_role("navigation", name="团队工作台")).to_be_visible()
        picker = button(lead, "切换组织")
        if "产品团队" not in picker.inner_text():
            picker.click()
            lead.get_by_role("menuitem").filter(has_text="产品团队").click()
        expect(picker).to_contain_text("产品团队")
        drawer = open_settings(lead)
        expect(drawer.get_by_label(MEETINGS)).to_be_checked()
        expect(button(drawer, "生成配对码")).not_to_be_visible()
        change(lead, drawer, b + "/" + current["id"], False)
        same_device(lead.request, (PERSONAL, a, b), current, False)
        close_settings(lead, drawer)
        lead.get_by_role("link", name="个人工作台", exact=True).click()
        lead.locator('.day-home[data-testid="personal-home"]').wait_for()
        button(lead, "我的项目").click()
        projects = lead.get_by_role("region", name="个人项目", exact=True)
        projects.locator(".project-card-main").filter(has=lead.get_by_text("个人空间", exact=True)).click()
        expect(composer).to_have_value(draft)
        drawer = open_settings(lead)
        expect(drawer.get_by_label(MEETINGS)).not_to_be_checked()
        revoke(lead, drawer, item)
        for path in (PERSONAL, a, b):
            assert not any(row["state"] == "ACTIVE" for row in read(lead.request, path)["devices"])
        close_settings(lead, drawer)
        expect(composer).to_have_value(draft)
        assert not errors, errors
        print("PASS project draft, one shared pairing, team permission change, personal revoke and account isolation", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", default="java")
    parser.add_argument("--jar", type=Path, default=web["helpers"]["DEFAULT_JAR"])
    parser.add_argument("--dist", type=Path, default=HERE.parent / "frontend" / "dist")
    parser.add_argument("--chromium")
    parser.add_argument("--packages", type=Path, required=True)
    parser.add_argument("--desktop-python", type=Path, required=True)
    parser.add_argument("--screenshots", type=Path, help="Optional non-sensitive synthetic UI checks")
    args = parser.parse_args()
    if not __debug__ or not all(path.is_file() for path in (args.jar, args.dist / "index.html", args.packages / TARGET,
                                                            args.packages / "SHA256SUMS", args.desktop_python)):
        parser.error("Provide the built app, generic Linux amd64 release, desktop Python, and run without -O")
    if args.screenshots:
        args.screenshots.mkdir(parents=True, exist_ok=True)
    expect.set_options(timeout=15000)
    with tempfile.TemporaryDirectory(prefix="personal-desktop-") as tmp:
        root = Path(tmp)
        cert, pin = device["configure"](root, args.packages)
        os.environ["NODE_EXTRA_CA_CERTS"] = str(cert)
        password = secrets.token_urlsafe(32)
        with web["backend"](args.java, args.jar.resolve(), root, password) as port, sync_playwright() as pw:
            with pw.chromium.launch(executable_path=args.chromium,
                                    args=["--ignore-certificate-errors-spki-list=" + pin]) as browser:
                verify(args, root, cert, f"https://127.0.0.1:{port}", browser, password)


if __name__ == "__main__":
    main()
