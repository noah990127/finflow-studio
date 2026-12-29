"""Verify the installed Linux assistant against real D-Bus notifications and loopback TLS.

Requires a trusted locally built standard Linux ZIP (no pinned Studio origin), a
desktop Python 3.12 runtime, a Java 21 Studio JAR, Vue build, Python Playwright,
Chromium, openssl, Xvfb, xauth, dbus-daemon, Dunst, busctl and xdg-open.
Never connect to the operator's desktop, notifications or browser profile.
"""
import argparse
from contextlib import contextmanager
from datetime import datetime, timedelta, timezone
import json
import os
from pathlib import Path
import runpy
import secrets
import shutil
import subprocess
import sys
import tempfile
from zipfile import ZipFile

from playwright.sync_api import expect, sync_playwright


HERE = Path(__file__).resolve().parent
auto = runpy.run_path(str(HERE / "verify-teamops-autostart.py"))
device, web, button = auto["device"], auto["web"], auto["button"]
send, approved = device["post"], device["approved"]
wait_for = auto["wait_for"]


def control(*args):
    return subprocess.check_output(["dunstctl", *args], text=True, timeout=4, stderr=subprocess.DEVNULL).strip()


@contextmanager
def daemon(work):
    config = work / "dunstrc"
    config.write_text("[global]\n    follow = none\n[urgency_normal]\n    timeout = 0\n")
    with subprocess.Popen(["dunst", "-config", config], stdout=subprocess.DEVNULL) as dunst:
        try:
            def active():
                assert dunst.poll() is None, "private notification service stopped"
                try:
                    return control("count", "displayed") == "0"
                except subprocess.CalledProcessError:
                    return False
            wait_for(active, "Dunst in private graphical session")
            yield
        finally:
            dunst.terminate()


