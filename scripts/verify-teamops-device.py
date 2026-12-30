"""Verify the production Vue app, packaged Java server and Go agent on loopback HTTPS/WSS.

Build the backend, frontend and local-agent, then run with --agent /path/to/local-agent.
For download checks, pass --packages pointing to the output of package-teamops-device.py.
Requires Java 21, OpenSSL, Python 3.11+ and Playwright Chromium. Uses only a temporary
H2 database, local accounts and disposable TXT and JSON meeting exports. A real
export-only assistant must not be able to enroll with a local WeLink CLI code.
"""
import argparse
from base64 import b64encode
from contextlib import contextmanager
from hashlib import sha256
import json
import os
from pathlib import Path
import re
import runpy
import secrets
import subprocess
import tempfile
import time
from uuid import uuid4

from playwright.sync_api import expect, sync_playwright

HERE = Path(__file__).resolve().parent
web = runpy.run_path(str(HERE / "verify-teamops-handoff.py"))
button, approved = web["button"], web["helpers"]["approved"]
TEAM = "桌面助手验收"
MEETING = dict(id="review-01", title="交付评审会", heldAt="2026-05-13T09:30:00+08:00",
               text="林总：决策：分两批上线\n林总：行动项：陈静明天提交首批验收报告")
OTHER_TITLE, OTHER_TEXT = "预算沟通会", "林总：下周再讨论预算变化"


def configure(work, packages):
    # Use the same short-lived certificate for Spring, the Go agent and Playwright.
    cert, key = work / "loopback.crt", work / "loopback.key"
    subprocess.run(["openssl", "req", "-new", "-newkey", "rsa:2048", "-x509", "-nodes", "-days", "1",
                    "-subj", "/CN=127.0.0.1", "-addext", "subjectAltName=IP:127.0.0.1", "-keyout", key,
                    "-out", cert], check=True, stderr=subprocess.DEVNULL)
    public = subprocess.check_output(["openssl", "pkey", "-in", key, "-pubout", "-outform", "DER"])
    with (work / "application.properties").open("w", encoding="utf-8") as out:
        out.write(f"server.ssl.enabled=true\nserver.ssl.certificate={cert.as_uri()}\n"
                  f"server.ssl.certificate-private-key={key.as_uri()}\n")
        if packages:
            digest = sha256((packages / "SHA256SUMS").read_bytes()).hexdigest()
            out.write(f"finflow.teamops.device-package-path={packages.resolve().as_posix()}\n"
                      f"finflow.teamops.device-manifest-sha256={digest}\n")
    return cert, b64encode(sha256(public).digest()).decode()


def post(client, path, body):
    auth = path in ("/api/auth/login", "/api/auth/accept-invite")
    response = client.post(path, data=body, timeout=web["test_auth_timeout"]() if auth else None)
    assert response.ok, (path, response.status)
    return response.json()


def setup(owner, member):
    tenant = post(owner, "/api/teamops/tenants", approved(name=TEAM))["id"]
    base = "/api/teamops/" + tenant
    invite = post(owner, "/api/auth/invitations", dict(username="alice", reset=False))
    password = secrets.token_urlsafe(32)
    post(member, "/api/auth/accept-invite", dict(token=invite["token"], password=password))
    post(member, "/api/auth/login", dict(username="alice", password=password))
    post(owner, base + "/members", approved(username="alice", displayName="陈静", role="MEMBER",
                                          unitId="", enabled=True, version=0))
    project = post(owner, base + "/projects", approved(name="验收项目", owner="organizer", memberIds=["alice"]))
    return tenant, project["id"]


def click_post(page, target, suffix):
    with page.expect_response(lambda r: r.request.method == "POST" and r.url.endswith(suffix)) as result:
        target.click()
    response = result.value
    assert response.ok, (suffix, response.status)
    return response


