"""Check recurring WeLink grants, minutes and verified assignment in Chromium over local TLS.

Build the Java 21 JAR and Vue app first. Requires Python 3.11+, cryptography,
Playwright Chromium and OpenSSL. Uses temporary H2 data, a disposable Ed25519 key
and a direct HTTPS device protocol client. No browser API is replaced. This test
does not contact a vendor or validate the company's CLI or signing service.
"""
import argparse
from base64 import b64encode
from datetime import UTC, datetime, timedelta
from hashlib import sha256
import os
from pathlib import Path
import runpy
import secrets
import tempfile
import time

from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
from cryptography.hazmat.primitives.serialization import Encoding, PublicFormat
from playwright.sync_api import expect, sync_playwright

HERE = Path(__file__).resolve().parent
device = runpy.run_path(str(HERE / "verify-teamops-device.py"))
web, button = device["web"], device["button"]
post, click_post, approved = device["post"], device["click_post"], device["approved"]
SERIES = "project-weekly"
PREVIOUS = dict(id="previous", title="交付周会", heldAt="2026-05-15T10:00:00+08:00", seriesId=SERIES)


def digest(text):
    return sha256(text.encode()).hexdigest()


def attest(key, tenant, item, task, text):
    from teamops_bridge.series import sign_series

    return sign_series(sign=key.sign, tenant=tenant, host="organizer", job_id=task["id"],
                       meeting_id=item["meetingId"], series_id=item["seriesId"],
                       held_at=item["heldAt"], title=item["title"], transcript=text,
                       participants=["alice"], verified_host_lines=[1])


class Desktop:
    """Speak the application protocol without any workbench cookie or CLI credentials."""
    def __init__(self, http):
        self.http = http
        self.headers = {}

    def call(self, route, **data):
        response = self.http.post("/device/teamops/" + route, headers=self.headers, data=data)
        assert response.ok, (route, response.status)
        return response.json()

    def pair(self, page, drawer, devices):
        code = device["issue_code"](page, drawer, devices, "CLI")
        secret = secrets.token_urlsafe(32)
        result = self.call("pair", code=code, name="工作电脑", secret=secret,
                           capabilities=["LIST", "IMPORT"], targets=[], meetingSource="CLI")
        assert result["actor"] == "organizer"
        self.headers = {"Authorization": "Bearer " + result["deviceId"] + "." + secret}
        path = devices + "/" + result["deviceId"]
        button(drawer, "刷新助手状态").click()
        expect(drawer.locator(".fingerprint")).to_have_text(result["fingerprint"])
        drawer.get_by_label("我已核对设备指纹").check()
        click_post(page, button(drawer, "确认配对"), path + "/approve")
        assert not self.call("claim", mode="LOGIN").get("job")
        return path

    def claim(self, kind):
        claim = self.call("claim", mode="LOGIN")
        assert claim["state"] == "ACTIVE" and claim["job"]["kind"] == kind
        return claim["job"]

    def finish(self, task, **result):
        for _ in range(2):  # Lost acknowledgement, same lease and bytes.
            assert self.call("receipt", id=task["id"], lease=task["lease"],
                             outcome="SUCCESS", result=result)["accepted"]

    def completed(self, rule, key, title):
        # Distinct instants strictly after the grant even at whole-second resolution.
        start = datetime.now(UTC).replace(microsecond=0) + timedelta(seconds=1)
        end = start + timedelta(seconds=1)
        time.sleep(max(0, end.timestamp() - time.time()) + .05)
        item = dict(bindingId=rule["id"], version=rule["version"], meetingId=key,
                    seriesId=SERIES, title=title, heldAt=start.isoformat(), endedAt=end.isoformat())
        for _ in range(2):  # The next discovery cycle found the same session again.
            assert self.call("series/ready", **item)["accepted"]
        job = self.claim("IMPORT")
        assert job["input"] == dict(meetingId=key, automatic="1")
        return item, job


def check_layout(page, region):
    for width in (360, 1280):
        page.set_viewport_size(dict(width=width, height=840))
        web["fits"](page)
        assert region.evaluate("el => el.scrollWidth <= el.clientWidth + 1")
        sizes = region.locator("summary, label, input[type=number], textarea, button").evaluate_all(
            "elements => elements.map(el => getComputedStyle(el).fontSize)")
        assert set(sizes) == {"14px"}, (width, sizes)


