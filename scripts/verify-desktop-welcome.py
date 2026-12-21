"""Exercise the real Vue, Go discovery protocol and Java device API with disposable accounts.
Run go test -c in local-agent and pass the resulting executable with --protocol-test.
This does not run the Windows installer, change OS startup or access WeLink.
"""
import argparse
import os
from pathlib import Path
import runpy
import secrets
import subprocess
import tempfile

from playwright.sync_api import expect, sync_playwright

HERE = Path(__file__).resolve().parent
devices = runpy.run_path(str(HERE / "verify-teamops-device.py"))
web = devices["web"]


def verify(browser, args, origin, password, cert, work):
    errors = []
    base = "http://127.0.0.1:47831"
    def open_page(permission="granted"):
        page = web["workbench"](browser, origin, args.dist.resolve(), "organizer", password, 1280, errors)
        page.route(base + "/**", lambda route: route.continue_())
        # Give only this disposable Studio origin the browser permission
        # that an employee approves via Chromium's native prompt.
        session = page.context.new_cdp_session(page)
        context_id = session.send("Target.getTargetInfo")["targetInfo"]["browserContextId"]
        session.send("Browser.setPermission", {"permission": {"name": "loopback-network"},
                     "setting": permission, "origin": origin, "browserContextId": context_id})
        page.add_init_script("""Object.defineProperty(navigator, 'userAgent', {
            value:'Mozilla/5.0 (Windows NT 10.0; Win64; x64) Chrome/140.0.0.0'})""")
        return page
    page = open_page()
    member = browser.new_context(base_url=origin).request
    tenant, _ = devices["setup"](page.request, member)
    path = "/api/teamops/" + tenant + "/devices"
    panel = page.locator('[aria-label="连接本机桌面助手"]')
    page.goto("/")
    install = panel.get_by_role("link", name="下载并连接")
    expect(install).to_have_attribute("href", path + "/packages/windows-amd64-lite")
    def layout(name):
        for width in (1280, 360):
            page.set_viewport_size(dict(width=width, height=740))
            assert panel.evaluate("""el => el.scrollWidth <= el.clientWidth + 1 &&
               el.getBoundingClientRect().right <= innerWidth &&
               el.getBoundingClientRect().bottom <= innerHeight""")
            if args.screenshots:
                args.screenshots.mkdir(parents=True, exist_ok=True)
                panel.screenshot(path=args.screenshots / f"{name}-{width}.png",mask=[panel.locator(".fingerprint")])
    layout("invite")
    panel.locator("summary").click()
    expect(panel.get_by_role("link",name="下载完整版")).to_be_visible()
    layout("options")
    panel.get_by_role("button", name="稍后再说").click()
    page.reload()
    page.wait_for_load_state("networkidle")
    expect(panel).to_have_count(0)
    page.evaluate("localStorage.clear()")
    page.reload()
    with page.expect_download() as download:
        install.click()
    assert download.value.suggested_filename.endswith("windows-amd64-lite.exe")
    download.value.delete()
    print("PASS nonblocking first login, dismiss, Windows download and 360px layout",flush=True)
    env = dict(os.environ, STUDIO_TEST_ENROLL_ORIGIN=origin, STUDIO_TEST_ENROLL_CA=str(cert))
    with (work / "enrollment.log").open("w") as log:
        peer = subprocess.Popen([str(args.protocol_test.resolve()),"-test.run=^TestBrowserEnrollmentProtocol$","-test.v"],
                                env=env, stdout=log, stderr=log)
        try:
            grant = panel.get_by_role("button", name="指纹一致，确认授权")
            expect(grant).to_be_disabled(timeout=22000)
            layout("confirm")
            panel.get_by_text("读取 WeLink 会议和转写", exact=True).click()
            grant.click()
            expect(panel).to_contain_text("桌面助手已连接", timeout=18000)
            item, = page.request.get(path + "/summary").json()
            assert item["online"] and item["grants"]["meetings"] and not item["grants"]["browser"]
            print("PASS local discovery, automatic code exchange, explicit permission and online state",flush=True)
            denied = open_page("denied")
            denied.goto("/")
            expect(denied.get_by_text("浏览器未允许本机检测",exact=True)).to_be_visible()
            expect(denied.get_by_role("link",name="手动连接")).to_be_visible()
            expect(denied.get_by_role("link",name="下载并连接")).to_have_count(0)
            denied.context.close()
            print("PASS local network denial shows manual fallback without reinstall",flush=True)
            second = open_page()
            second.goto("/#/team?tenant=" + tenant)
            second.wait_for_function("""() => Object.keys(localStorage).some(k=>k.startsWith('teamops:welink-device:'))""")
            expect(second.locator('[aria-label="连接本机桌面助手"]')).to_have_count(0)
            assert len(second.request.get(path+"/summary").json()) == 1
            print("PASS new browser verifies this computer without another pairing or prompt",flush=True)
            devices["post"](page.request, path + "/" + item["id"] + "/revoke", {"confirmed": True})
            assert peer.wait(timeout=12) == 0 and not errors, errors
        finally:
            if peer.poll() is None:
                print("Enrollment did not finish",flush=True)
                peer.terminate()
                peer.wait(timeout=5)
            if peer.returncode:
                print((work/"enrollment.log").read_text()[-500:])


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--java",default="java")
    p.add_argument("--chromium")
    p.add_argument("--jar",type=Path,default=web["helpers"]["DEFAULT_JAR"])
    p.add_argument("--dist",type=Path,default=HERE.parent/"frontend/dist")
    p.add_argument("--packages",type=Path,required=True)
    p.add_argument("--protocol-test",type=Path,required=True)
    p.add_argument("--screenshots",type=Path)
    args = p.parse_args()
    if not __debug__:
        p.error("Run without -O")
    password=secrets.token_urlsafe(32)
    with tempfile.TemporaryDirectory(prefix="desktop-welcome-") as tmp:
        work=Path(tmp)
        cert,pin=devices["configure"](work,args.packages)
        os.environ["NODE_EXTRA_CA_CERTS"]=str(cert)
        with web["backend"](args.java,args.jar.resolve(),work,password) as port, sync_playwright() as pw:
            with pw.chromium.launch(executable_path=args.chromium,
                    args=["--ignore-certificate-errors-spki-list="+pin]) as browser:
                verify(browser,args,"https://127.0.0.1:"+str(port),password,cert,work)


if __name__=="__main__":
    main()
