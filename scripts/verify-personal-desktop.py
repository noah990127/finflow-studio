"""Verify that a personal workbench can install, pair and manage the standard desktop helper.

Requires Linux amd64, OpenSSL, Java 21, Playwright Chromium and the trusted generic ZIP from
package-teamops-device.py --target linux-amd64. Pass --packages pointing to its release directory
and --desktop-python pointing to a Python 3.12 environment with desktop-browser-requirements.txt.
Uses temporary HOME, XDG settings, TLS and H2. No corporate tools, website automation or sends.
"""
import argparse
from contextlib import contextmanager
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
        change(page, personal, item, False)
        close_settings(page, personal)
        expect(goal).to_have_value(draft)
        assert page.url == start and not read(page.request, "/api/teamops/tenants")
        assert not read(page.request, "/api/projects") and not read(lead.request, PERSONAL)["devices"]
        print("PASS no membership, personal download and standard install, grants, 360px and unsent draft", flush=True)

        tenant = post(lead.request, "/api/teamops/tenants", approved(name="组织设备验收"))["id"]
        base = "/api/teamops/" + tenant
        post(lead.request, base + "/members", approved(username="alice", displayName="陈静", role="MEMBER",
                                                       unitId="", enabled=True, version=0))
        assert not read(page.request, base + "/devices")["devices"]
        private = read(page.request, PERSONAL)["devices"]
        assert len(private) == 1 and item.endswith("/" + private[0]["id"])
        assert not lead.request.get(item + "/notifications").ok
        scopes = open_settings(page)
        selector = scopes.get_by_label("配对范围")
        expect(selector).to_have_value("personal")
        expect(scopes.get_by_label(MEETINGS)).not_to_be_checked()
        expect(button(scopes, "配对另一台电脑")).to_have_count(0)
        selector.select_option(tenant)
        expect(button(scopes, "生成配对码")).to_be_visible()
        expect(scopes.get_by_text("验收专用办公电脑", exact=True)).to_have_count(0)
        selector.select_option("personal")
        expect(scopes.get_by_label(MEETINGS)).not_to_be_checked()
        close_settings(page, scopes)
        expect(goal).to_have_value(draft)
        assert page.url == start
        print("PASS joining a team did not expose, move or remove the private pairing", flush=True)

    lead.reload()
    lead.get_by_label("个人工作目标", exact=True).fill(draft)
    button(lead.locator(".project-manager-panel"), "准备草稿").click()
    composer = lead.get_by_label("向 Agent 发送消息", exact=True)
    expect(composer).to_have_value(draft)
    start = lead.url
    drawer = open_settings(lead, args.screenshots, "personal-project")
    path = base + "/devices"
    with download(lead, drawer, args, root / "organization", cert, path) as desktop:
        item = pair(lead, drawer, desktop, origin, path, page.request)
        change(lead, drawer, item, True)
        close_settings(lead, drawer)
        assert lead.url == start and not read(page.request, path)["devices"]
        expect(composer).to_have_value(draft)
        check_notification_shortcut(lead)
        expect(composer).to_have_value(draft)
        lead.set_viewport_size(dict(width=360, height=840))
        mobile = open_settings(lead, args.screenshots, "personal-mobile")
        expect(mobile.get_by_label(MEETINGS)).to_be_checked()
        close_settings(lead, mobile)
        expect(composer).to_have_value(draft)
        assert lead.url == start
        lead.set_viewport_size(dict(width=1360, height=840))
        button(lead.locator(".project-topbar"), "团队工作台").click()
        expect(lead.get_by_role("navigation", name="团队工作台")).to_be_visible()
        drawer = open_settings(lead)
        expect(drawer.get_by_label(MEETINGS)).to_be_checked()
        expect(button(drawer, "生成配对码")).not_to_be_visible()
        change(lead, drawer, item, False)
        close_settings(lead, drawer)
        lead.get_by_role("link", name="个人工作台", exact=True).click()
        expect(composer).to_have_value(draft)
        drawer = open_settings(lead)
        expect(drawer.get_by_label(MEETINGS)).not_to_be_checked()
        drawer.locator("summary").filter(has_text="设备管理").click()
        button(drawer, "撤销授权").click()
        click(lead, button(drawer, "确认撤销"), item + "/revoke")
        expect(button(drawer, "生成配对码")).to_be_visible()
        assert not [d for d in read(lead.request, path)["devices"] if d["state"] == "ACTIVE"]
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
