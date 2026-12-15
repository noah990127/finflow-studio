"""Exercise the Linux per-user login item on loopback HTTPS with a disposable profile.

Build the Linux agent, Java 21 JAR and Vue app first. Run with Python 3.11+,
Playwright Chromium, OpenSSL and gio, passing --agent /path/to/local-agent.
The logout/login simulation stops only the private test helper and uses GIO to
launch its actual XDG entry. It does not change the host's login configuration.
"""
import argparse
from contextlib import contextmanager, suppress
import json
import os
from pathlib import Path
import pty
import runpy
import secrets
import select
import shutil
import signal
import subprocess
import tempfile
import termios
import time

from playwright.sync_api import expect, sync_playwright

HERE = Path(__file__).resolve().parent
device = runpy.run_path(str(HERE / "verify-teamops-device.py"))
web, button, click_post = device["web"], device["button"], device["click_post"]


def wait_for(condition, description, timeout=20):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if result := condition():
            return result
        time.sleep(.1)
    raise AssertionError("Timed out waiting for " + description)


@contextmanager
def start(desktop, command="start"):
    # The interactive flow requires a real terminal. Never print its transcript,
    # including when a prompt, timeout or the hidden-input check fails.
    master, slave = pty.openpty()
    output = bytearray()
    try:
        with subprocess.Popen([desktop.agent, command], env=desktop.env, cwd=desktop.agent.parent,
                              stdin=slave, stdout=slave, stderr=slave) as child:
            def prompt(label, answer=None):
                def seen():
                    if select.select([master], [], [], .1)[0]:
                        output.extend(os.read(master, 8192))
                    if label.encode() in output:
                        return True
                    assert child.poll() is None, "Unexpected exit before " + label

                wait_for(seen, label)
                if answer is not None:
                    if label == "一次性配对码":
                        wait_for(lambda: not termios.tcgetattr(slave)[3] & termios.ECHO, "hidden input")
                    os.write(master, (answer + "\n").encode())

            try:
                yield child, prompt, output
            finally:
                if child.poll() is None:
                    child.kill()
    finally:
        os.close(slave)
        os.close(master)