def check_packages(page, drawer, origin, path, packages):
    lines = (packages / "SHA256SUMS").read_text(encoding="ascii").splitlines()
    files = {name: digest for digest, name in (line.split("  ") for line in lines)}
    assert files
    items = page.request.get(path).json()["items"]
    drawer.get_by_text("核对安装包 SHA-256", exact=True).click()
    other = drawer.get_by_text("其他系统", exact=True)
    if other.count():
        other.click()
    if any(i["target"] == "windows-amd64" and i.get("format") == "exe" for i in items):
        installer = drawer.get_by_role("link", name="下载 Windows x64", exact=True)
        expect(installer).to_have_attribute("href", path + "/windows-amd64")
        original = page.viewport_size
        for width in (360,1280):
            page.set_viewport_size(dict(width=width,height=840))
            expect(installer).to_be_visible()
            web["fits"](page)
            assert installer.evaluate("e=>e.getBoundingClientRect().right <= window.innerWidth")
        if original:
            page.set_viewport_size(original)
    with page.context.browser.new_context(base_url=origin) as anonymous:
        assert anonymous.request.get(path).status == 401
        for item in items:
            target = item["target"]
            name = f"databuddy-local-agent-{target}.{item.get('format','zip')}"
            digest = files.pop(name)
            assert item["sha256"] == digest
            expect(drawer.get_by_text(digest, exact=True)).to_be_visible()
            link = drawer.locator(f'a[href="{path}/{target}"]')
            expect(link).to_contain_text("下载")
            with page.expect_download() as download:
                link.click()
            archive = download.value
            assert anonymous.request.get(archive.url).status == 401
            assert archive.suggested_filename == name
            with archive.path().open("rb") as stream:
                from hashlib import file_digest
                assert file_digest(stream,"sha256").hexdigest() == digest
    assert not files
    print("PASS authenticated Chromium downloads and SHA-256 for", len(items), "packages", flush=True)


def enroll_export(agent, work, cert, origin, code, directory):
    config = work / "welink.json"
    config.write_text(json.dumps({"exportDir": str(work / "exports")}), encoding="utf-8")
    config.chmod(0o600)

    result = subprocess.run([agent, "pair", "--server", origin, "--name", "办公电脑", "--ca", cert,
                             "--config", config, "--state-dir", work / directory], cwd=work, timeout=20,
                            input=code + "\n", encoding="utf-8", capture_output=True)
    assert code not in result.stdout + result.stderr
    return result


def connect(agent, work, cert, origin, code, actor):
    result = enroll_export(agent, work, cert, origin, code, "state")
    result.check_returncode()
    assert actor in result.stdout and "设备指纹" in result.stdout
    assert enroll_export(agent, work, cert, origin, code, "second-device").returncode != 0
    return re.search(r"[0-9A-F]{12}", result.stdout).group()


def issue_code(page, drawer, devices, expected_source):
    response = click_post(page, button(drawer, "生成配对码"), devices + "/pairing")
    assert response.request.post_data_json["meetingSource"] == expected_source
    assert response.json()["meetingSource"] == expected_source
    code = drawer.locator(".pairing-code").inner_text().strip()
    assert code == response.json()["code"] and re.fullmatch(r"[A-Z2-7]{20}", code)
    return code


def pair(page, drawer, member, devices, agent, work, cert, origin):
    exports = work / "exports"
    exports.mkdir(mode=0o700)
    (exports / "review.json").write_text(json.dumps(MEETING, ensure_ascii=False), encoding="utf-8")
    (exports / f"{MEETING['heldAt'][:10]}_1100_{OTHER_TITLE}.txt").write_text(OTHER_TEXT, encoding="utf-8")
    expect(drawer.get_by_role("radio", name="本机 WeLink CLI", exact=True)).to_be_checked()
    cli_code = issue_code(page, drawer, devices, "CLI")
    rejected = enroll_export(agent, work, cert, origin, cli_code, "state")
    assert rejected.returncode != 0 and "会议来源" in rejected.stderr
    assert not (work / "state" / "device.dat").exists()
    panel = page.request.get(devices).json()
    assert not panel["devices"] and not panel["jobs"]
    print("PASS local CLI is the web default and the server refuses export-only enrollment", flush=True)

    drawer.get_by_role("radio", name="转写文件夹", exact=True).check()
    expect(drawer.locator(".pairing-code")).to_have_count(0)
    code = issue_code(page, drawer, devices, "EXPORT")
    assert code != cli_code
    fingerprint = connect(agent, work, cert, origin, code, "organizer")
    button(drawer, "刷新助手状态").click()
    expect(drawer).to_contain_text(fingerprint)
    pending, = page.request.get(devices).json()["devices"]
    assert pending["state"] == "PENDING" and pending["fingerprint"] == fingerprint
    assert pending["meetingSource"] == "EXPORT"
    device = devices + "/" + pending["id"]
    assert member.post(device + "/approve", data=dict(confirmed=True, fingerprint=fingerprint)).status == 403
    confirm = button(drawer, "确认配对")
    expect(confirm).to_be_disabled()
    drawer.get_by_label("我已核对设备指纹").check()
    click_post(page, confirm, device + "/approve")
    expect(button(drawer, "获取会议列表")).to_be_visible()
    expect(button(drawer, "发送消息")).to_have_count(0)
    expect(drawer).to_contain_text("离线")
    web["fits"](page)
    print("PASS one-time code via stdin, matching account and fingerprint, owner-only approval", flush=True)
    return device


