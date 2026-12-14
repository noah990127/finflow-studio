"""Exercise authenticated TeamOps meeting publication and dispatch on a disposable local DB.

Requires a development instance with an admin account. Creates one organization,
two invited employees, one meeting and one task. No mail or external model is needed.
"""
import os
import secrets
from urllib.parse import urlparse
from uuid import uuid4

from playwright.sync_api import expect, sync_playwright

BASE = os.getenv("TEAMOPS_URL", "http://127.0.0.1:5174").rstrip("/")


def post(client, path, **body):
    response = client.post("/api/" + path, data=body)
    assert response.ok, (path, response.status)
    return response.json()


def button(root, label):
    return root.get_by_role("button", name=label, exact=True)


def verify(pw):
    if urlparse(BASE).hostname not in ("localhost", "127.0.0.1", "::1"):
        raise ValueError("Use only a disposable local TeamOps deployment")
    admin = pw.request.new_context(base_url=BASE)
    post(admin, "auth/login", username=os.environ["FINFLOW_TEST_USERNAME"],
         password=os.environ["FINFLOW_TEST_PASSWORD"])
    suffix = secrets.token_hex(5)
    tenant = post(admin, "teamops/tenants", name="会议验收 " + suffix, confirmed=True, requestId=str(uuid4()))["id"]
    path = "teamops/" + tenant + "/"
    account = "review" + suffix
    invite = post(admin, "auth/invitations", username=account, reset=False)
    member = pw.request.new_context(base_url=BASE)
    post(member, "auth/accept-invite", token=invite["token"], password=secrets.token_urlsafe(24))
    post(admin, path + "members", username=account, displayName="陈静", role="MEMBER", unitId="",
         position="项目运营", version=0, enabled=True, requestId=str(uuid4()), confirmed=True)
    approver = "accept" + suffix
    invite = post(admin, "auth/invitations", username=approver, reset=False)
    reviewer = pw.request.new_context(base_url=BASE)
    post(reviewer, "auth/accept-invite", token=invite["token"], password=secrets.token_urlsafe(24))
    post(admin, path + "members", username=approver, displayName="韩工", role="MEMBER", unitId="",
         position="质量验收", version=0, enabled=True, requestId=str(uuid4()), confirmed=True)
    browser = pw.chromium.launch()
    try:
        page = browser.new_page(storage_state=admin.storage_state(), viewport={"width": 1366, "height": 900},
                                timezone_id="Asia/Shanghai")
        page.set_default_timeout(12000)
        errors = []
        page.on("pageerror", lambda exc: errors.append(str(exc)))
        page.goto(f"{BASE}/#/team?tenant={tenant}")
        button(page.get_by_role("navigation", name="团队工作台"), "会议").click()
        button(page, "整理会议").click()
        capture = page.locator(".tf-drawer")
        capture.get_by_label("允许使用组织配置的模型整理内容").uncheck()
        transcript = (
            "1\n00:00:05,000 --> 00:00:10,000\n林总：决策：按周复盘\n\n"
            "2\n00:00:15,000 --> 00:00:20,000\n"
            "林总：行动项：陈静明天下午3点前提交周报，验收标准：列出三项风险\n\n"
            "3\n00:00:21,000 --> 00:00:26,000\n林总：待办：陈静明天汇总清单\n\n"
            "4\n00:00:27,000 --> 00:00:31,000\n林总：待办：陈静后天组织评审\n"
        )
        capture.locator("input[type=file]").set_input_files(
            {"name": "协作周会.srt", "mimeType": "text/plain", "buffer": transcript.encode()})
        capture.get_by_label("会议时间", exact=True).fill("2030-11-15T09:30")
        participants = capture.locator(".el-select").last
        participants.click()
        participants.locator("input").fill(account)
        page.locator("li[role=option]:visible").filter(has_text=account).click()
        capture.get_by_label("会议时间", exact=True).click()
        button(capture, "生成纪要草稿").click()
        record = page.locator(".meeting-content")
        expect(record).to_contain_text("按周复盘")
        expect(record).to_contain_text("陈静")
        expect(button(record, "转为任务")).to_have_count(0)
        assert member.get("/api/" + path + "meetings").json()["total"] == 0
        assert admin.get("/api/" + path + "tasks").json()["total"] == 0

        button(record, "编辑纪要").click()
        dialog = page.locator(".el-dialog:visible")
        dialog.get_by_label("会议决策").fill("按周复盘，每周五同步")
        button(dialog, "确认并发布").click()
        button(page.locator(".el-message-box"), "确认发布").click()
        expect(record).to_contain_text("按周复盘，每周五同步")
        published, = member.get("/api/" + path + "meetings").json()["items"]
        assert published["status"] == "CONFIRMED" and published["version"] == 2
        assert admin.get("/api/" + path + "tasks").json()["total"] == 0
        record.get_by_label("纪要版本").select_option("1")
        expect(record).to_contain_text("历史版本")
        record.get_by_label("纪要版本").select_option("2")
        before = member.get("/api/" + path + "notices").json()["unread"]
        button(record, "批量保存草稿").click()
        dialog.get_by_role("checkbox").first.uncheck()
        button(dialog, "保存 2 份草稿").click()
        expect(record.locator(".meeting-action").get_by_role("button", name="查看任务")).to_have_count(2)
        assert admin.get("/api/" + path + "tasks").json()["counts"]["DRAFT"] == 2
        assert member.get("/api/" + path + "tasks").json()["total"] == 0
        assert member.get("/api/" + path + "notices").json()["unread"] == before
        button(record, "查看原文").first.click()
        expect(record.locator(".segment.highlight")).to_contain_text("00:00:15")
        page.set_viewport_size({"width": 375, "height": 810})
        expect(record.locator(".segment.highlight")).to_contain_text("林总")
        assert page.evaluate("document.documentElement.scrollWidth <= innerWidth")
        button(record, "转为任务").click()
        drawer = page.locator(".tf-drawer")
        expect(drawer.get_by_label("截止时间")).to_have_value("2030-11-16T15:00")
        expect(drawer.get_by_label("验收标准")).to_have_value("列出三项风险")
        expect(drawer.locator("blockquote")).to_contain_text("林总")
        assert drawer.evaluate("node => node.scrollWidth <= node.clientWidth")
        button(drawer, "核对并派发").click()
        button(page.locator(".el-message-box"), "确认派发").click()
        expect(page.locator(".tf-drawer")).to_contain_text("会议依据")
        tasks = member.get("/api/" + path + "tasks").json()
        assert tasks["total"] == 1
        task, = tasks["items"]
        assert task["owner"] == account and task["status"] == "PENDING_CLAIM"
        assert task["meetingId"] == published["id"]
        detail = member.get("/api/" + path + "tasks/" + task["id"]).json()
        assert detail["source"]["speaker"] == "林总" and detail["source"]["at"].startswith("00:00:15")
        assert reviewer.get("/api/" + path + "tasks").json()["total"] == 0
        button(drawer, "更多操作").click()
        page.get_by_role("menuitem", name="交接验收与协作").click()
        change = drawer.get_by_label("交接后的验收人", exact=True)
        change.click()
        change.fill(approver)
        page.locator("li[role=option]:visible").filter(has_text=approver).click()
        assist = drawer.get_by_label("保留或添加协作人", exact=True)
        assist.click()
        assist.fill(os.environ["FINFLOW_TEST_USERNAME"])
        page.locator("li[role=option]:visible").filter(has_text=os.environ["FINFLOW_TEST_USERNAME"]).click()
        drawer.get_by_label("原因", exact=True).fill("独立验收，原主持人协助交付")
        button(drawer, "核对交接").click()
        expect(page.locator(".el-message-box")).to_contain_text(approver)
        button(page.locator(".el-message-box"), "确认交接").click()
        expect(drawer.locator(".task-log")).to_contain_text("独立验收，原主持人协助交付")
        replacement = reviewer.get("/api/" + path + "tasks/" + task["id"]).json()["task"]
        assert replacement["reviewer"] == approver and replacement["owner"] == account
        assert replacement["collaborators"] == [os.environ["FINFLOW_TEST_USERNAME"]]
        assert reviewer.get("/api/" + path + "meetings/" + published["id"]).status == 403
        assert not errors, errors
        print("PASS SRT upload, scoped publication, corrections, historical version, draft batch isolation, time zone, mobile dispatch, evidence and reviewer handover")
    finally:
        browser.close()
        admin.dispose()
        member.dispose()
        reviewer.dispose()


if __name__ == "__main__":
    with sync_playwright() as playwright:
        verify(playwright)