def bind(page, desktop, tenant, project):
    devices = "/api/teamops/" + tenant + "/devices"
    page.goto("/#/team?tenant=" + tenant)
    button(page.get_by_role("navigation", name="团队工作台"), "项目").click()
    button(page.get_by_role("article").filter(has=button(page, "验收项目")), "项目连接").click()
    panel = page.locator(".welink-project-meetings")
    button(panel, "从 WeLink 选择会议").click()
    drawer = page.locator(".welink-assistant")
    path = desktop.pair(page, drawer, devices)
    day = PREVIOUS["heldAt"][:10]
    drawer.get_by_label("会议日期").fill(day)
    click_post(page, button(drawer, "获取会议列表"), path + "/jobs")
    job = desktop.claim("LIST")
    assert job["input"] == dict(date=day)
    desktop.finish(job, meetings=[PREVIOUS])
    button(drawer, "刷新助手状态").click()
    bound = click_post(page, button(drawer.locator(".source"), "绑定整个周期"), path + "/bindings")
    assert bound.request.post_data_json["projectId"] == project
    expect(drawer.locator(".source")).to_contain_text("已绑定整个周期")
    page.keyboard.press("Escape")
    expect(drawer).not_to_be_visible()
    expect(panel.locator(".bound")).to_contain_text(PREVIOUS["title"])
    print("PASS paired CLI meeting source and bound one series in the project", flush=True)
    return panel, path + "/bindings/" + bound.json()["id"] + "/automation"