def wait_log(process, log, text):
    deadline = time.monotonic() + 15
    while process.poll() is None and time.monotonic() < deadline:
        if text in log.read_text(encoding="utf-8"):
            return
        time.sleep(.1)
    raise AssertionError("Agent did not report " + text)


@contextmanager
def running(agent, work):
    log = work / "agent.log"
    with log.open("wb") as output:
        process = subprocess.Popen([agent, "run", "--state-dir", work / "state"], cwd=work,
                                   stdin=subprocess.DEVNULL, stdout=output, stderr=subprocess.STDOUT)
        try:
            wait_log(process, log, "WebSocket 已连接")
            wait_log(process, log, "设备已授权")
            yield process, log
        finally:
            if process.poll() is None:
                process.kill()
                process.wait(timeout=10)


@contextmanager
def member_desktop(member, devices, agent, work, cert, origin):
    # Same display name, same day, separate account and export folder.
    assert member.get(devices).json() == {"devices": [], "jobs": []}
    folder = work / "exports"
    folder.mkdir(mode=0o700, parents=True)
    day = MEETING["heldAt"][:10]
    (folder / f"{day}_1000_成员周会.txt").write_text("陈静：准备周报", encoding="utf-8")
    code = post(member, devices + "/pairing", dict(confirmed=True, meetingSource="EXPORT"))["code"]
    fingerprint = connect(agent, work, cert, origin, code, "alice")
    pending, = member.get(devices).json()["devices"]
    device = devices + "/" + pending["id"]
    post(member, device + "/approve", dict(confirmed=True, fingerprint=fingerprint))
    with running(agent, work) as (process, log):
        job = post(member, device + "/jobs", approved(kind="LIST", date=day))
        wait_log(process, log, "WebSocket 收到唤醒")
        yield
        panel = member.get(devices).json()
        current, = panel["devices"]
        listing, = panel["jobs"]
        assert process.poll() is None and current["online"] and current["id"] == pending["id"]
        assert listing["id"] == job["id"] and listing["state"] == "SUCCEEDED"
        assert [entry["title"] for entry in listing["meetings"]] == ["成员周会"]
        print("PASS simultaneous desktops kept separate through owner revocation", flush=True)


def check_draft(page, member, drawer, base, project, device):
    button(drawer.locator(".source").filter(has_text=MEETING["title"]), "导入转写").click()
    drawer.get_by_label("关联项目").select_option(project)
    generate = button(drawer, "生成私密草稿")
    expect(generate).to_be_disabled()
    drawer.get_by_label("我已获得转写内容的导入授权").check()
    response = click_post(page, generate, device + "/jobs")
    payload = response.request.post_data_json
    assert payload["meetingId"] == MEETING["id"] and payload["consent"] and not payload["allowModel"]
    open_draft = button(drawer, "打开草稿")
    expect(open_draft).to_be_visible(timeout=20000)
    web["fits"](page)
    # A transport retry replays the result. A separate import of that meeting conflicts.
    replay = post(page.request, device + "/jobs", payload)
    assert replay["id"] == response.json()["id"]
    assert page.request.post(device + "/jobs", data=dict(payload, requestId=str(uuid4()))).status == 409
    meetings = base + "/meetings"
    meeting, = page.request.get(meetings).json()["items"]
    detail = meetings + "/" + meeting["id"]
    draft = page.request.get(detail).json()
    assert draft["status"] == "DRAFT" and draft["projectId"] == project
    assert any("首批验收报告" in part["text"] for part in draft["segments"])
    assert "预算变化" not in str(draft)
    assert page.request.get(base + "/tasks").json()["total"] == 0
    assert member.get(meetings).json()["total"] == 0 and member.get(detail).status == 403
    open_draft.click()
    record = page.locator(".meeting-content")
    expect(record).to_contain_text(MEETING["title"])
    expect(record).to_contain_text("分两批上线")
    web["fits"](page)
    print("PASS explicit consent, one private draft across retries, no tasks or project-member access", flush=True)


