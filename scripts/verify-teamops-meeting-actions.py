"""Verify authenticated meeting actions on a disposable Studio JAR and H2 database.

Uses loopback HTTP, an unavailable model worker and a synthetic desktop LIST receipt.
Requires Python 3.11+ and Java 21. No external accounts or desktop software are used.
Add --ui to also exercise the production Vue build with Playwright Chromium.
"""
import argparse
from contextlib import closing
from http.client import HTTPConnection
import json
from pathlib import Path
import runpy
import secrets
import tempfile

HERE = Path(__file__).resolve().parent
helper = runpy.run_path(str(HERE / "verify-teamops-enterprise.py"))
Client = helper["Client"]


def desktop(port, user, devices):
    pairing = user.call(devices + "/pairing", dict(confirmed=True, meetingSource="CLI"))
    key = secrets.token_urlsafe(32)
    grant = Client(port).call("/device/teamops/pair", dict(
        code=pairing["code"], name="验收电脑", secret=key, capabilities=["LIST", "IMPORT"],
        targets=[], meetingSource="CLI", unified=True))
    user.call(devices + "/" + grant["deviceId"] + "/approve", dict(
        confirmed=True, fingerprint=grant["fingerprint"],
        grants=dict(meetings=True, browser=False, send=False, version=0)))
    return Client(port, "/device/teamops", grant["deviceId"] + "." + key)


def chat(user, path, request):
    permissions = path + "/connections/permissions"
    view = user.call(permissions)
    once = user.call(permissions, dict(confirmed=True, mode="ONCE", revision=view["revision"],
                                       selected=[], catalog=view["catalog"]))
    with closing(HTTPConnection("127.0.0.1", user.port, timeout=15)) as conn:
        conn.request("POST", path, json.dumps(dict(request, history=[], consent=True,
                                                    permissionRevision=once["revision"])), user.headers)
        response = conn.getresponse()
        assert response.status == 200 and response.headers.get_content_type() == "application/x-ndjson"
        events = [json.loads(line) for line in response if line.strip()]
        assert events[-1]["type"] == "operation"
        return events[-1]["operation"]


def claim_list(peer, day):
    job = peer.call("/claim", {})["job"]
    assert job["kind"] == "LIST" and job["input"] == dict(date=day)
    return job


def reply_list(peer, job):
    day = job["input"]["date"]
    meeting = dict(id="fixture-occurrence-" + day, title="研发周会", seriesId="fixture-series",
                   heldAt=day + "T09:00:00+08:00")
    assert peer.call("/receipt", dict(id=job["id"], lease=job["lease"], outcome="SUCCESS",
                                     result=dict(meetings=[meeting])))["accepted"]


