"""Exercise the personal workbench, a private CSV and the team reviewer in a disposable local instance.

Uses FINFLOW_TEST_USERNAME / FINFLOW_TEST_PASSWORD for the system administrator.
Creates two temporary accounts, one organization, two team tasks, two private projects and
two versions of a real deliverable. The Agent input is prepared but never submitted.
"""
from datetime import datetime, timedelta, timezone
from hashlib import sha256
import os
import re
import secrets
from urllib.parse import urlparse
from uuid import uuid4

from playwright.sync_api import expect, sync_playwright


def post(context, route, **data):
    response = context.request.post("/api/" + route, data=data)
    assert response.ok, (route, response.status)
    return response.json()


def get(context, route):
    response = context.request.get("/api/" + route)
    assert response.ok, (route, response.status)
    return response.json()


def upload(context, project, title, content, resource=None):
    form = {
        "title": title,
        "format": "csv",
        "file": {"name": "result.csv", "mimeType": "text/csv", "buffer": content},
    }
    if resource:
        form["resourceId"] = resource
    response = context.request.post(f"/api/projects/{project}/deliverables/import", multipart=form)
    assert response.ok, ("CSV import", response.status)
    result = response.json()
    assert result["status"] == "READY" and result["checksum"] == "sha256:" + sha256(content).hexdigest()
    return result


def button(root, name):
    return root.get_by_role("button", name=name, exact=True)


def first_personal_project(lead, peer, tenant, suffix, mobile):
    """Start from the team link on a narrow screen with no personal workspace yet."""
    title = "核对当日订单 " + suffix
    task = post(lead, f"teamops/{tenant}/tasks", title=title, owner="peer" + suffix, unitId="",
                criteria="提交订单核对结果", dueAt=(datetime.now(timezone.utc) + timedelta(days=1)).isoformat(),
                requestId=str(uuid4()), confirmed=True)["task"]
    mobile.set_viewport_size({"width": 390, "height": 844})
    mobile.goto(f"/#/team?tenant={tenant}&task={task['id']}", wait_until="domcontentloaded")
    detail = mobile.locator(".tf-drawer:visible").filter(has=mobile.locator("h2"))
    expect(detail).to_contain_text(title, timeout=20000)
    button(detail, "认领任务").click()
    detail.get_by_role("link", name="在个人工作台处理").click()
    button(detail, "交给个人 Agent").click()
    expect(mobile.locator(".personal-draft")).to_contain_text("将创建个人项目「个人空间」")
    assert get(peer, "projects") == []
    button(mobile, "创建个人草稿").click()
    composer = mobile.get_by_label("向 Agent 发送消息", exact=True)
    expect(composer).to_have_value(re.compile(re.escape(title)), timeout=15000)
    expect(composer).to_be_visible()
    project, = get(peer, "projects")
    assert project["name"] == "个人空间"
    session = mobile.get_by_label("历史对话", exact=True).input_value()
    assert get(peer, f"assistant/sessions/{session}")["projectId"] == project["id"]
    assert get(peer, f"assistant/sessions/{session}/messages") == []
    assert mobile.evaluate("document.documentElement.scrollWidth <= innerWidth + 1")
    button(mobile, "团队待办").click()
    expect(mobile.locator("button.inbox-task").filter(has_text=title)).to_be_visible()
    mobile.keyboard.press("Escape")
    expect(mobile.locator("button.inbox-task").first).not_to_be_visible()
    button(mobile, "回到团队任务").click()
    expect(detail).to_contain_text(title)
    mobile.close()


