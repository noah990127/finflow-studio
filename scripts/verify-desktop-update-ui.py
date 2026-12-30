"""Exercise the real Vue build and Java server with isolated device protocol reports.

This test never runs the installer. Verify signed Windows upgrades separately with
verify-desktop-update.ps1 on an approved employee test workstation.
"""
import argparse
from hashlib import sha256
from pathlib import Path
import runpy
import secrets
import tempfile

from playwright.sync_api import expect, sync_playwright

HERE = Path(__file__).resolve().parent
api = runpy.run_path(str(HERE / "verify-teamops-meeting-actions.py"))
helper = api["helper"]
web = runpy.run_path(str(HERE / "verify-teamops-handoff.py"))


def release(work):
    package = work / "packages"
    package.mkdir()
    filename = "databuddy-local-agent-windows-amd64.exe"
    payload = b"MZ protocol test only"
    candidate = sha256(payload).hexdigest()
    (package / filename).write_bytes(payload)
    manifest = f"{candidate}  {filename}\n".encode()
    (package / "SHA256SUMS").write_bytes(manifest)
    (work / "application.properties").write_text(
        f"finflow.teamops.device-package-path={package.as_posix()}\n"
        f"finflow.teamops.device-manifest-sha256={sha256(manifest).hexdigest()}\n", encoding="utf-8")
    return candidate


def verify(browser, port, args, passwords, target):
    # Allow cold password hashing on shared CI hardware. Business and
    # connector requests retain the normal client deadline.
    expect.set_options(timeout=15000)
    tenant, _ = helper["bootstrap"](port, *passwords, auth_timeout=120)
    user = api["Client"](port, auth_timeout=120).login("organizer", passwords[0])
    path = "/api/teamops/" + tenant + "/devices"
    peer = api["desktop"](port, user, path)
    peer.headers["X-Databuddy-Update-Check"] = "1"
    assert peer.call("/update", dict(target="windows-amd64"))["sha256"] == target
    peer.call("/claim", dict(mode="LOGIN"))
    errors = []
    page = web["workbench"](browser, f"http://127.0.0.1:{port}", args.dist.resolve(),
                            "organizer", passwords[0], 1280, errors)
    page.set_default_navigation_timeout(60000)
    page.goto("/#/team?tenant=" + tenant + "&entry=device")
    device, = user.call(path + "/summary")
    page.get_by_role("combobox", name="执行电脑").select_option(device["id"])
    status = page.get_by_role("region", name="桌面助手更新", exact=True)
    expect(status).to_contain_text("暂无更新信息")
    old = "a" * 64

    def report(phase, text, version="1.0", installed=old, **extra):
        assert peer.call("/update/status", dict(phase=phase, version=version, installed=installed, **extra))["accepted"]
        web["button"](page, "刷新助手状态").click()
        expect(status).to_contain_text(text)
        assert target not in status.inner_text()

    def check(label):
        button = status.get_by_role("button", name=label, exact=True)
        expect(button).to_be_enabled(timeout=12000)
        button.click()
        expect(status).to_contain_text("等待本机响应")
        expect(status.get_by_role("button")).to_be_disabled()
        queued = peer.call("/claim", dict(mode="LOGIN"))["updateCheck"]
        assert queued and peer.call("/claim", dict(mode="LOGIN"))["updateCheck"] == queued
        report("CHECKING", "正在检查更新")
        assert not peer.call("/claim", dict(mode="LOGIN")).get("updateCheck")
        expect(status.get_by_role("button")).to_be_disabled()
        return queued

    expect(status.get_by_role("button")).to_be_disabled()
    peer.call("/claim", dict(mode="LOGIN"))
    report("STARTED", "自动更新已开启")
    first = check("立即检查更新")
    peer.call("/claim", dict(mode="LOGIN"))
    report("DOWNLOADING", "正在下载更新", progress=46, downloadedBytes=4600, totalBytes=10000, bytesPerSecond=100)
    expect(status).to_contain_text("下载约剩 54 秒")
    expect(status).to_contain_text("4.5 KiB / 9.8 KiB")
    assert peer.call("/update/status", dict(read=True))["update"]["bytesPerSecond"] == 100
    expect(status.get_by_role("progressbar")).to_have_attribute("value", "46")
    for width in (1280, 360):
        page.set_viewport_size(dict(width=width, height=820))
        assert status.evaluate("el=>el.scrollWidth<=el.clientWidth+1")
    # The drawer can close, and local discovery need not be available. Follow
    # only the saved employee + device choice across the team and personal pages.
    page.keyboard.press("Escape")
    toast = page.locator('[aria-label="桌面助手更新提示"]')
    expect(toast).to_contain_text("46%", timeout=10000)
    peer.call("/claim", dict(mode="LOGIN"))
    assert peer.call("/update/status", dict(phase="DOWNLOADING", version="1.0", installed=old,
                                           progress=71, downloadedBytes=7100, totalBytes=10000, bytesPerSecond=100))["accepted"]
    expect(toast).to_contain_text("71%", timeout=12000)
    page.goto("/#/")
    page.reload()
    expect(toast).to_contain_text("71%", timeout=12000)
    web["button"](toast, "关闭更新提示").click()
    expect(toast).to_have_count(0)
    entry = web["button"](page, "桌面助手").first
    expect(entry).to_contain_text("71%")
    entry.click()
    expect(status).to_contain_text("71%", timeout=12000)
    print("PASS live byte progress, estimated download time, drawer close, team to personal restore and persistent badge")
    report("VERIFY_FAILED", "校验失败")
    assert check("重试更新") != first
    report("PREPARING", "正在准备更新", target=target)
    report("WAITING", "等待任务结束", version="1.1", target=target)
    expect(status).to_contain_text("1.0 → 1.1")
    expect(status).not_to_contain_text("下载约剩")
    report("INSTALLING", "安装并重启", version="1.1", target=target)
    peer.call("/status", dict(mode="STOPPED"))
    web["button"](page, "刷新助手状态").click()
    expect(status).to_contain_text("安装并重启")
    expect(status).not_to_contain_text("更新成功")
    peer.call("/claim", dict(mode="LOGIN"))
    report("STARTED", "新版未生效")
    report("INSTALLING", "安装并重启", version="1.1", target=target)
    peer.call("/claim", dict(mode="LOGIN"))
    report("STARTED", "更新成功", version="1.1", installed=target)
    report("CURRENT", "已是最新版本", version="1.1", installed=target)
    expect(status).to_contain_text("上次更新成功")
    assert not errors and not user.call(path)["jobs"]
    print("PASS immediate check, manual retry, scoped status, download progress, failure, idle wait, restart receipt, last success and narrow layout")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", default="java")
    parser.add_argument("--jar", type=Path, default=helper["DEFAULT_JAR"])
    parser.add_argument("--dist", type=Path, default=HERE.parent / "frontend/dist")
    parser.add_argument("--chromium")
    args = parser.parse_args()
    if not __debug__ or not (args.dist / "index.html").is_file():
        parser.error("Build the frontend first and run without -O")
    passwords = [secrets.token_urlsafe(28) for _ in range(2)]
    with tempfile.TemporaryDirectory() as tmp:
        work = Path(tmp)
        target = release(work)
        with helper["backend"](args.java, args.jar.resolve(), work, passwords[0]) as port:
            with sync_playwright() as pw, pw.chromium.launch(executable_path=args.chromium) as browser:
                verify(browser, port, args, passwords, target)


if __name__ == "__main__":
    main()