def check_fresh_browser(page, origin, dist, password, errors, tenant, device_id):
    other = web["workbench"](page.context.browser, origin, dist, "organizer", password, 360, errors)
    try:
        other.goto("/#/team?tenant=" + tenant)
        button(other, "桌面助手").click()
        drawer = other.locator(".welink-assistant")
        selector = drawer.get_by_label("执行电脑", exact=True)
        expect(selector).to_have_value("")
        expect(button(drawer, "获取会议列表")).to_have_count(0)
        selector.select_option(device_id)
        expect(button(drawer, "获取会议列表")).to_be_visible()
        web["fits"](other)
        other.reload()
        button(other, "桌面助手").click()
        expect(button(drawer, "获取会议列表")).to_be_visible()
        assert not other.request.get("/api/teamops/" + tenant + "/devices").json()["jobs"]
        print("PASS a fresh browser requires explicit selection even with a single paired computer", flush=True)
    finally:
        other.context.close()


def check_assistant(page,tenant,device,errors):
    # Same approved browser profile. Both surfaces must list metadata without importing or posting to a project.
    other=page.context.new_page()
    other.on("pageerror",lambda error: errors.append(str(error)))
    other.set_default_timeout(14000)
    writes=[]
    other.on("request",lambda req: writes.append(req.url) if req.method=="POST" else None)
    try:
        other.goto("/#/team?tenant="+tenant)
        prompt=other.get_by_label("查询团队进展",exact=True)
        prompt.fill("看一下我现在有哪些会议")
        prompt.press("Enter")
        expect(other.locator(".answer-list")).to_contain_text("已核对",timeout=18000)
        for width in (360,1280):
            other.set_viewport_size(dict(width=width,height=840))
            prompt.fill("2026-05-13有哪些会议")
            prompt.press("Enter")
            result=other.locator(".answer-list")
            expect(result).to_contain_text(MEETING["title"],timeout=18000)
            expect(result).not_to_contain_text("行动项")
            expect(result).to_contain_text(OTHER_TITLE)
            assert result.evaluate("el => el.scrollWidth <= el.clientWidth + 1")
            web["fits"](other)
        prompt.fill("那明天呢？")
        prompt.press("Enter")
        expect(other.locator(".response h2")).to_contain_text("明天有哪些会议")
        expect(other.locator(".answer-list")).to_contain_text("已核对",timeout=18000)
        other.goto("/#/")
        panel=other.locator(".project-shell.is-landing")
        panel.get_by_label("个人工作目标",exact=True).fill("只读日程核对")
        button(panel,"准备草稿").click()
        composer=other.get_by_label("向 Agent 发送消息",exact=True)
        expect(composer).to_have_value("只读日程核对",timeout=15000)
        writes.clear()
        composer.fill("2026-05-13有哪些会议")
        composer.press("Enter")
        expect(other.locator(".personal-answer")).to_contain_text(MEETING["title"],timeout=18000)
        assert len([url for url in writes if url.endswith(device+"/jobs")])==1, writes
        assert not any("/messages" in url or "/runs" in url or "/meetings" in url for url in writes)
        expect(composer).to_have_value("")
        assert not errors,errors
        print("PASS private team and personal queries, real desktop listing, follow-up, no import or project run",flush=True)
    finally:
        other.close()


