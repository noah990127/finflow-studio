"""Exercise the real Vue, Go discovery protocol and Java device API with disposable accounts.
Run go test -c in local-agent and pass the resulting executable with --protocol-test.
This does not run the Windows installer, change OS startup or access WeLink.
"""
import argparse
from contextlib import contextmanager
import json
from unittest.mock import patch
from teamops_bridge.v1 import Adapter
import os
from pathlib import Path
import runpy
import secrets
import subprocess
import tempfile
from urllib.parse import urlsplit

from playwright.sync_api import expect, sync_playwright

HERE = Path(__file__).resolve().parent
devices = runpy.run_path(str(HERE / "verify-teamops-device.py"))
web = devices["web"]
PERSONAL = "/api/teamops/personal/devices"


@contextmanager
def enrollment_peer(args, origin, cert, work, *, pair_only=False):
    env = dict(os.environ, STUDIO_TEST_ENROLL_ORIGIN=origin, STUDIO_TEST_ENROLL_CA=str(cert),
               STUDIO_TEST_ENROLL_PAIR_ONLY="1" if pair_only else "0")
    path = work / ("personal-enrollment.log" if pair_only else "enrollment.log")
    with path.open("w") as log:
        peer = subprocess.Popen([str(args.protocol_test.resolve()), "-test.run=^TestBrowserEnrollmentProtocol$", "-test.v"],
                                env=env, stdout=log, stderr=log)
        try:
            yield
            # Revocation must stop the peer before another test can bind the discovery port.
            assert peer.wait(timeout=12) == 0
        finally:
            if peer.poll() is None:
                peer.terminate()
                peer.wait(timeout=5)
            if peer.returncode:
                print(path.read_text()[-500:])


