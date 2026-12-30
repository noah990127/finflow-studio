"""Browser acceptance for a disposable local instance with Java and its real database.

Uses a system administrator supplied via FINFLOW_TEST_USERNAME / FINFLOW_TEST_PASSWORD.
Creates one isolated organization, a member, a department and three tasks.
"""
from datetime import datetime, timedelta, timezone
import os
import secrets
from urllib.parse import urlparse
from uuid import uuid4

from playwright.sync_api import expect, sync_playwright


def button(page, label):
    return page.get_by_role("button", name=label, exact=True)


def post(session, route, **body):
    response = session.request.post("/api/" + route, data=body)
    assert response.ok, (route, response.status)
    return response.json()


def verify(browser, url):
    manager = browser.new_context(base_url=url, locale="zh-CN", viewport={"width": 1360, "height": 860})
    member = browser.new_context(base_url=url, locale="zh-CN", viewport={"width": 390, "height": 844})
    post(manager, "auth/login", username=os.environ["FINFLOW_TEST_USERNAME"],
         password=os.environ["FINFLOW_TEST_PASSWORD"])
    suffix = uuid4().hex[:8]
    username = "member" + suffix
    invite = post(manager, "auth/invitations", username=username, reset=False)
    post(member, "auth/accept-invite", token=invite["token"], password=secrets.token_urlsafe(20))
    lead = manager.new_page()
    staff = member.new_page()
    errors = []
    for page in [lead, staff]:
        page.set_default_timeout(15000)
        page.on("pageerror", lambda error: errors.append(str(error)))

    lead.goto("/#/team")
    if manager.request.get("/api/teamops/tenants").json():
        button(lead, "切换组织").click()
        lead.get_by_role("menuitem", name="新建组织").click()
    else:
        button(lead, "新建组织").click()
    lead.get_by_label("组织名称", exact=True).fill("管理概览验收组 " + suffix)
    button(lead, "创建组织").click()
    with lead.expect_response(lambda r: r.url.endswith("/teamops/tenants") and r.request.method == "POST") as created:
        button(lead, "确认创建").click()
    tenant = created.value.json()["id"]
    prefix = f"teamops/{tenant}/"
    expect(lead.locator(".tenant-picker")).to_contain_text(suffix)
    expect(lead.locator(".listing")).to_contain_text("还没有任务")

    def write(context, route, **body):
        return post(context, prefix + route, requestId=str(uuid4()), confirmed=True, **body)

    unit = write(manager, "units", name="报表部门", kind="DEPARTMENT", version=0)["id"]
    write(manager, "members", username=username, displayName="夏林", unitId=unit,
          role="MEMBER", version=0, skills=[])
    for title in ["确认结算口径", "复核账期", "长标题" * 60]:
        task = write(manager, "tasks", title=title, owner=username, unitId=unit,
                     criteria="提交核对结果", dueAt=(datetime.now(timezone.utc) + timedelta(days=10)).isoformat())["task"]
        if title == "确认结算口径":
            route = "tasks/" + task["id"] + "/actions"
            claimed = write(member, route, action="CLAIM", version=task["version"])["task"]
            write(member, route, action="BLOCK", reason="待主管确认", version=claimed["version"])

    expect(lead.locator("button.task")).to_have_count(3, timeout=12000)
    # Check local intent routing and the pre-submit model notice without invoking a model.
    prompt = lead.get_by_label("查询团队进展", exact=True)
    order = "请报表部门的夏林明天提交结算结果"
    prompt.fill(order)
    expect(lead.locator("#draft-scope")).to_contain_text("报表部门")
    expect(lead.locator("#draft-scope")).to_contain_text("可能调用组织配置的模型")
    expect(button(lead, "生成任务草稿")).to_be_visible()
    lead.get_by_label("工作助手模式").select_option("query")
    expect(prompt).to_have_value(order)
    expect(button(lead, "查询")).to_be_visible()
    lead.get_by_label("工作助手模式").select_option("auto")
    prompt.fill(order + "了吗？")
    expect(button(lead, "查询")).to_be_visible()
    button(lead, "清空输入").click()
    lead.get_by_label("按任务状态筛选").select_option("BLOCKED")
    expect(lead.locator("button.task")).to_have_count(1)
    expect(lead.locator("button.task")).to_contain_text("待主管确认")
    button(lead, "进展分布").click()
    lead.locator("button.group").filter(has_text="报表部门").click()
    expect(lead.locator("button.task")).to_have_count(3)
    prompt.focus()
    with lead.expect_request(lambda r: "/brief" in r.url) as question:
        button(lead, "生成周报").click()
    assert question.value.method == "POST" and not urlparse(question.value.url).query
    expect(lead.locator(".response")).to_contain_text("周报草稿")
    expect(lead.locator(".response details button")).to_have_count(3)
    button(lead, "复制简报").click()
    expect(lead.locator(".response [role=status]")).to_contain_text("复制")
    manual = lead.get_by_label("简报与引用链接")
    if manual.count():
        assert f"#/team?tenant={tenant}&task=" in manual.input_value()
        assert manual.evaluate("el => el.selectionEnd - el.selectionStart === el.value.length")
    report = lead.locator(".response .work-report")
    expect(report).to_contain_text("当前风险与协调")
    expect(report).to_contain_text("验收通过")
    for width in (1360, 360):
        lead.set_viewport_size({"width":width,"height":860})
        assert report.evaluate("e => e.scrollWidth<=e.clientWidth+1 && e.getBoundingClientRect().right <= innerWidth")
        assert report.locator("h3").evaluate("e=>parseFloat(getComputedStyle(e).fontSize)>=16")
    with lead.expect_download() as exported:
        save = button(report, "下载简报")
        save.focus()
        save.press("Enter")
    assert exported.value.suggested_filename.endswith(".html")
    content = exported.value.path().read_text(encoding="utf-8")
    assert "当前风险与协调" in content and "Content-Security-Policy" in content
    assert f"#/team?tenant={tenant}&amp;task=" in content and "<script" not in content
    exported.value.delete()
    lead.set_viewport_size({"width":1360,"height":860})
    button(lead, "关闭回答").click()
    button(lead, "看板").click()
    expect(lead.locator(".board button.task")).to_have_count(3)
    button(lead, "时间线").click()
    expect(lead.locator(".timeline button.task")).to_have_count(3)
    button(lead, "列表").click()
    lead.set_viewport_size({"width": 320, "height": 750})
    staff.goto(f"/#/team?tenant={tenant}")
    expect(staff.locator("button.task")).to_have_count(3)
    expect(button(staff, "新建任务")).to_have_count(0)
    expect(button(staff, "进展分布")).to_have_count(0)
    for page in [staff, lead]:
        assert page.evaluate("document.documentElement.scrollWidth <= innerWidth + 1")
    button(staff, "通知").click()
    button(staff, "全部标为已读").click()
    expect(staff.locator(".summary")).to_contain_text("0 条未读")
    staff.locator(".notice").filter(has_text="复核账期").first.click()
    expect(staff.locator(".tf-drawer:visible")).to_contain_text("复核账期")
    assert not errors, errors
    print("PASS: organization creation, live counts, status and department drilldown, POST brief, views, notices, mobile")


if __name__ == "__main__":
    origin = os.getenv("TEAMOPS_URL", "http://127.0.0.1:5174").rstrip("/")
    if urlparse(origin).hostname not in {"127.0.0.1", "::1", "localhost"}:
        raise SystemExit("Run only against a disposable local instance")
    with sync_playwright() as playwright:
        chrome = playwright.chromium.launch()
        try:
            verify(chrome, origin)
        finally:
            chrome.close()