def verify(args, root, desk, origin, pw, pin, password):
    def browser():
        return pw.chromium.launch(executable_path=args.chromium, args=["--ignore-certificate-errors-spki-list=" + pin])

    def account():
        return pw.request.new_context(base_url=origin)

    def read(client, path):
        r = client.get(path)
        assert r.ok, (path, r.status)
        return r.json()

    lead, member = account(), account()
    send(lead, "/api/auth/login", {"username": "organizer", "password": password})
    invite = send(lead, "/api/auth/invitations", dict(username="alice", reset=False))
    employee = secrets.token_urlsafe(32)
    send(member, "/api/auth/accept-invite", dict(token=invite["token"], password=employee))
    send(member, "/api/auth/login", dict(username="alice", password=employee))
    tenant = send(lead, "/api/teamops/tenants", approved(name="桌面通知验收"))["id"]
    base = "/api/teamops/" + tenant
    send(lead, base + "/members", approved(username="alice", displayName="陈静", role="MEMBER",
                                           unitId="", enabled=True, version=0))
    project = send(lead, base + "/projects", approved(name="项目保密名称", owner="organizer", memberIds=["alice"]))
    devices = base + "/devices"
    errors = []

    def settings(client, width):
        page = web["workbench"](client, origin, args.dist.resolve(), "alice", employee, width, errors)
        page.goto("/#/team?tenant=" + tenant + "&entry=device")
        return page, page.locator(".welink-assistant")

    def assign():
        due = (datetime.now(timezone.utc) + timedelta(days=2)).isoformat()
        return send(lead, base + "/tasks", approved(title="财务核对-" + secrets.token_hex(4), criteria="逐笔核对",
                    owner="alice", reviewer="organizer", projectId=project["id"], unitId="", dueAt=due, priority="P1"))["task"]

    def check_layout(card):
        card.scroll_into_view_if_needed()
        sizes = card.evaluate("""el => ['h3', 'p', '.ux-caption', 'button'].map(s =>
            getComputedStyle(el.querySelector(s)).fontSize)""")
        assert sizes == ["16px", "14px", "12px", "14px"], sizes
        assert card.locator("button").evaluate_all("all => all.every(b => b.getBoundingClientRect().height >= 36)")
        boxes = card.evaluate("""el => [el, ...el.querySelectorAll('button')].map(e =>
            [e.clientWidth, e.scrollWidth, e.getBoundingClientRect().left, e.getBoundingClientRect().right, innerWidth])""")
        assert all(scroll <= width + 1 and left >= -1 and right <= viewport + 1
                   for width, scroll, left, right, viewport in boxes), boxes

    with browser() as client:
        page, drawer = settings(client, 1280)
        drawer.get_by_role("radio", name="转写文件夹", exact=True).check()
        button(drawer, "生成配对码").click()
        code = drawer.locator(".pairing-code").inner_text().strip()
        with auto["start"](desk) as (child, prompt, transcript):
            prompt("HTTPS 地址", origin)
            prompt("设备名称", "")
            prompt("一次性配对码", code)
            prompt("YES", "YES")
            prompt("等待网页确认配对")
            saved = json.loads((desk.profile / "device.dat").read_text())
            assert saved["unified"] and saved["secret"].encode() not in transcript and code.encode() not in transcript
            button(drawer, "刷新助手状态").click()
            pending, = read(member, devices)["devices"]
            path = devices + "/" + pending["id"]
            expect(drawer.locator(".fingerprint")).to_have_text(pending["fingerprint"])
            expect(drawer.get_by_label("读取专用文件夹中的会议转写")).not_to_be_checked()
            expect(drawer.get_by_label("在本机独立浏览器操作网页")).not_to_be_checked()
            drawer.get_by_label("我已核对设备指纹").check()
            auto["click_post"](page, button(drawer, "确认配对"), path + "/approve")
            prompt("已在后台运行")
            assert child.wait(timeout=15) == 0

        desk.agent = desk.agent.parent / "local-agent"
        desk.check_entry(code, saved["secret"])
        card = drawer.get_by_role("region", name="桌面提醒", exact=True)
        route = path + "/notifications"
        state = lambda: read(member, route)
        wait_for(lambda: state()["supported"], "assistant registration")
        assert not state()["enabled"] and not lead.get(route).ok
        button(drawer, "刷新助手状态").click()
        enable = button(card, "开启桌面提醒")
        expect(enable).to_be_enabled()
        enable.focus()
        expect(enable).to_be_focused()
        check_layout(card)
        auto["click_post"](page, enable, route)
        expect(button(card, "关闭桌面提醒")).to_be_enabled()
        page.set_viewport_size(dict(width=360, height=840))
        check_layout(card)
        button(card, "关闭桌面提醒").focus()
        page.keyboard.press("Tab")
        expect(button(card, "发送测试提醒")).to_be_focused()
        auto["click_post"](page, button(card, "发送测试提醒"), route + "/test")
        wait_for(lambda: state().get("lastKind") == "TEST", "test receipt", 55)
        assert state()["lastOutcome"] == "SHOWN" and control("count", "displayed") == "1"
        button(drawer, "刷新助手状态").click()
        expect(card).to_contain_text("最近测试")
        # An isolated BROWSER handler observes only the activation URL.
        control("action")
        target = desk.home / "activation.txt"
        wait_for(target.is_file, "trusted default activation")
        assert target.read_text().strip() == origin + "/#/"
        control("close-all")
        assert state()["enabled"] and not errors, errors
    print("PASS explicit consent, real test notification, safe activation, 360px and account isolation", flush=True)

    # Start from a stopped assistant, dispatch while there is no browser,
    # then resume the installed background binary without another pairing.
    desk.command("pause")
    task = assign()
    assert task["owner"] == "alice" and control("count", "displayed") == "0"
    desk.command("resume")
    wait_for(lambda: state().get("lastKind") == "WORK", "offline recovery and desktop receipt", 55)
    status = state()
    assert status["lastOutcome"] == "SHOWN" and control("count", "displayed") == "1"
    control("close-all")
    history = json.dumps(json.loads(control("history")), ensure_ascii=False)
    assert "Databuddy 工作台" in history and "有新的事项待查看" in history and "桌面提醒测试成功" in history
    assert not any(v in history for v in (task["id"], task["title"], "陈静", "alice", project["name"], saved["secret"], origin))
    assert read(member, base + "/notices?unreadOnly=true")["unread"] > 0
    assert (desk.profile / "notifications.dat").exists()
    desk.command("pause")
    desk.command("resume")
    wait_for(lambda: state()["lastPollAt"] != status["lastPollAt"], "new poll after restart")
    assert state()["lastReceiptAt"] == status["lastReceiptAt"] and control("count", "displayed") == "0"
    print("PASS no browser, offline task, installed helper resumed, redacted OS history, unread and restart deduplication", flush=True)

    with browser() as client:
        page, drawer = settings(client, 360)
        drawer.get_by_label("执行电脑").select_option(pending["id"])
        card = drawer.get_by_role("region", name="桌面提醒", exact=True)
        expect(card).to_contain_text("最近提醒")
        expect(card).to_contain_text("已送交系统")
        auto["click_post"](page, button(card, "关闭桌面提醒"), route)
        expect(button(card, "开启桌面提醒")).to_be_enabled()
        assert not state()["enabled"] and not read(member, devices)["jobs"] and not errors, errors
    desk.command("pause")
    assign()
    last = state()["lastPollAt"]
    desk.command("resume")
    wait_for(lambda: state()["lastPollAt"] != last, "disabled poll")
    assert control("count", "displayed") == "0"
    desk.command("forget")
    assert not (desk.profile / "notifications.dat").exists()
    print("PASS disabling prevents future desktop delivery; clearing pairing removes private ledger", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", default="java")
    parser.add_argument("--jar", type=Path, default=web["helpers"]["DEFAULT_JAR"])
    parser.add_argument("--dist", type=Path, default=HERE.parent / "frontend" / "dist")
    parser.add_argument("--chromium")
    parser.add_argument("--unified-zip", required=True, type=Path)
    parser.add_argument("--desktop-python", required=True, type=Path)
    args = parser.parse_args()
    if not __debug__ or not all(p.is_file() for p in (args.jar, args.desktop_python, args.unified_zip, args.dist / "index.html")):
        parser.error("Build the Linux ZIP, backend and frontend first; provide the desktop Python executable")
    for command in ("xvfb-run", "dbus-daemon", "dbus-run-session", "dunst", "dunstctl", "xauth", "busctl", "xdg-open"):
        if not shutil.which(command):
            parser.error("Missing " + command)
    # Use a dedicated private X server and session bus even on a developer laptop.
    if "FINFLOW_TEST_NOTICE_X" not in os.environ:
        with tempfile.TemporaryDirectory(prefix="notice-x-") as tmp:
            env = dict(PATH=os.environ["PATH"], HOME=tmp, LANG="C.UTF-8", FINFLOW_TEST_NOTICE_X=tmp)
            subprocess.run(["xvfb-run", "-a", "dbus-run-session", "--", sys.executable, "-B", *sys.argv],
                           check=True, env=env)
        return
    assert os.environ["HOME"] == os.environ["FINFLOW_TEST_NOTICE_X"] and os.environ["DBUS_SESSION_BUS_ADDRESS"].startswith("unix:")
    with tempfile.TemporaryDirectory(prefix="desktop-notices-") as tmp:
        root = Path(tmp)
        cert, pin = device["configure"](root, None)
        release = root / "release"
        with ZipFile(args.unified_zip) as archive:
            for name in ("local-agent", "Start.sh", "runtime.pyz", "install.py"):
                archive.extract(name, release)
        for name in ("local-agent", "Start.sh"):
            (release / name).chmod(0o700)
        desk = auto["Desktop"](root, release / "local-agent", cert)
        desk.agent = release / "Start.sh"
        probe = root / "capture"
        probe.write_text('#!/bin/sh\nprintf "%s\\n" "$1" > "$HOME/activation.txt"\n')
        probe.chmod(0o700)
        desk.env.update(DBUS_SESSION_BUS_ADDRESS=os.environ["DBUS_SESSION_BUS_ADDRESS"],
                        BROWSER=str(probe), DATABUDDY_DESKTOP_PYTHON=str(args.desktop_python.absolute()))
        os.environ["NODE_EXTRA_CA_CERTS"] = str(cert)
        password = secrets.token_urlsafe(32)
        with daemon(root), web["backend"](args.java, args.jar.resolve(), root, password) as port, sync_playwright() as pw:
            try:
                verify(args, root, desk, f"https://127.0.0.1:{port}", pw, pin, password)
            finally:
                if desk.marker.exists():
                    desk.command("pause")


if __name__ == "__main__":
    main()
