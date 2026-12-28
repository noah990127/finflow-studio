"""Run against a disposable local instance. Creates one organization, three accounts and a project.

FINFLOW_TEST_USERNAME / FINFLOW_TEST_PASSWORD must belong to a system administrator.
Use TEAMOPS_URL to change the local origin. All writes use real cookie-authenticated APIs.
"""
import os
import secrets
from urllib.parse import parse_qs, urlparse
from uuid import uuid4

from playwright.sync_api import expect, sync_playwright


BASE = os.getenv("TEAMOPS_URL", os.getenv("TEAMOPS_TEST_BASE", "http://127.0.0.1:5174")).rstrip("/")


def post(client, path, **body):
    result = client.post(f"/api/{path}", data=body)
    assert result.ok, (path, result.status)
    return result.json()


def button(root, label):
    return root.get_by_role("button", name=label, exact=True)


def save(page, label, confirm=True):
    form = page.locator(".org-editor")
    button(form, label).click()
    if confirm:
        button(page.locator(".el-message-box"), "确认" + label).click()
    try:
        expect(form).not_to_be_visible(timeout=10000)
    except AssertionError as error:
        raise AssertionError("Directory form failed: " + form.inner_text()) from error


def verify(playwright):
    if urlparse(BASE).hostname not in ("localhost", "127.0.0.1", "::1"):
        raise ValueError("Use an isolated local TeamOps deployment")
    client = playwright.request.new_context(base_url=BASE)
    post(client, "auth/login", username=os.environ["FINFLOW_TEST_USERNAME"],
         password=os.environ["FINFLOW_TEST_PASSWORD"])
    tenant = post(client, "teamops/tenants", name="组织验收 " + secrets.token_hex(4),
                  requestId=str(uuid4()), confirmed=True)["id"]
    lead = "lead" + secrets.token_hex(5)
    staff = "staff" + secrets.token_hex(5)
    third = "join" + secrets.token_hex(5)
    sessions = {}
    token = post(client, "auth/invitations", username=third, reset=False)["token"]
    join = playwright.request.new_context(base_url=BASE)
    post(join, "auth/accept-invite", token=token, password=secrets.token_urlsafe(20))
    join.dispose()

    browser = playwright.chromium.launch()
    try:
        page = browser.new_page(storage_state=client.storage_state(), viewport={"width": 1360, "height": 920})
        page.set_default_timeout(15000)
        errors = []
        page.on("pageerror", lambda e: errors.append(str(e)))
        page.goto(f"{BASE}/#/team?tenant={tenant}")
        nav = page.get_by_role("navigation", name="团队工作台")
        button(page, "切换组织").click()
        page.get_by_role("menuitem", name="组织与成员", exact=True).click()
        form = page.locator(".org-editor")
        # Use this isolated headless browser context's clipboard, never print or persist links.
        page.context.grant_permissions(["clipboard-read", "clipboard-write"], origin=BASE)
        sent = []
        page.on("request", lambda r: sent.append(r.post_data_json)
                if r.url.endswith("/api/auth/invitations") and r.method == "POST" else None)
        button(page, "邀请账号").click()
        dialog = page.get_by_role("dialog", name="邀请新账号")
        dialog.get_by_label("新账号名单").fill(third)
        button(dialog, "核对名单").click()
        expect(dialog).to_contain_text("已有平台账号")
        dialog.get_by_label("新账号名单").fill(f"{lead}\n{staff}")
        button(dialog, "核对名单").click()
        confirm = button(dialog, "确认生成 2 条链接")
        expect(confirm).to_be_disabled()
        expect(dialog).to_contain_text("邀请链接会立即失效")
        assert not sent
        dialog.get_by_role("checkbox").check()
        confirm.click()
        expect(dialog).to_contain_text("已生成 2 / 2")
        assert sent == [{"username": name, "reset": False} for name in (lead, staff)]
        assert not page.evaluate("document.body.innerText.includes('#/join?token=')")
        for username in (lead, staff):
            row = button(dialog, "复制 " + username + " 的邀请链接")
            row.click()
            expect(row).to_contain_text("已复制")
            link = page.evaluate("navigator.clipboard.readText()")
            parsed = urlparse(link)
            assert parsed.fragment.startswith("/join?token=")
            token = parse_qs(parsed.fragment.partition("?")[2])["token"][0]
            join = playwright.request.new_context(base_url=BASE)
            created = post(join, "auth/accept-invite", token=token, password=secrets.token_urlsafe(20))
            assert created["username"] == username
            sessions[username] = join.storage_state()
            join.dispose()
        button(dialog, "清空并关闭").click()
        expect(dialog).not_to_be_visible()
        for name, kind in (("产品", "DEPARTMENT"), ("平台", "TEAM")):
            button(page, "新增部门").click()
            form.get_by_label("名称", exact=True).fill(name)
            form.get_by_label("类型").select_option(kind)
            save(page, "保存")
            expect(page.locator(".tree-node[aria-pressed=true]")).to_contain_text(name)

        button(page, "批量添加").click()
        roster = page.get_by_role("dialog", name="批量添加成员", exact=True)
        roster.get_by_label("成员名单").fill(
            f"{staff}\t陈同学\t工程师\t产品 / 平台\t数据、架构\t{lead}\n"
            f"{lead}\t张经理\t产品经理\t产品"
        )
        button(roster, "核对名单").click()
        expect(roster).to_contain_text("汇报给 " + lead)
        expect(roster).to_contain_text("产品 / 平台")
        assert len(client.get(f"/api/teamops/{tenant}/directory").json()["members"]) == 1
        button(roster, "确认添加 2 人").click()
        expect(roster).not_to_be_visible()
        expect(page.locator(".people")).to_contain_text("汇报给 张经理")
        button(page, "添加成员").click()
        picker = form.locator(".el-select").first
        picker.click()
        picker.locator("input").fill(third)
        page.locator("li[role=option]:visible").filter(has_text=third).click()
        form.get_by_label("姓名", exact=True).fill("周同学")
        save(page, "添加")
        expect(page.locator(".people")).to_contain_text("周同学")
        page.locator(".tree-node").filter(has_text="产品").click()
        page.get_by_title("编辑 " + lead).click()
        form.get_by_label("角色").select_option("MANAGER")
        save(page, "保存")
        expect(page.locator(".people article").filter(has_text=lead)).to_contain_text("部门负责人")
        page.get_by_role("searchbox", name="查找成员").fill("架构")
        expect(page.locator(".people article")).to_have_count(1)

        button(nav, "项目").click()
        button(page, "新建项目").click()
        name = "关键项目与部门协作验收" * 7
        form.get_by_label("项目名称").fill(name)
        form.get_by_label("归属部门").select_option(label="产品")
        for index, username in enumerate((lead, staff)):
            select = form.locator(".el-select").nth(index)
            select.click()
            select.locator("input").fill(username)
            page.locator("li[role=option]:visible").filter(has_text=username).click()
            form.get_by_label("项目目标").click()
        form.get_by_label("项目目标").fill("交付评审材料")
        form.get_by_label("计划进度").fill("35")
        form.get_by_label("计划启动").fill("2031-04-01T09:00")
        form.get_by_label("计划结束").fill("2031-06-30T18:00")
        button(form, "添加里程碑").click()
        form.get_by_label("里程碑 1").fill("设计评审")
        save(page, "创建项目")
        expect(page.locator(".project-name")).to_have_text(name)
        expect(page.locator(".progress")).to_contain_text("计划 35%")
        button(page, "看板").click()
        expect(page.locator(".board")).to_contain_text(name)
        button(page, "时间线").click()
        expect(page.locator(".timeline")).to_contain_text("设计评审")
        page.set_viewport_size({"width": 375, "height": 810})
        button(page, "列表").click()
        page.locator(".projects summary").click()
        expect(page.locator(".projects details")).to_contain_text("陈同学")
        for mode in ("列表", "看板", "时间线"):
            button(page, mode).click()
            assert page.evaluate("document.documentElement.scrollWidth <= innerWidth"), mode
        button(page, "列表").click()
        button(page, "编辑").click()
        form.get_by_label("完成", exact=True).check()
        save(page, "保存", confirm=False)
        expect(page.locator(".projects summary")).to_contain_text("1 / 1")
        button(page, "切换组织").click()
        page.get_by_role("menuitem", name="组织与成员", exact=True).click()
        expect(page.locator(".people")).to_contain_text("陈同学")
        assert page.evaluate("document.documentElement.scrollWidth <= innerWidth")
        # Same project member can maintain their personal skills, never grant privileges.
        member = browser.new_page(storage_state=sessions[staff], viewport={"width": 390, "height": 800})
        member.on("pageerror", lambda e: errors.append(str(e)))
        member.goto(page.url)
        member_nav = member.get_by_role("navigation", name="团队工作台")
        button(member, "切换组织").click()
        member.get_by_role("menuitem", name="组织与成员", exact=True).click()
        expect(member.locator(".people")).to_contain_text("陈同学")
        expect(button(member, "添加成员")).to_have_count(0)
        expect(button(member, "邀请账号")).to_have_count(0)
        member.get_by_title("编辑 " + staff).click()
        member_form = member.locator(".org-editor")
        expect(member_form.get_by_label("角色")).to_have_count(0)
        member_form.get_by_label("技能").fill("数据治理、架构")
        save(member, "保存", confirm=False)
        expect(page.locator(".people")).to_contain_text("数据治理", timeout=10000)
        button(member_nav, "项目").click()
        expect(member.locator(".project-name")).to_have_text(name)
        expect(button(member, "编辑")).to_have_count(0)
        expect(button(member, "新建项目")).to_have_count(0)
        assert not errors, errors

        directory = client.get(f"/api/teamops/{tenant}/directory").json()
        assert len(directory["units"]) == 2
        assert next(u for u in directory["units"] if u["name"] == "平台")["parentId"]
        project, = directory["projects"]
        assert project["owner"] == lead and set(project["memberIds"]) == {lead, staff}
        assert project["milestones"][0]["completed"]
        print("PASS batch invitation review and activation, organization hierarchy, reporting, single/bulk enrollment, roles, live profile sync, membership, milestones and narrow views")
    finally:
        browser.close()
        client.dispose()


if __name__ == "__main__":
    with sync_playwright() as driver:
        verify(driver)