def verify(browser, args, origin, password, cert, work, tenant, adapter):
    errors = []
    base = "http://127.0.0.1:47831"
    def open_page(permission="granted", *, actor="organizer", secret=password):
        page = web["workbench"](browser, origin, args.dist.resolve(), actor, secret, 1280, errors)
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
    # An employee with no memberships must not be asked to create a team
    # merely to install the desktop helper or open the manual pairing flow.
    newcomer = "newcomer"
    invitation = devices["post"](page.request, "/api/auth/invitations", dict(username=newcomer, reset=False))
    employee_password = secrets.token_urlsafe(32)
    with browser.new_context(base_url=origin) as guest:
        devices["post"](guest.request, "/api/auth/accept-invite",
                        dict(token=invitation["token"], password=employee_password))
    personal = open_page(actor=newcomer, secret=employee_password)
    personal.set_viewport_size(dict(width=360, height=740))
    personal.goto("/")
    personal_url = personal.url
    if not args.legacy_organizations:
        # No team or desktop exists yet. Verify the real TLS + lease protocol with a
        # disposable corporate identity. Never touch an employee's login or CLI.
        check = "/api/teamops/my-wetask-account"
        feed = "/api/teamops/my-wetask-inbox"
        assert devices["post"](personal.request, check, {})["state"] == "CHECKING"
        assert adapter.check_account_once(lambda employee: "007" if employee == "007" else None)
        assert devices["post"](personal.request, check, {})["state"] == "CONNECTED"
        assert devices["post"](personal.request, feed, {})["enabled"]
        assert adapter.list_todos_once(lambda employee: ("007", [
            dict(employeeId="007", externalId="W-1", projectKey="private", title="核对个人工单", status="OPEN",
                 version=1, actions=["SUBMIT"])
        ]) if employee == "007" else None)
        task, = devices["post"](personal.request, feed, {})["items"]
        assert task["tenantId"] == "personal" and task["externalId"] == "W-1" and not task["actions"]
        assert not devices["post"](page.request, feed, {})["items"]
        print("PASS site delegation and private task feed before pairing or team membership, isolated by account",flush=True)
    welcome = personal.locator('[aria-label="连接本机桌面助手"]')
    target = PERSONAL + "/packages/windows-amd64"
    expect(welcome.get_by_role("link", name="下载并连接")).to_have_attribute("href", target)
    welcome.locator("summary").click()
    welcome.get_by_role("button", name="手动连接", exact=True).click()
    drawer = personal.get_by_role("dialog", name="桌面助手", exact=True)
    expect(drawer.get_by_role("link", name="下载 Windows x64", exact=True)).to_have_attribute("href", target)
    drawer.get_by_role("button", name="自动检测并连接本机", exact=True).click()
    expect(welcome.get_by_role("link", name="下载并连接")).to_have_attribute("href", target)
    assert personal.url == personal_url and personal.request.get("/api/teamops/tenants").json() == []
    with personal.expect_download() as download:
        welcome.get_by_role("link", name="下载并连接").click()
    assert download.value.suggested_filename.endswith("windows-amd64.exe") and urlsplit(download.value.url).path == target
    download.value.delete()
    with enrollment_peer(args, origin, cert, work, pair_only=True):
        expect(welcome.get_by_role("button", name="指纹一致，确认授权")).to_be_disabled(timeout=22000)
        pair = welcome.get_by_role("button", name="指纹一致，仅配对", exact=True)
        expect(pair).to_be_enabled()
        pair.click()
        expect(welcome).to_contain_text("桌面助手已连接", timeout=18000)
        expect(welcome).to_contain_text("未授予会议、发送或网页操作权限")
        expect(welcome.get_by_role("link", name="在本机扫码登录")).to_have_count(0)
        expect(welcome.get_by_role("button", name="管理权限和桌面提醒")).to_be_enabled()
        item, = personal.request.get(PERSONAL + "/summary").json()
        assert item["state"] == "ACTIVE" and item["online"] and item["capabilities"] == []
        assert all(item["grants"][key] is False for key in ("meetings", "send", "browser"))
        assert personal.request.get("/api/teamops/tenants").json() == [] and personal.url == personal_url
        devices["post"](personal.request, PERSONAL + "/" + item["id"] + "/revoke", {"confirmed": True})
    personal.context.close()
    print("PASS personal Windows onboarding, manual and automatic setup, no team or grants, revocation", flush=True)

    path = "/api/teamops/" + tenant + "/devices"
    pairing_requests = []
    page.on("request", lambda req: pairing_requests.append(urlsplit(req.url).path)
            if req.method == "POST" and req.url.endswith(("/pairing", "/quick-pair")) else None)
    panel = page.locator('[aria-label="连接本机桌面助手"]')
    page.goto("/")
    install = panel.get_by_role("link", name="下载并连接")
    expect(install).to_have_attribute("href", target)
    expect(panel).to_contain_text("Windows x64 安装包内置 Python 和独立浏览器")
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
    expect(panel.locator("a[download]")).to_have_count(1)
    expect(panel.get_by_role("button",name="手动连接")).to_be_visible()
    layout("options")
    panel.get_by_role("button", name="稍后再说").click()
    page.reload()
    page.wait_for_load_state("networkidle")
    expect(panel).to_have_count(0)
    page.evaluate("localStorage.clear()")
    page.reload()
    with page.expect_download() as download:
        install.click()
    assert download.value.suggested_filename.endswith("windows-amd64.exe") and urlsplit(download.value.url).path == target
    download.value.delete()
    print("PASS nonblocking first login, dismiss, Windows download and 360px layout",flush=True)
    with enrollment_peer(args, origin, cert, work):
        grant = panel.get_by_role("button", name="指纹一致，确认授权")
        expect(grant).to_be_disabled(timeout=22000)
        layout("confirm")
        panel.get_by_text("读取 WeLink 会议和转写", exact=True).click()
        expect(panel.get_by_role("button", name="指纹一致，仅配对")).to_have_count(0)
        grant.click()
        expect(panel).to_contain_text("桌面助手已连接", timeout=18000)
        assert pairing_requests == [PERSONAL + "/quick-pair"]
        item, = page.request.get(PERSONAL + "/summary").json()
        shared, = page.request.get(path + "/summary").json()
        assert all(shared[key] == item[key] for key in ("id", "fingerprint", "grants"))
        assert item["online"] and item["grants"]["meetings"] and not item["grants"]["browser"]
        print("PASS local discovery, automatic code exchange, explicit permission and online state",flush=True)
        # Protocol fixtures for the two enterprise responses. Exercise real
        # TLS, lease claim, receipt, UI and post-login recheck.
        scan = panel.get_by_role("link", name="在本机扫码登录")
        expect(scan).to_have_attribute("href", "databuddy-assistant://welink/")
        def attest(actual):
            for _ in range(60):
                if adapter.check_account_once(lambda employee: actual):
                    return
                # Keep Playwright routing the page's real API requests.
                page.wait_for_timeout(250)
            raise AssertionError("No account check scheduled")
        attest(None)
        authorize = panel.get_by_role("link", name="打开 WeTask 授权页")
        expect(authorize).to_have_attribute("href", "https://auth.example.test/wetask")
        layout("accounts")
        assert scan.evaluate("el => getComputedStyle(el).fontSize") == "14px"
        scan.focus()
        page.keyboard.press("Tab")
        assert authorize.evaluate("el=>el === document.activeElement")
        # Suppress OS navigation only. Both real UI actions should
        # start independent rechecks without another user click.
        for button in (scan, authorize):
            button.evaluate("""el => el.addEventListener('click', e => e.preventDefault(), {once:true})""")
            button.click()
        expect(panel).to_contain_text("完成后自动复查")
        Path(str(cert)+".authorized").touch()
        expect(panel).to_contain_text("正在核对个人授权", timeout=15000)
        attest("employee-a")
        expect(panel).to_contain_text("已登录，工号一致")
        expect(panel).to_contain_text("本人授权已验证")
        expect(panel.get_by_label("工作组织")).to_have_count(0)
        assert devices["post"](page.request, "/api/teamops/my-wetask-account", {})["state"] == "CONNECTED"
        if not args.legacy_organizations:
            for path_prefix in (PERSONAL, path):
                assert devices["post"](page.request, path_prefix+"/"+item["id"]+"/wetask-account", {})["state"] == "CONNECTED"
            assert not adapter.check_account_once(lambda _: None)
        print("PASS local QR and corporate portal actions, TLS bridge claim/receipt, recheck and layout",flush=True)
        denied = open_page("denied")
        denied.goto("/")
        # Separate production bundle boot on a cold browser from device detection.
        expect(denied.get_by_text("正在打开工作台", exact=True)).to_have_count(0, timeout=40000)
        expect(denied.get_by_text("浏览器未允许本机检测",exact=True)).to_be_visible()
        manual = denied.get_by_role("button", name="手动连接", exact=True)
        expect(manual).to_be_visible()
        expect(denied.get_by_role("link",name="下载并连接")).to_have_count(0)
        personal_url = denied.url
        manual.click()
        expect(denied.get_by_role("dialog", name="桌面助手", exact=True)).to_be_visible()
        expect(denied.get_by_role("button", name="刷新助手状态")).to_be_visible()
        assert denied.url == personal_url
        denied.context.close()
        print("PASS local network denial shows manual fallback without reinstall",flush=True)
        second = open_page()
        second.goto("/#/team?tenant=" + tenant)
        expect(second.get_by_role("navigation", name="团队工作台", exact=True)).to_be_visible(timeout=40000)
        second.wait_for_function("""() => Object.keys(localStorage).some(k=>k.startsWith('teamops:welink-device:'))""")
        expect(second.locator('[aria-label="连接本机桌面助手"]')).to_have_count(0)
        verified, = second.request.get(path + "/summary").json()
        assert verified["id"] == item["id"] and verified["fingerprint"] == item["fingerprint"]
        print("PASS new browser verifies this computer without another pairing or prompt",flush=True)
        devices["post"](page.request, path + "/" + item["id"] + "/revoke", {"confirmed": True})
        assert not any(d["state"] == "ACTIVE" for d in page.request.get(PERSONAL + "/summary").json())
        assert not errors, errors


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--legacy-organizations", action="store_true",help="Exercise the original organization-only bridge")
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
            req = pw.request.new_context(base_url=f"https://127.0.0.1:{port}")
            devices["post"](req,"/api/auth/login",dict(username="organizer",password=password))
            tenant, _ = devices["setup"](req, pw.request.new_context(base_url=f"https://127.0.0.1:{port}"))
        token=secrets.token_hex(32)
        policy=work/"policy.json"
        if args.legacy_organizations:
            connector=tenant
            config={"tenants":{tenant:dict(wetaskToken=token,people={"organizer":{"employeeId":"employee-a"}})}}
        else:
            connector="personal"
            config={"personalWeTask":dict(wetaskToken=token,sharedTenants=[tenant],
                        people={"organizer":{"employeeId":"employee-a"},"newcomer":{"employeeId":"007"}}),
                    "tenants":{tenant:dict(wetaskToken=secrets.token_hex(32))}}
        policy.write_text(json.dumps(config))
        portals=work/"portals.json"
        portals.write_text(json.dumps(dict(version=1,links={"wetask":"https://auth.example.test/wetask"})))
        with (work/"application.properties").open("a") as f:
            f.write(f"FINFLOW_COMPANY_PORTALS_FILE={portals}\n")
        with web["backend"](args.java,args.jar.resolve(),work,password,policy) as port, sync_playwright() as pw:
            with patch.dict(os.environ, TEAMOPS_BRIDGE_TOKEN=token, TEAMOPS_BRIDGE_TOKEN_FILE="",
                            TEAMOPS_BRIDGE_PROVIDER="wetask",TEAMOPS_BRIDGE_TENANT=connector,
                            TEAMOPS_BRIDGE_URL=f"https://127.0.0.1:{port}",TEAMOPS_BRIDGE_CA_FILE=str(cert)):
                adapter = Adapter(tenant=connector,provider="wetask")
            with pw.chromium.launch(executable_path=args.chromium,
                    args=["--ignore-certificate-errors-spki-list="+pin]) as browser:
                verify(browser,args,"https://127.0.0.1:"+str(port),password,cert,work,tenant,adapter)


if __name__=="__main__":
    main()