def verify(page, member, args, work, cert, origin, password, errors):
    agent, packages, screenshots = args.agent.resolve(), args.packages, args.screenshots
    tenant, project = setup(page.request, member)
    base = "/api/teamops/" + tenant
    devices = base + "/devices"
    page.goto("/#/team?tenant=" + tenant)
    button(page, "桌面助手").click()
    drawer = page.locator(".welink-assistant")
    if packages:
        check_packages(page, drawer, origin, devices + "/packages", packages)
    device = pair(page, drawer, member, devices, agent, work, cert, origin)
    check_fresh_browser(page, origin, args.dist.resolve(), password, errors, tenant, device.rsplit("/", 1)[1])

    # The paired agent has never started. Leave no opportunity for a claim to race cancellation.
    drawer.get_by_label("会议日期").fill(MEETING["heldAt"][:10])
    fetch = button(drawer, "获取会议列表")
    click_post(page, fetch, device + "/jobs")
    queued, = page.request.get(devices).json()["jobs"]
    assert queued["state"] == "QUEUED"
    cancel = devices + "/jobs/" + queued["id"] + "/cancel"
    assert member.post(cancel, data=dict(confirmed=True)).status == 403
    click_post(page, button(drawer, "取消排队"), cancel)
    expect(drawer).to_contain_text("已取消")
    assert page.request.get(devices).json()["jobs"][0]["state"] == "CANCELLED"
    print("PASS offline queue and cancellation", flush=True)

    with (running(agent, work) as (process, log),
          member_desktop(member, devices, agent, work / "alice", cert, origin)):
        assert "WebSocket 收到唤醒" not in log.read_text(encoding="utf-8")
        response = click_post(page, fetch, device + "/jobs")
        wait_log(process, log, "WebSocket 收到唤醒")
        expect(drawer).to_contain_text(MEETING["title"], timeout=20000)
        expect(drawer).to_contain_text(OTHER_TITLE)
        expect(drawer).to_contain_text("在线")
        listing, = [j for j in page.request.get(devices).json()["jobs"] if j["state"] == "SUCCEEDED"]
        assert listing["id"] == response.json()["id"] and listing["kind"] == "LIST"
        assert {item["title"] for item in listing["meetings"]} == {MEETING["title"], OTHER_TITLE}
        assert all(set(item) == {"id", "title", "heldAt"} for item in listing["meetings"])
        assert page.request.get(base + "/meetings").json()["total"] == 0
        for width in (1280, 360):
            page.set_viewport_size({"width": width, "height": 840})
            web["fits"](page)
            assert drawer.evaluate("el => el.scrollWidth <= el.clientWidth + 1")
            if screenshots:
                page.screenshot(path=screenshots / f"welink-{width}.png", animations="disabled",
                                mask=[drawer.locator(".pairing-code")])
        print("PASS WSS wake, metadata-only TXT and JSON listing, desktop and 360px mobile layout", flush=True)
        check_assistant(page,tenant,device,errors)
        check_draft(page, member, drawer, base, project, device)
        button(page, "从 WeLink 导入").click()
        drawer.get_by_text("设备管理", exact=True).click()
        button(drawer, "撤销授权").click()
        click_post(page, button(page, "确认撤销"), device + "/revoke")
        assert process.wait(timeout=45) != 0 and "设备凭据已失效" in log.read_text(encoding="utf-8")
        revoked, = page.request.get(devices).json()["devices"]
        assert revoked["state"] == "REVOKED" and not revoked["online"]
        print("PASS revocation stops the running agent", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", default="java")
    parser.add_argument("--jar", type=Path, default=web["helpers"]["DEFAULT_JAR"])
    parser.add_argument("--dist", type=Path, default=HERE.parent / "frontend" / "dist")
    parser.add_argument("--agent", type=Path, required=True)
    parser.add_argument("--chromium")
    parser.add_argument("--screenshots", type=Path, help="Optional directory for desktop and mobile meeting lists")
    parser.add_argument("--packages", type=Path, help="Optional local directory of EXEs or ZIPs and SHA256SUMS")
    args = parser.parse_args()
    if not __debug__ or not all(p.is_file() for p in (args.agent, args.jar, args.dist / "index.html")):
        parser.error("Build local-agent, Java and Vue first, and run Python without -O")
    password = secrets.token_urlsafe(32)
    with tempfile.TemporaryDirectory(prefix="teamops-device-") as tmp:
        work = Path(tmp).resolve()
        cert, pin = configure(work, args.packages)
        os.environ["NODE_EXTRA_CA_CERTS"] = str(cert)
        with web["backend"](args.java, args.jar.resolve(), work, password) as port, sync_playwright() as pw:
            origin = f"https://127.0.0.1:{port}"
            errors = []
            with pw.chromium.launch(executable_path=args.chromium,
                                    args=["--ignore-certificate-errors-spki-list=" + pin]) as browser:
                page = web["workbench"](browser, origin, args.dist.resolve(), "organizer", password, 1280, errors)
                member = browser.new_context(base_url=origin).request
                verify(page, member, args, work, cert, origin, password, errors)
                assert not errors, errors


if __name__ == "__main__":
    main()