def verify(port, passwords, args):
    tenant, project = helper["bootstrap"](port, *passwords)
    user = Client(port).login("organizer", passwords[0])
    base = "/api/teamops/" + tenant
    devices, assistant = base + "/devices", base + "/assistant"
    prepare, confirm = assistant + "/meetings/prepare", assistant + "/meetings/confirm"
    peer = desktop(port, user, devices)
    request = dict(question="把今天的「研发周会」整个系列绑定到「验收项目」并开启自动纪要", projectId=project)
    card = chat(user, assistant, request)
    assert card["state"] == "WAITING" and card["kind"] == "BIND_ENABLE" and not card["previewId"]
    poll = dict(request, requestId=card["requestId"], date=card["date"], deviceId=card["deviceId"])
    job = claim_list(peer, card["date"])
    assert user.call(prepare, poll)["state"] == "WAITING"
    assert not peer.call("/claim", {}).get("job")
    reply_list(peer, job)
    ready = user.call(prepare, poll)
    assert ready["state"] == "READY" and ready["scope"] == "SERIES" and ready["chosenProjectId"] == project
    assert ready["summary"] and "fixture-" not in json.dumps(ready)
    assert user.call(prepare, poll)["previewId"] == ready["previewId"]
    approval = dict(previewId=ready["previewId"], confirmed=True)
    user.call(confirm, dict(approval, confirmed=False), expect=403)
    user.call(confirm, dict(approval, autoAssign=True), expect=403)
    assert not user.call(devices).get("bindings") and not peer.call("/series", {})["rules"]
    result = user.call(confirm, approval)
    assert user.call(confirm, approval) == result
    binding, = user.call(devices)["bindings"]
    rule, = peer.call("/series", {})["rules"]
    assert binding["id"] == result["bindingId"] == rule["id"] and binding["projectId"] == project
    assert binding["scope"] == "SERIES" and rule["version"] == 1
    automation = binding["automation"]
    assert automation["enabled"] and not automation["autoAssign"] and not automation["allowModel"]
    assert not peer.call("/claim", {}).get("job")
    print("PASS offline-model chat, one LIST lease, confirmation and idempotent activation")

    for action, question in [("PAUSE", "暂停「研发周会」的会后自动处理"), ("UNBIND", "解除「研发周会」绑定")]:
        card = user.call(prepare, dict(question=question, projectId=project))
        assert card["state"] == "READY" and card["kind"] == action
        assert user.call(confirm, dict(previewId=card["previewId"], confirmed=True))["bindingId"] == binding["id"]
        assert not peer.call("/series", {})["rules"]
        if action == "PAUSE":
            remaining, = user.call(devices)["bindings"]
            assert remaining["id"] == binding["id"] and not remaining["automation"]["enabled"]
    assert not user.call(devices).get("bindings") and user.call(base + "/tasks")["total"] == 0
    print("PASS confirmed pause and unbind without task creation")

    if args.ui:
        from playwright.sync_api import sync_playwright
        with sync_playwright() as pw, pw.chromium.launch(executable_path=args.chromium) as browser:
            verify_ui(browser, args.dist.resolve(), port, passwords[0], tenant, project, user, peer)