def verify(page, employee, desktop, key, tenant, project):
    base = "/api/teamops/" + tenant
    devices = base + "/devices"
    member = employee.request
    panel, path = bind(page, desktop, tenant, project)

    def state():
        binding, = page.request.get(devices).json()["bindings"]
        return binding["automation"]

    controls = panel.locator(".bound .series-automation")
    summary = controls.locator("summary")
    expect(summary).to_contain_text("手动")
    assert not state()["enabled"] and not desktop.call("series")["rules"]
    summary.focus()
    summary.press("Enter")
    model = controls.get_by_role("checkbox", name="允许组织模型整理纪要")
    assign = controls.get_by_role("checkbox", name="自动派发已核验的明确交办")
    expect(model).not_to_be_checked()
    expect(assign).not_to_be_checked()
    page.keyboard.press("Tab")
    expect(model).to_be_focused()
    page.keyboard.press("Tab")
    expect(assign).to_be_focused()
    assign.press("Space")
    expect(assign).to_be_checked()
    recovery = controls.get_by_role("checkbox", name="将补查范围从 3 天延长至 30 天")
    expect(recovery).not_to_be_checked()
    recovery.check()
    expect(controls).to_contain_text("不会补派旧任务")
    check_layout(page, controls)
    enable = click_post(page, button(controls, "授权并开启"), path)
    body = enable.request.post_data_json
    assert body["confirmed"] and body["enabled"] and body["autoAssign"] and not body["allowModel"] and body["recover"]
    expect(summary).to_contain_text("已开启")
    assert member.post(path, data=body).status == 403
    assert not member.get(devices).json().get("bindings")
    scope = desktop.call("series")
    rule, = scope["rules"]
    assert set(scope) == {"rules", "dates"} and 1 <= len(scope["dates"]) <= 3
    assert set(rule) == {"id", "version", "since", "seriesHash"}
    assert rule["id"] in path and rule["version"] == state()["version"]
    assert rule["seriesHash"] == digest("SERIES\n" + SERIES)
    assert rule["since"] and scope["dates"] and SERIES not in str(scope)
    assert page.request.get(base + "/meetings").json()["total"] == 0
    print("PASS one owner grant restricted to the series, no retroactive import", flush=True)
    assert state()["recover"] and not state().get("checkedAt")
    desktop.headers["X-Databuddy-Series"] = "2"
    failed = desktop.call("series")
    assert desktop.call("series/checked", scanId=failed["scanId"], success=False)["accepted"]
    assert state()["checkFailedAt"] and not state().get("checkedAt")
    expect(controls).to_contain_text("上次检查未完成", timeout=20000)
    retry = desktop.call("series")
    assert desktop.call("series/checked", scanId=retry["scanId"], success=True)["accepted"]
    assert state()["checkedAt"] and not state().get("checkFailedAt")
    expect(controls).to_contain_text("最近检查成功", timeout=20000)
    print("PASS explicit catch-up consent, unsuccessful check and successful device receipt", flush=True)

    # The assignee's workbench is open before any meeting finishes.
    with employee.expect_response(lambda r: "/api/teamops/inbox?" in r.url) as initial:
        employee.goto("/#/")
    assert initial.value.json()["total"] == 0
    _, job = desktop.completed(rule, "unsigned", "第一次复盘")
    desktop.finish(job, text="主持人：陈静跟进库存核对。")
    review = state()
    assert review["lastState"] == "REVIEW" and review["assigned"] == 0 and review["meetingId"]
    assert page.request.get(base + "/tasks").json()["total"] == 0
    expect(controls.locator(".series-result")).to_contain_text("待核对", timeout=20000)
    print("PASS unsigned transcript saved for private review without assigning a task", flush=True)

    item, job = desktop.completed(rule, "verified", "第二次复盘")
    text = "主持人：陈静跟进预算复核。\n同事：陈静跟进客户回访。"
    desktop.finish(job, text=text, attestation=attest(key, tenant, item, job, text))
    assert not desktop.call("claim").get("job")
    current = state()
    assert current["lastState"] == "ASSIGNED" and current["assigned"] == 1
    assert current["meetingId"] != review["meetingId"]
    meetings = base + "/meetings"
    assert page.request.get(meetings).json()["total"] == 2
    host_drafts=page.request.get(base + "/agenda").json()["desktopDrafts"]
    assert {m["meetingId"] for m in host_drafts}=={current["meetingId"],review["meetingId"]}
    assert not member.get(base + "/agenda").json()["desktopDrafts"]
    assert all(text not in str(host_drafts) for text in ["预算复核","客户回访",SERIES,"attestation"])
    print("PASS local imports appear in the host agenda without an enterprise event adapter",flush=True)
    detail = meetings + "/" + current["meetingId"]
    draft = page.request.get(detail).json()
    assert draft["status"] == "DRAFT" and draft["projectId"] == project and draft["title"] == item["title"]
    assert member.get(meetings).json()["total"] == 0 and member.get(detail).status == 403
    assert page.request.get(base + "/tasks").json()["total"] == 1
    task_id, = draft["linkedTasks"].values()
    own = member.get(base + "/tasks/" + task_id).json()
    assert own["task"]["sourceType"] == "welink_auto" and own["task"]["owner"] == "alice"
    assert own["task"]["status"] == "PENDING_CLAIM" and "预算复核" in own["source"]["text"]
    assert "客户回访" not in str(own)
    button(employee.locator(".project-manager-toolbar"), "团队待办").click()
    expect(employee.locator("button.inbox-task")).to_have_count(1)
    expect(employee.locator("button.inbox-task")).to_contain_text("预算复核")
    expect(controls.locator(".series-result")).to_contain_text("已派发 1 项任务", timeout=20000)
    expect(controls.locator(".series-result")).to_contain_text("另有 1 条建议待核对")
    check_layout(page, controls)
    print("PASS verified host line assigned once, live mobile inbox and private minutes", flush=True)
    recap_path = path.removesuffix("/automation") + "/recap"
    assert member.get(recap_path).status == 403
    button(panel, "从 WeLink 选择会议").click()
    drawer = page.locator(".welink-assistant")
    future = (datetime.now(UTC) + timedelta(minutes=30)).astimezone(
        datetime.fromisoformat(PREVIOUS["heldAt"]).tzinfo).isoformat()
    drawer.get_by_label("会议日期").fill(future[:10])
    click_post(page, button(drawer, "获取会议列表"), path.split("/bindings/")[0] + "/jobs")
    upcoming = desktop.claim("LIST")
    desktop.finish(upcoming, meetings=[dict(PREVIOUS, id="next", heldAt=future)])
    button(drawer, "刷新助手状态").click()
    recap = drawer.locator(".source .series-recap")
    expect(recap).to_contain_text("上场未结 1 项")
    expect(recap).not_to_contain_text("预算复核")
    button(recap, "回顾上场行动项").click()
    expect(recap.locator("article")).to_have_count(1)
    expect(recap.locator("article a")).to_contain_text("预算复核")
    assert task_id in recap.locator("article a").get_attribute("href")
    expect(recap).not_to_contain_text("客户回访")
    page.keyboard.press("Escape")
    expect(drawer).not_to_be_visible()
    print("PASS upcoming series count before opening, task link, no private text or cross-user access", flush=True)

    history_path = path.removesuffix("/automation") + "/history"
    assert member.get(history_path).status == 403
    with page.expect_response(lambda r: r.url.endswith(history_path + "?page=1")) as response:
        button(controls, "近 30 天处理记录").click()
    receipts = response.value.json()
    assert len(receipts["items"]) == 2 and not receipts["more"]
    assert all(value not in str(receipts) for value in ("预算复核", "客户回访", "库存核对", "attestation", SERIES))
    history = controls.get_by_role("region", name="周期处理记录")
    expect(history.locator("article")).to_have_count(2)
    expect(history).to_contain_text("未核实交办凭证")
    expect(history).to_contain_text("另有 1 条建议待核对")
    check_layout(page, controls)
    button(controls, "收起处理记录").click()
    print("PASS private per-occurrence history, partial assignment and missing proof, 360/1280", flush=True)

    if controls.get_attribute("open") is None:
        summary.click()
    pause = click_post(page, button(controls, "暂停自动处理"), path)
    assert not pause.request.post_data_json["enabled"]
    expect(summary).to_contain_text("已暂停")
    assert not state()["enabled"] and not desktop.call("series")["rules"]
    assert page.request.get(meetings).json()["total"] == 2
    assert page.request.get(base + "/tasks").json()["total"] == 1
    print("PASS pausing stopped discovery while preserving private drafts and assigned tasks", flush=True)
    button(controls, "打开纪要").click()
    expect(page.locator(".meeting-content")).to_contain_text(item["title"])
    expect(page.locator(".meeting-content")).to_contain_text("预算复核")
    web["fits"](page)
    print("PASS owner reopened the latest private minutes from the project", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", default="java")
    parser.add_argument("--jar", type=Path, default=web["helpers"]["DEFAULT_JAR"])
    parser.add_argument("--dist", type=Path, default=HERE.parent / "frontend" / "dist")
    parser.add_argument("--chromium")
    args = parser.parse_args()
    if not __debug__ or not (args.jar.is_file() and (args.dist / "index.html").is_file()):
        parser.error("Build the backend and frontend first and run without -O")
    key = Ed25519PrivateKey.generate()
    public = key.public_key().public_bytes(Encoding.DER, PublicFormat.SubjectPublicKeyInfo)
    passwords = [secrets.token_urlsafe(32) for _ in range(2)]
    with tempfile.TemporaryDirectory(prefix="teamops-series-") as tmp:
        work = Path(tmp).resolve()
        cert, pin = device["configure"](work, None)
        with (work / "application.properties").open("a", encoding="utf-8") as file:
            file.write("finflow.teamops.series-public-key=" + b64encode(public).decode() + "\n")
        os.environ["NODE_EXTRA_CA_CERTS"] = str(cert)
        with web["backend"](args.java, args.jar.resolve(), work, passwords[0]) as port, sync_playwright() as pw:
            origin = f"https://127.0.0.1:{port}"
            errors = []
            with pw.chromium.launch(executable_path=args.chromium,
                                    args=["--ignore-certificate-errors-spki-list=" + pin]) as browser:
                tenant, project = create_project(browser, origin, passwords)
                page = web["workbench"](browser, origin, args.dist.resolve(), "organizer", passwords[0], 1280, errors)
                employee = web["workbench"](browser, origin, args.dist.resolve(), "alice", passwords[1], 360, errors)
                with browser.new_context(base_url=origin) as client:
                    verify(page, employee, Desktop(client.request), key, tenant, project)
                assert not errors, errors


def create_project(browser, origin, passwords):
    with browser.new_context(base_url=origin) as admin, browser.new_context(base_url=origin) as employee:
        post(admin.request, "/api/auth/login", dict(username="organizer", password=passwords[0]))
        tenant = post(admin.request, "/api/teamops/tenants", approved(name=device["TEAM"]))["id"]
        base = "/api/teamops/" + tenant
        invite = post(admin.request, "/api/auth/invitations", dict(username="alice", reset=False))
        post(employee.request, "/api/auth/accept-invite", dict(token=invite["token"], password=passwords[1]))
        post(admin.request, base + "/members", approved(username="alice", displayName="陈静", role="MEMBER",
                                                       unitId="", enabled=True, version=0))
        project = post(admin.request, base + "/projects", approved(name="验收项目", owner="organizer",
                                                                  memberIds=["alice"]))
        return tenant, project["id"]


if __name__ == "__main__":
    main()