def verify(browser, origin):
    settings = dict(base_url=origin, locale="zh-CN", timezone_id="Asia/Shanghai",
                    viewport={"width": 1440, "height": 960})
    lead = browser.new_context(**settings)
    staff = browser.new_context(**settings)
    unrelated = browser.new_context(**settings)
    post(lead, "auth/login", username=os.environ["FINFLOW_TEST_USERNAME"],
         password=os.environ["FINFLOW_TEST_PASSWORD"])
    suffix = uuid4().hex[:10]
    tenant = post(lead, "teamops/tenants", requestId=str(uuid4()), confirmed=True, name="协作验收 " + suffix)["id"]
    prefix = "teamops/" + tenant + "/"
    owner = "worker" + suffix
    for actor, context in [(owner, staff), ("peer" + suffix, unrelated)]:
        invite = post(lead, "auth/invitations", username=actor, reset=False)
        post(context, "auth/accept-invite", token=invite["token"], password=secrets.token_urlsafe(20))
        post(lead, prefix + "members", requestId=str(uuid4()), confirmed=True,
             username=actor, displayName=actor, unitId="", role="MEMBER", version=0)
    title = "复核分区汇总 " + suffix
    criteria = "提交经复核的分区汇总表"
    team_only = "请先征询财务部意见 " + suffix
    task = post(lead, prefix + "tasks", title=title, owner=owner, unitId="", criteria=criteria,
                description=team_only,
                dueAt=(datetime.now(timezone.utc) + timedelta(days=2)).isoformat(),
                requestId=str(uuid4()), confirmed=True)["task"]
    task_id = task["id"]
    route = prefix + "tasks/" + task_id
    assert task["status"] == "PENDING_CLAIM"
    assert get(staff, "teamops/inbox?filter=CLAIM")["items"][0]["id"] == task_id
    assert get(unrelated, "teamops/inbox")["total"] == 0

    project = post(staff, "projects", name="个人工作 " + suffix, description="")["id"]
    report = "分区汇总" + suffix
    published = b"region,amount\nEast,42\n"
    first = upload(staff, project, report, published)
    assert first["currentVersion"] == 1
    resource = first["id"]

    employee, reviewer, mobile = staff.new_page(), lead.new_page(), unrelated.new_page()
    errors, sends = [], []
    for page in (employee, reviewer, mobile):
        page.set_default_timeout(20000)
        page.on("pageerror", lambda e: errors.append(str(e)))

    def observe(request):
        if request.method == "POST" and re.fullmatch(r"/api/assistant/sessions/[^/]+/messages", urlparse(request.url).path):
            sends.append("message")

    employee.on("request", observe)
    mobile.on("request", observe)
    first_personal_project(lead, unrelated, tenant, suffix, mobile)
    employee.goto("/#/", wait_until="domcontentloaded")
    employee.locator('.day-home[data-testid="personal-home"]').wait_for()
    button(employee, "我的项目").click()
    projects = employee.get_by_role("region", name="个人项目", exact=True)
    projects.locator(".project-card-main").filter(has=employee.get_by_text("个人工作 " + suffix, exact=True)).click()
    history = employee.get_by_label("历史对话", exact=True)
    composer = employee.get_by_label("向 Agent 发送消息", exact=True)
    expect(history).to_have_value(re.compile(".+"), timeout=30000)
    previous = history.input_value()
    private_draft = "仅保留在原对话中的未发送文字 " + suffix
    composer.fill(private_draft)

    def open_task():
        button(employee, "团队待办").click()
        employee.locator("button.inbox-task").filter(has_text=title).click()
        panel = employee.locator(".tf-drawer:visible").filter(has=employee.locator("h2"))
        expect(panel).to_contain_text(title)
        return panel

    detail = open_task()
    button(detail, "认领任务").click()
    button(detail, "交给个人 Agent").click()
    preview = employee.get_by_label("个人草稿内容", exact=True)
    prompt = preview.input_value()
    assert title in prompt and criteria in prompt and team_only not in prompt
    reviewed = prompt + "\n请只整理分区汇总。"
    preview.fill(reviewed)
    button(employee, "创建个人草稿").click()
    expect(composer).to_have_value(reviewed, timeout=15000)
    expect(button(employee, "发送")).to_be_enabled()
    expect(button(employee, "回到团队任务")).to_be_visible()
    draft = history.input_value()
    assert draft and draft != previous
    assert get(staff, f"assistant/sessions/{draft}")["projectId"] == project
    assert get(staff, f"assistant/sessions/{draft}/messages") == []
    history.select_option(previous)
    expect(composer).to_have_value(private_draft)
    expect(button(employee, "回到团队任务")).to_have_count(0)
    history.select_option(draft)
    expect(composer).to_have_value(reviewed)
    assert get(staff, f"assistant/sessions/{previous}/messages") == []
    assert not sends
    assert get(staff, route)["task"]["status"] == "IN_PROGRESS"

    # Keep the reviewer on the same task to exercise live refresh in both workspaces.
    reviewer.goto(f"/#/team?tenant={tenant}&task={task_id}", wait_until="domcontentloaded")
    panel = reviewer.locator(".tf-drawer:visible")
    expect(panel).to_contain_text(title, timeout=20000)
    expect(panel).to_contain_text("进行中")

    button(employee, "回到团队任务").click()
    expect(detail).to_contain_text(title)
    button(detail, "提交验收").click()
    detail.get_by_label("提交说明", exact=True).fill("已复核首版汇总表，请查收")
    button(detail, "选择个人成果").click()
    detail.get_by_role("combobox", name="个人成果版本").click()
    employee.locator("li[role=option]:visible").filter(has_text=report).click()
    consent = detail.get_by_label("确认共享此版本", exact=True)
    expect(consent).not_to_be_checked()
    submit = button(detail, "确认提交验收")
    expect(submit).to_be_disabled()
    consent.check()
    with employee.expect_request(lambda r: r.method == "POST" and r.url.endswith(route + "/actions")) as sent:
        submit.click()
    command = sent.value.post_data_json
    assert command["output"] == {
        "projectId": project, "resourceId": resource, "version": 1, "checksum": first["checksum"], "consent": True,
    }
    expect(detail).to_contain_text("待验收", timeout=15000)
    review = get(lead, route)
    assert review["task"]["id"] == task_id and review["task"]["status"] == "SUBMITTED"
    submission, = [event for event in review["history"] if event["action"] == "SUBMIT"]
    attachment = submission["attachment"]
    assert attachment["version"] == 1 and attachment["checksum"] == first["checksum"]
    assert submission["actor"] == owner
    assert attachment["sizeBytes"] == len(published) and attachment["format"] == "csv"
    assert project not in str(review) and resource not in str(review)
    # Updating the personal copy must neither replace nor broaden access to the frozen evidence.
    private = b"region,amount\nEast,47\n"
    second = upload(staff, project, report, private, resource)
    assert second["currentVersion"] == 2
    replay = post(staff, route + "/actions", **command)
    assert replay["task"]["version"] == review["task"]["version"]
    assert replay["history"] == review["history"]
    private_route = "/api/deliverables/" + resource + "/download"
    assert staff.request.get(private_route).body() == private
    assert lead.request.get(private_route).status in (400, 403, 404)
    evidence = "/api/" + route + "/evidence/" + str(submission["version"])
    assert unrelated.request.get(evidence).status in (403, 404)

    expect(panel).to_contain_text("待验收", timeout=15000)
    link = panel.locator("a[download]").first
    expect(link).to_have_attribute("href", evidence)
    expect(link).to_have_accessible_name("下载交付物 " + attachment["name"])
    with reviewer.expect_download() as received:
        link.click()
    download = received.value
    assert download.suggested_filename.endswith(".csv")
    assert download.path().read_bytes() == published
    button(panel, "验收通过").click()
    button(panel, "确认验收通过").click()
    expect(panel).to_contain_text("已验收")
    expect(detail).to_contain_text("已验收", timeout=15000)
    final = get(staff, route)
    assert final["task"]["id"] == task_id and final["task"]["status"] == "ACCEPTED"
    assert get(staff, "teamops/inbox")["total"] == 0
    assert lead.request.get(evidence).body() == published
    assert not errors and not sends, (errors, sends)
    print("PASS mobile first project, inbox, separate unsent drafts, return to task, consent, "
          "version pinning, task-only download and team acceptance")


if __name__ == "__main__":
    origin = os.environ.get("TEAMOPS_URL", "http://127.0.0.1:5174").rstrip("/")
    if urlparse(origin).hostname not in {"localhost", "127.0.0.1", "::1"}:
        raise SystemExit("Run only against a disposable local instance")
    with sync_playwright() as playwright:
        chrome = playwright.chromium.launch()
        try:
            verify(chrome, origin)
        finally:
            chrome.close()