def verify_ui(browser, dist, port, password, tenant, project, user, peer):
    from playwright.sync_api import expect

    # Serve only static assets from dist. The browser and synthetic desktop use real Java endpoints.
    web = runpy.run_path(str(HERE / "verify-teamops-handoff.py"))
    origin, base = f"http://127.0.0.1:{port}", "/api/teamops/" + tenant
    errors, posts = [], []
    page = web["workbench"](browser, origin, dist, "organizer", password, 1280, errors)
    editor = page.get_by_label("查询团队进展", exact=True)
    card = page.get_by_role("region", name="WeLink 会议操作")

    def record(request):
        if request.method == "POST" and request.url.startswith(origin + base + "/"):
            posts.append(request.url.rsplit("/", 1)[-1])

    def command(question, state, kind):
        editor.fill(question)
        with page.expect_response(lambda r: r.url.endswith("/assistant/meetings/prepare")) as result:
            editor.press("Enter")
        assert result.value.ok
        data = result.value.json()
        assert data["state"] == state and data["kind"] == kind
        assert "fixture-" not in json.dumps(data)
        return data

    def decide(label, endpoint="confirm"):
        with page.expect_response(lambda r: r.url.endswith("/assistant/meetings/" + endpoint)) as result:
            web["button"](card, label).click()
        response = result.value
        body = response.request.post_data_json
        assert response.ok and set(body) == {"previewId", "confirmed"} and body["confirmed"] is True
        data = response.json()
        expect(page.get_by_text(data["message"], exact=True)).to_be_visible()
        return data["bindingId"]

    page.on("request", record)
    page.goto("/#/team?tenant=" + tenant)
    # Use another date to exercise a fresh LIST, independent of the HTTP test's cached receipt.
    question = "把明天的「研发周会」整个系列绑定到「验收项目」并开启自动纪要"
    queued = command(question, "WAITING", "BIND_ENABLE")
    job = claim_list(peer, queued["date"])
    assert not peer.call("/claim", {}).get("job")
    reply_list(peer, job)
    expect(web["button"](card, "确认绑定并开启")).to_be_enabled()
    for text in ["研发周会", "验收项目", "验收电脑", "不自动派发任务"]:
        expect(card).to_contain_text(text)
    for width in (1280, 360):
        page.set_viewport_size(dict(width=width, height=900))
        web["fits"](page)
        assert card.evaluate("el => el.scrollWidth <= el.clientWidth + 1")
    devices = base + "/devices"
    assert not user.call(devices).get("bindings") and not peer.call("/series", {})["rules"]
    decide("取消", "cancel")
    assert not user.call(devices).get("bindings") and not peer.call("/series", {})["rules"]
    print("PASS browser LIST, automatic refresh, cancel without writes and 1280/360px layout")

    # Invitation contains a query delimiter, service name and secret. None should reach Java.
    invitation = "https://meet.example/j/fixture-series?password=sensitive-value&token=wetask"
    sentence = f"帮我把（{invitation}）这个周期会议绑定到验收项目这个项目上，然后每次开完会就发纪要和下发对应任务"
    pick = command(sentence, "CHOOSE", "BIND_ENABLE")
    assert pick["autoAssign"] and pick["choiceId"] and pick["chosenProjectId"] == project
    assert not pick["assignmentAvailable"] and not pick["previewId"]
    expect(card).to_contain_text("可信")
    with page.expect_response(lambda r: r.url.endswith("/assistant/meetings/prepare")) as edit:
        card.get_by_role("checkbox", name="自动派发已核验的明确交办").uncheck()
    assert "sensitive-value" not in edit.value.request.post_data and "fixture-series" not in edit.value.request.post_data
    expect(card).to_contain_text("不自动外发")
    expect(web["button"](card, "确认绑定并开启")).to_be_enabled()
    decide("取消", "cancel")
    assert not user.call(devices).get("bindings")
    print("PASS private invitation, project resolution, recurring goals, no unauthorized assignment or delivery")
    command(question, "READY", "BIND_ENABLE")
    saved = decide("确认绑定并开启")
    page.get_by_text("查看已确认的内容", exact=True).click()
    expect(page.get_by_text("项目「验收项目」 · 本人电脑「验收电脑」", exact=True)).to_be_visible()
    binding, = user.call(devices)["bindings"]
    rule, = peer.call("/series", {})["rules"]
    assert posts.count("confirm") == 1 and saved == binding["id"] == rule["id"]
    assert binding["projectId"] == project and binding["scope"] == "SERIES"
    grant = binding["automation"]
    assert grant["enabled"] and not grant["allowModel"] and not grant["autoAssign"]
    command("暂停「研发周会」的会后自动处理", "READY", "PAUSE")
    assert decide("确认暂停") == saved
    assert not peer.call("/series", {})["rules"]
    command("给研发周会开自动化", "READY", "ENABLE")
    assert decide("确认开启") == saved
    assert len(peer.call("/series", {})["rules"]) == 1
    command("解除「研发周会」绑定", "READY", "UNBIND")
    assert decide("确认解除绑定") == saved
    assert not peer.call("/series", {})["rules"] and not user.call(devices).get("bindings")
    assert not errors and not any(path in posts for path in ("assistant", "brief", "jobs"))
    assert not peer.call("/claim", {}).get("job") and user.call(base + "/tasks")["total"] == 0
    print("PASS browser confirmation, binding, activation, pause, resume and removal without model access")
    # A routing hint is not authoritative. If preparation cannot classify it,
    # ask for model consent rather than asking the user to memorize a command.
    command("把研发周会绑定到验收项目，往后由这个项目负责落实每次会上提的跟进项", "NONE", "")
    expect(web["button"](page, "允许并继续")).to_be_visible()
    assert "assistant" not in posts and not peer.call("/claim", {}).get("job")
    print("PASS unresolved operation returns to consent-aware workspace Agent")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", default="java")
    parser.add_argument("--jar", type=Path, default=helper["DEFAULT_JAR"])
    parser.add_argument("--ui", action="store_true", help="Also run the browser regression after the HTTP checks")
    parser.add_argument("--dist", type=Path, default=HERE.parent / "frontend/dist")
    parser.add_argument("--chromium", help="Optional Chromium executable for --ui")
    args = parser.parse_args()
    if not __debug__:
        parser.error("Run without -O")
    if args.ui and not (args.dist / "index.html").is_file():
        parser.error("Build the frontend first or specify its output directory with --dist")
    passwords = [secrets.token_urlsafe(28) for _ in range(2)]
    with tempfile.TemporaryDirectory() as tmp, helper["backend"](
            args.java, args.jar.resolve(), Path(tmp), passwords[0]) as port:
        verify(port, passwords, args)


if __name__ == "__main__":
    main()
