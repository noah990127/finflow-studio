"""Exercise the real Vue build and Java server with isolated device protocol reports.

This test never runs the installer. Verify signed Windows upgrades separately with
verify-desktop-update.ps1 on an approved employee test workstation.
"""
import argparse
from contextlib import closing
from http.client import HTTPConnection
import json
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
    assert peer.call("/update", dict(target="windows-amd64")) == {}  # Legacy clients cannot auto-install.
    peer.headers["X-Databuddy-Update-Consent"] = "1"
    peer.call("/claim", dict(mode="LOGIN"))

    def approved():
        metadata = peer.call("/update", dict(target="windows-amd64"))
        assert metadata["sha256"] == target
        return metadata["approved"]

    def download(expected):
        with closing(HTTPConnection("127.0.0.1", port, timeout=15)) as conn:
            conn.request("POST", peer.prefix + "/update", json.dumps(dict(target="windows-amd64", sha256=target)),
                         peer.headers)
            response = conn.getresponse()
            body = response.read()
            assert response.status == expected
            if expected == 200:
                assert sha256(body).hexdigest() == target

    assert not approved()
    download(409)
    errors = []
    page = web["workbench"](browser, f"http://127.0.0.1:{port}", args.dist.resolve(),
                            "organizer", passwords[0], 1280, errors)
    page.set_default_navigation_timeout(60000)
    page.goto("/#/team?tenant=" + tenant + "&entry=device")
    device, = user.call(path + "/summary")
    # Cold Chromium loads the whole production application before the
    # first drawer is mounted. Keep the stricter progress timeouts below.
    computer = page.get_by_role("combobox", name="执行电脑")
    expect(computer).to_be_visible(timeout=max(15000, web["test_auth_timeout"]()))
    computer.select_option(device["id"])
    status = page.get_by_role("region", name="桌面助手更新", exact=True)
    expect(status).to_contain_text("暂无更新信息")
    old = "a" * 64

    def report(phase, text, version="1.0", installed=old, **extra):
        assert peer.call("/update/status", dict(phase=phase, version=version, installed=installed, **extra))["accepted"]
        web["button"](page, "刷新助手状态").click()
        expect(status).to_contain_text(text)
        assert target not in status.inner_text()

    def check(label):
        peer.call("/update/poll", {})
        button = status.get_by_role("button", name=label, exact=True)
        expect(button).to_be_enabled(timeout=12000)
        button.click()
        expect(status).to_contain_text("等待助手响应")
        expect(status.get_by_role("button")).to_be_disabled()
        queued = peer.call("/claim", dict(mode="LOGIN"))["updateCheck"]
        assert queued and peer.call("/claim", dict(mode="LOGIN"))["updateCheck"] == queued
        report("CHECKING", "正在检查更新")
        assert not peer.call("/claim", dict(mode="LOGIN")).get("updateCheck")
        expect(status.get_by_role("button")).to_be_disabled()
        return queued

    expect(status.get_by_role("button")).to_be_disabled()
    peer.call("/claim", dict(mode="LOGIN"))
    report("STARTED", "已开启更新提醒")
    first = check("立即检查更新")
    assert not approved()
    report("AVAILABLE", "有新版桌面助手", target=target)
    toast = page.locator('[aria-label="桌面助手更新提示"]')
    entry = web["button"](page, "桌面助手").first

    def confirm(root):
        expect(root).to_contain_text("结束这台助手正在执行的任务")
        expect(root).to_contain_text("请先保存工作")
        expect(root).to_contain_text("已提交的操作不会撤销")
        assert target not in root.inner_text()
        button = web["button"](root, "立即更新")
        expect(button).to_be_enabled(timeout=12000)
        for width in (1280, 360):
            page.set_viewport_size(dict(width=width, height=820))
            assert root.evaluate("el=>el.scrollWidth<=el.clientWidth+1")
            assert button.evaluate("b=>getComputedStyle(b).fontSize==='14px' && b.offsetHeight>=36")
            assert button.evaluate("b=>getComputedStyle(document.getElementById(b.getAttribute('aria-describedby'))).fontSize==='14px'")
        assert not approved()
        download(409)
        # Keep the existing login session fresh even on slow CI. This poll
        # cannot revive a stopped helper or claim any ordinary business job.
        assert not peer.call("/update/poll", {}).get("updateCheck")
        button.focus()
        expect(button).to_be_focused()
        with page.expect_response(lambda r: r.url.endswith("/update/install") and r.request.method == "POST") as response:
            button.press("Enter")
        assert response.value.ok and response.value.json().get("accepted"), (response.value.status, response.value.text())
        assert response.value.request.post_data_json == dict(confirmed=True, fingerprint=device["fingerprint"], offer=target)
        assert approved()
        queued = peer.call("/update/poll", {})["updateCheck"]
        assert queued and peer.call("/claim", dict(mode="LOGIN"))["updateCheck"] == queued
        download(200)
        download(409)
        assert not approved()

    confirm(status)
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
    expect(toast).to_contain_text("46%", timeout=10000)
    peer.call("/claim", dict(mode="LOGIN"))
    assert peer.call("/update/status", dict(phase="DOWNLOADING", version="1.0", installed=old,
                                           progress=71, downloadedBytes=7100, totalBytes=10000, bytesPerSecond=100))["accepted"]
    expect(toast).to_contain_text("71%", timeout=12000)
    page.goto("/#/")
    page.reload()
    expect(toast).to_contain_text("71%", timeout=12000)
    # Drop only the read path. Reconnecting may resume observation, never
    # submit a second approval, change the selected computer or show stale data.
    inventory = "**/api/teamops/personal/devices/summary"
    def disconnected(route):
        route.abort()
    page.route(inventory, disconnected)
    try:
        expect(toast).to_contain_text("更新状态暂时不可用", timeout=12000)
        expect(toast.get_by_role("progressbar")).to_have_count(0)
        expect(toast.get_by_role("button", name="立即更新")).to_have_count(0)
        expect(entry).not_to_contain_text("71%")
    finally:
        page.unroute(inventory, disconnected)
    peer.call("/claim", dict(mode="LOGIN"))
    page.evaluate("() => window.dispatchEvent(new Event('online'))")
    expect(toast).to_contain_text("71%", timeout=12000)
    assert not approved()
    print("PASS interrupted update observation recovers without re-pairing or duplicate approval")
    web["button"](toast, "关闭更新提示").click()
    expect(toast).to_have_count(0)
    expect(entry).to_contain_text("71%")
    entry.click()
    expect(status).to_contain_text("71%", timeout=12000)
    print("PASS live byte progress, estimated download time, drawer close, team to personal restore and persistent badge")
    report("VERIFY_FAILED", "校验失败")
    assert check("重新检查") != first
    assert not approved()
    report("AVAILABLE", "有新版桌面助手", target=target)
    page.keyboard.press("Escape")
    expect(toast).to_contain_text("有新版桌面助手")
    confirm(toast)
    entry.click()
    print("PASS explicit per-release consent in full and compact views, re-check after failure and single-use download")
    report("PREPARING", "正在准备更新", target=target)
    report("WAITING", "正在停止助手任务", version="1.1", target=target)
    expect(status).to_contain_text("1.0 → 1.1")
    expect(status).not_to_contain_text("下载约剩")
    report("INSTALLING", "安装并重启", version="1.1", target=target)
    peer.call("/status", dict(mode="STOPPED"))
    web["button"](page, "刷新助手状态").click()
    expect(status).to_contain_text("安装并重启")
    expect(status).not_to_contain_text("更新成功")
    peer.call("/claim", dict(mode="LOGIN"))
    report("STARTED", "新版未生效")
    assert not approved()
    report("AVAILABLE", "有新版桌面助手", target=target)
    page.keyboard.press("Escape")
    expect(toast).to_contain_text("有新版桌面助手")
    web["button"](toast, "稍后再更新").click()
    expect(toast).to_have_count(0)
    assert not approved()
    entry.click()
    expect(status).to_contain_text("有新版桌面助手")
    confirm(status)
    report("INSTALLING", "安装并重启", version="1.1", target=target)
    peer.call("/claim", dict(mode="LOGIN"))
    report("STARTED", "更新成功", version="1.1", installed=target)
    report("CURRENT", "已是最新版本", version="1.1", installed=target)
    expect(status).to_contain_text("上次更新成功")
    assert not errors and not user.call(path)["jobs"]
    print("PASS immediate check, manual retry, scoped status, download progress, failure, task shutdown, restart receipt, last success and narrow layout")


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