class Desktop:
    def __init__(self, work, agent, cert):
        self.home = work / "home"
        config = self.home / "个人 配置"
        config.mkdir(parents=True, mode=0o700)
        self.agent = self.home / "下载" / "local-agent"
        self.agent.parent.mkdir(mode=0o700)
        shutil.copy(agent, self.agent)
        self.profile = config / "Databuddy" / "local-agent"
        self.installed = self.profile / "bin" / "databuddy-assistant"
        self.marker = self.profile / "login.running"
        self.entry = config / "autostart" / "com.databuddy.local-agent.desktop"
        # Whitelist the environment for every agent launch, including GIO.
        self.env = dict(HOME=str(self.home), XDG_CONFIG_HOME=str(config), SSL_CERT_FILE=str(cert),
                        PATH=os.environ["PATH"], LANG="C.UTF-8")

    def command(self, *args, success=True):
        result = subprocess.run([self.agent, *args], env=self.env, cwd=self.home, timeout=20,
                                stdin=subprocess.DEVNULL, capture_output=True, encoding="utf-8")
        assert result.returncode == (0 if success else 1), "Unexpected exit from " + " ".join(args)
        return result.stdout

    def alive(self, pid):
        with suppress(FileNotFoundError, PermissionError):
            return Path(f"/proc/{pid}/exe").readlink() == self.installed
        return False

    def worker(self):
        # A status file or fresh heartbeat alone cannot prove a live process.
        with suppress(FileNotFoundError, ValueError):
            pid = int(self.marker.read_text(encoding="ascii"))
            if self.alive(pid):
                return pid
        return None

    def check_entry(self, code, secret):
        assert list(self.home.rglob("*.desktop")) == [self.entry]
        assert self.installed.is_file() and not self.installed.is_symlink()
        for path in (self.entry, self.installed):
            assert path.stat().st_mode & 0o077 == 0
        content = self.entry.read_text(encoding="utf-8")
        assert code not in content and secret not in content
        assert f'Exec="{self.installed}" background' in content.splitlines()
        assert "Terminal=false" in content.splitlines()
        if shutil.which("desktop-file-validate"):
            subprocess.run(["desktop-file-validate", self.entry], env=self.env, check=True, capture_output=True)

    def login(self):
        subprocess.run(["gio", "launch", self.entry], cwd=self.home, env=self.env, timeout=10, check=True,
                       stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


def pair(page, drawer, devices, desktop, origin):
    button(drawer, "生成配对码").click()
    code = drawer.locator(".pairing-code").inner_text().strip()
    state = desktop.profile / "device.dat"
    with start(desktop) as (child, prompt, output):
        prompt("HTTPS 地址", origin)
        prompt("设备名称", "")
        prompt("一次性配对码", code)
        prompt("YES", "")
        prompt("未授权连接")
        assert child.wait(timeout=10) != 0
        saved = json.loads(state.read_text(encoding="utf-8"))
        assert not saved["approved"] and state.stat().st_mode & 0o077 == 0
        assert code.encode() not in output and saved["secret"].encode() not in output
        desktop.command("autostart", "enable", success=False)
        assert not desktop.entry.exists() and not desktop.marker.exists() and not desktop.installed.exists()

    # Reopen the same pending pairing, without another code. Local consent
    # alone must not launch a worker or install a login item.
    with start(desktop) as (child, prompt, output):
        prompt("YES")
        button(drawer, "刷新助手状态").click()
        pending, = page.request.get(devices).json()["devices"]
        path = devices + "/" + pending["id"]
        fingerprint = pending["fingerprint"]
        expect(drawer.locator(".fingerprint")).to_have_text(fingerprint)
        assert pending["id"] == saved["deviceId"] and fingerprint.encode() in output
        assert b"organizer" in output and device["TEAM"].encode() in output
        confirm = button(drawer, "确认配对")
        expect(confirm).to_be_disabled()
        prompt("YES", "YES")
        prompt("等待网页确认配对")
        current, = page.request.get(devices).json()["devices"]
        assert current["state"] == "PENDING" and not current["online"] and not current["lastSeenAt"]
        assert not desktop.entry.exists() and not desktop.marker.exists() and not desktop.installed.exists()
        drawer.get_by_label("我已核对设备指纹").check()
        click_post(page, confirm, path + "/approve")
        prompt("已在后台运行")
        assert child.wait(timeout=15) == 0
        assert code.encode() not in output and saved["secret"].encode() not in output
    assert json.loads(state.read_text(encoding="utf-8"))["approved"]
    desktop.check_entry(code, saved["secret"])
    print("PASS hidden pairing code, local refusal, retry and registration only after both approvals", flush=True)
    return path


def verify(browser, origin, dist, password, desktop):
    errors = []

    def sign_in():
        return web["workbench"](browser, origin, dist, "organizer", password, 1280, errors)

    def open_assistant(page):
        page.goto("/#/team?tenant=" + tenant)
        button(page, "WeLink 助手").click()
        return page.locator(".welink-assistant")

    page = sign_in()
    with browser.new_context(base_url=origin) as member:
        tenant, _ = device["setup"](page.request, member.request)
    devices = "/api/teamops/" + tenant + "/devices"
    drawer = open_assistant(page)
    path = pair(page, drawer, devices, desktop, origin)

    def presence(mode, previous=None, state="ACTIVE", refresh=True):
        online = mode is not None

        def ready():
            current, = page.request.get(devices).json()["devices"]
            assert path == devices + "/" + current["id"]
            if current["state"] != state or current["online"] != online or current.get("runtimeMode") != mode:
                return False
            if mode == "LOGIN":
                return desktop.worker()
            return not desktop.marker.exists() and (previous is None or not desktop.alive(previous))

        result = wait_for(ready, f"{state} mode={mode}", timeout=45)
        if state == "ACTIVE":
            if refresh:
                button(drawer, "刷新助手状态").click()
            status = drawer.get_by_role("status").filter(has_text="我的电脑")
            expect(status.get_by_text("在线" if online else "离线", exact=True)).to_be_visible()
            expect(status.get_by_text("登录自启", exact=True)).to_have_count(int(mode == "LOGIN"))
            expect(status.get_by_text("手动启动", exact=True)).to_have_count(int(mode == "MANUAL"))
        return result

    def listing(day, title):
        # A different day and title after login rule out stale browser results.
        fixture = desktop.profile / "exports" / f"{day}_1000_{title}.txt"
        fixture.write_text("陈静：准备周报", encoding="utf-8")
        drawer.get_by_label("会议日期").fill(day)
        job = click_post(page, button(drawer, "获取会议列表"), path + "/jobs").json()
        expect(drawer.locator(".source")).to_contain_text(title, timeout=25000)
        result, = [item for item in page.request.get(devices).json()["jobs"] if item["id"] == job["id"]]
        assert result["state"] == "SUCCEEDED" and result["kind"] == "LIST"
        assert [meeting["title"] for meeting in result["meetings"]] == [title]

    pid = presence("LOGIN")
    status = desktop.command("status")
    assert "登录自启：已开启" in status and "后台助手：运行中" in status
    subprocess.run([desktop.installed, "background"], env=desktop.env, cwd=desktop.home, check=True,
                   timeout=10, stdin=subprocess.DEVNULL, capture_output=True)
    assert desktop.worker() == pid
    listing("2026-05-13", "交付评审会")
    print("PASS detached single worker, web login status and meeting list after terminal exit", flush=True)

    with start(desktop, "settings") as (child, prompt, output):
        prompt("输入序号", "2")
        prompt("后台助手已暂停")
        assert child.wait(timeout=10) == 0
        assert "转写文件夹".encode() in output
    presence(None, pid)
    assert desktop.entry.is_file()
    with start(desktop, "settings") as (child, prompt, _):
        prompt("输入序号", "1")
        prompt("已在后台运行")
        assert child.wait(timeout=10) == 0
    pid = presence("LOGIN")
    with start(desktop, "settings") as (child, prompt, _):
        prompt("输入序号", "5")
        prompt("输入 YES 确认", "")
        prompt("已取消清除配对")
        assert child.wait(timeout=10) == 1
    assert desktop.worker() == pid
    desktop.command("autostart", "disable")
    presence(None, pid)
    assert not desktop.entry.exists()
    with start(desktop) as (child, prompt, _):
        prompt("ONCE", "ONCE")
        prompt("设备已授权")
        presence("MANUAL")
        assert not desktop.entry.exists()
        child.send_signal(signal.SIGINT)
        assert child.wait(timeout=10) == 0
    presence(None)
    assert "登录自启：已关闭" in desktop.command("status")
    # An approved foreground-only user can opt in with the same device grant.
    with start(desktop) as (child, prompt, _):
        prompt("YES", "YES")
        prompt("已在后台运行")
        assert child.wait(timeout=10) == 0
    pid = presence("LOGIN")
    print("PASS settings, pause/resume, cancelled removal, disable, ONCE and upgrade without a new code", flush=True)

    # Simulate the end of a session without logging out the host user. Move
    # the original download so the next session must use the installed copy.
    desktop.command("pause")
    presence(None, pid)
    page.context.close()
    assert desktop.entry.is_file()
    desktop.agent = desktop.agent.rename(desktop.agent.with_name("moved-agent"))
    desktop.login()
    wait_for(desktop.worker, "GIO to start the installed helper")
    page = sign_in()
    drawer = open_assistant(page)
    pid = presence("LOGIN", refresh=False)
    listing("2026-05-14", "登录后周会")
    print("PASS XDG launch via GIO, fresh web sign-in and meeting list without re-pairing or refresh", flush=True)

    drawer.get_by_text("设备管理", exact=True).click()
    button(drawer, "撤销授权").click()
    click_post(page, button(page, "确认撤销"), path + "/revoke")
    presence(None, pid, "REVOKED")
    assert not desktop.entry.exists()
    assert "设备凭据已失效" in desktop.command("status")
    desktop.command("autostart", "enable", success=False)
    assert not desktop.entry.exists() and not desktop.marker.exists()
    desktop.command("forget")
    assert not desktop.installed.exists() and not (desktop.profile / "device.dat").exists()
    assert len(list((desktop.profile / "exports").glob("*.txt"))) == 2
    assert not errors, "Unexpected browser errors"
    print("PASS revocation stopped the helper and removed its entry, forget preserved exports", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", default="java")
    parser.add_argument("--jar", type=Path, default=web["helpers"]["DEFAULT_JAR"])
    parser.add_argument("--dist", type=Path, default=HERE.parent / "frontend" / "dist")
    parser.add_argument("--agent", type=Path, required=True)
    parser.add_argument("--chromium")
    args = parser.parse_args()
    if not __debug__ or not all(p.is_file() for p in (args.agent, args.jar, args.dist / "index.html")):
        parser.error("Build local-agent, Java and Vue first, and run Python without -O")
    if not shutil.which("gio") or not Path("/proc/self/exe").is_symlink():
        parser.error("Run on Linux with procfs and gio installed")
    with tempfile.TemporaryDirectory(prefix="teamops-login-") as tmp:
        work = Path(tmp).resolve()
        cert, pin = device["configure"](work, None)
        desktop = Desktop(work, args.agent, cert)
        os.environ["NODE_EXTRA_CA_CERTS"] = str(cert)
        password = secrets.token_urlsafe(32)
        with web["backend"](args.java, args.jar.resolve(), work, password) as port, sync_playwright() as pw:
            origin = f"https://127.0.0.1:{port}"
            with pw.chromium.launch(executable_path=args.chromium,
                                    args=["--ignore-certificate-errors-spki-list=" + pin]) as browser:
                try:
                    verify(browser, origin, args.dist.resolve(), password, desktop)
                finally:
                    if desktop.marker.exists():
                        desktop.command("pause")


if __name__ == "__main__":
    main()
