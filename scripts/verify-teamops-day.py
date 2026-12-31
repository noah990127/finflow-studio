"""Exercise the personal morning queue against a packaged server and production web build.

Use local disposable accounts only. No model, meeting client, outside ticket or mail delivery.
The script requires Playwright Chromium and Java 21.
"""
import argparse
from datetime import datetime, UTC, timedelta
from pathlib import Path
import re
import runpy
import secrets
import tempfile
from uuid import uuid4

from playwright.sync_api import expect, sync_playwright

HERE = Path(__file__).resolve().parent
suite = runpy.run_path(str(HERE / "verify-teamops-workload.py"))
quick = runpy.run_path(str(HERE / "verify-workbench-quickstart.py"))
web, helper, approved = suite["web"], suite["helper"], suite["approved"]
fit, button, close = suite["fit"], suite["button"], suite["close"]


def home_layout(page, *, stacked):
    web["fits"](page)
    home = page.get_by_test_id("personal-home")
    desk = home.get_by_test_id("personal-focus")
    expect(desk).to_be_visible()
    expect(desk.get_by_role("group", name="常用场景").get_by_role("button")).to_have_count(4)
    fits = home.evaluate("""(home, stacked) => {
        const a = home.querySelector('.personal-day').getBoundingClientRect()
        const b = home.querySelector('[data-testid="personal-focus"]').getBoundingClientRect()
        const clear = stacked ? a.bottom <= b.top : a.right <= b.left && Math.abs(a.top-b.top) < 2
        return clear && [...home.querySelectorAll('.personal-day, .personal-start, .day-head, .choices')]
          .every(e => e.scrollWidth <= e.clientWidth + 1)
    }""", stacked)
    assert fits, page.viewport_size


def verify(browser, port, passwords, args):
    tenant, project = helper["bootstrap"](port, *passwords, auth_timeout=120)
    admin = helper["Client"](port, auth_timeout=120).login("organizer", passwords[0])
    member = helper["Client"](port, auth_timeout=120).login("alice", passwords[1])
    api = "/api/teamops/" + tenant
    title = "在月度评审前核对各区已交付清单和需要负责人审核的异常"
    task = admin.call(api + "/tasks", approved(title=title, unitId="", projectId=project,
        owner="alice", reviewer="organizer", description="仅在团队任务内阅读的沟通记录",
        dueAt=(datetime.now(UTC) + timedelta(days=2)).isoformat(), criteria="逐区确认数据来源"))["task"]
    path = api + "/tasks/" + task["id"]
    actions = path + "/actions"
    errors = []
    staff = web["workbench"](browser,f"http://127.0.0.1:{port}",args.dist.resolve(),"alice",passwords[1],360,errors)
    staff.set_default_timeout(50000)
    staff.set_default_navigation_timeout(120000)
    staff.goto("/#/")
    day = staff.get_by_test_id("personal-work")
    expect(day).to_contain_text(title)
    detail = staff.get_by_role("dialog",name="任务详情",exact=True)
    queue = day.get_by_role("group", name="按团队任务状态筛选")
    queue.get_by_role("button",name="待认领").click()
    expect(queue.get_by_role("button",name="待认领")).to_have_attribute("aria-pressed","true")
    button(day,"查看并认领").click()
    expect(detail).to_contain_text("逐区确认数据来源")
    assert admin.call(path)["task"]["version"] == task["version"]
    button(detail,"认领任务").click()
    expect(detail).to_contain_text("已认领")
    close(staff,detail)
    expect(button(day,"更新进展")).to_be_visible()
    expect(button(day,"返回重点")).to_have_count(0)
    claimed=member.call(path)["task"]
    assert claimed["status"]=="IN_PROGRESS"
    assert member.call("/api/teamops/inbox/focus")["items"][0]["version"] == claimed["version"]
    assert "#/team" not in staff.url
    print("PASS home status filter, review before claim and automatic return to pending work",flush=True)
    home_layout(staff, stacked=True)
    expect(day).to_contain_text("验收项目")
    expect(day).not_to_contain_text("仅在团队任务内")
    assert not quick["get"](staff,"projects")
    expect(staff.locator(".project-manager-panel")).to_have_count(0)
    goal = staff.get_by_label("个人工作目标",exact=True)
    expect(goal).to_be_visible()
    personal_text = "我未发送的个人目标，不能出现在团队"
    goal.fill(personal_text)
    button(staff,"团队工作台").click()
    back = staff.locator('a.personal[href="#/"]')
    expect(back).to_be_visible()
    expect(staff.locator("body")).not_to_contain_text(personal_text)
    team_input = staff.get_by_label("查询团队进展",exact=True)
    expect(team_input).to_have_value("")
    team_text = "核实样品到货时间，先不交办"
    team_input.fill(team_text)
    back.click()
    expect(goal).to_have_value(personal_text)
    button(staff,"团队工作台").click()
    expect(team_input).to_have_value(team_text)
    assert not staff.evaluate("""markers=>[localStorage,sessionStorage].some(s=>
        Object.keys(s).some(k=>markers.some(marker=>s.getItem(k)?.includes(marker))))""",[personal_text,team_text])
    team_input.fill("")
    back.click()
    expect(goal).to_have_value(personal_text)
    goal.fill("")
    hide = button(day,"隐藏详情")
    hide.focus()
    expect(hide).to_be_focused()
    fit(staff,day,args.screenshots,"home-mobile")
    hide.click()
    expect(button(day,"AI 帮我收尾")).to_have_count(0)
    expect(button(day,"用待办排计划")).to_have_count(0)
    expect(day).not_to_contain_text(title)
    staff.reload()
    expect(button(day,"显示详情")).to_be_visible()
    expect(day).not_to_contain_text(title)
    button(day,"显示详情").click()
    expect(day).to_contain_text(title)
    print("PASS no-project start, mobile layout, keyboard, hidden titles across reload",flush=True)

    detail = staff.get_by_role("dialog",name="任务详情",exact=True)
    button(day,"反馈困难").click()
    expect(detail).to_contain_text("确认后任务将标为阻塞")
    close(staff,detail)
    assert admin.call(path)["task"]["version"] == claimed["version"]
    button(day,"更新进展").click()
    note = detail.get_by_label("进展说明",exact=True)
    draft = "对账依据已齐，等待区域复核。"
    note.fill(draft)
    staff.keyboard.press("Escape")
    keep = button(staff,"继续编辑")
    expect(keep).to_be_visible()
    keep.click()
    expect(note).to_have_value(draft)
    changed = admin.call(actions,approved(action="REMIND",version=claimed["version"],note="请补充完成比例"))["task"]
    expect(detail).to_contain_text("编辑期间任务有更新")
    submit = button(detail,"确认更新进展")
    expect(submit).to_be_disabled()
    button(detail,"保留文字并核对新版").click()
    expect(note).to_have_value(draft)
    assert admin.call(path)["task"]["version"] == changed["version"]
    note.fill("当前进度：25%，还缺华南数据")
    button(detail,"75%").click()
    expect(detail).to_contain_text("与填写的进度不一致")
    expect(submit).to_be_disabled()
    note.fill(draft)
    submit.click()
    expect(detail).to_contain_text("进度已同步到团队工作台")
    close(staff,detail)
    expect(day).to_contain_text("75%")
    expect(day).not_to_contain_text("收到催办")
    saved = admin.call(path)["task"]
    assert saved["progress"] == 75 and saved["lastNote"] == draft
    assert admin.call(api+"/workload/tasks")["items"][0]["progress"] == 75
    button(day,"更新进展").click()
    note.fill("去重后按新口径重算")
    button(detail,"25%").click()
    expect(submit).to_be_disabled()
    reason = detail.get_by_label("下调原因",exact=True)
    reason.fill("剔除重复记录")
    expect(submit).to_be_enabled()
    web["fits"](staff)
    button(detail,"保留当前 75%").click()
    expect(reason).not_to_be_visible()
    button(detail,"返回").click()
    button(staff,"放弃草稿").click()
    expect(note).not_to_be_visible()
    close(staff,detail)
    assert admin.call(path)["task"]["version"] == saved["version"]
    print("PASS dirty exit, stale version, retained text, numeric checks, correction guard and explicit discard",flush=True)

    staff.set_viewport_size({"width":1360,"height":920})
    home_layout(staff, stacked=False)
    fit(staff,day,args.screenshots,"home-desktop")
    daily = staff.locator(".daily")
    plan = daily.get_by_label("本次工作内容", exact=True)
    preview = daily.locator(".capture pre")
    with staff.expect_response(lambda r: "/inbox/focus" in r.url and "watch=false" in r.url):
        button(day, "用待办排计划").click()
    expect(plan).to_have_value(re.compile("安排今天的工作"))
    expect(preview).to_have_count(1)
    expect(preview).to_contain_text(title)
    expect(preview).to_contain_text("75%")
    expect(preview).not_to_contain_text("仅在团队任务内")
    staff.keyboard.press("Escape")
    expect(daily).not_to_be_visible()
    button(day, "AI 帮我收尾").click()
    expect(daily).to_contain_text("当前还有未完成的草稿")
    expect(button(daily, "开始起草")).to_be_disabled()
    button(daily, "仅保留原草稿").click()
    expect(plan).to_have_value(re.compile("安排今天的工作"))
    expect(preview).to_have_count(1)
    assert not quick["get"](staff, "projects")
    assert admin.call(path)["task"]["version"] == saved["version"]
    # The unsent plan is only kept in this page's memory. Exercise a fresh closing draft.
    staff.reload()
    expect(day).to_contain_text("75%")
    print("PASS side-by-side home, stacked mobile, private plan and explicit separation from closeout", flush=True)
    for attempt in range(2):
        with staff.expect_response(lambda r: "/inbox/focus" in r.url and "watch=false" in r.url):
            button(day, "AI 帮我收尾").click()
        expect(daily.get_by_label("本次工作内容",exact=True)).to_have_value("整理今日收尾。分开列出已完成且有依据的成果、阻塞与待拍板、明天优先做的三件事。逐条写明下一步、负责人和期限，缺失写待确认。不要把收到的待办当作已完成，不足三件不要凑数。")
        expect(preview).to_have_count(1)
        expect(preview).to_contain_text(title)
        expect(preview).to_contain_text("75%")
        expect(preview).not_to_contain_text("仅在团队任务内")
        staff.keyboard.press("Escape")
        expect(daily).not_to_be_visible()
    # New material after a private roll-up must stay separate unless explicitly merged.
    staff.locator(".personal-start").get_by_role("button",name="写周报",exact=True).click()
    expect(daily).to_contain_text("当前还有未完成的草稿")
    expect(button(daily,"开始起草")).to_be_disabled()
    button(daily,"仅保留原草稿").click()
    expect(preview).to_have_count(1)
    staff.keyboard.press("Escape")
    expect(daily).not_to_be_visible()
    assert not quick["get"](staff,"projects")
    assert admin.call(path)["task"]["version"] == saved["version"]
    print("PASS fresh closeout read, one private source on repeat, no project, sends or task changes",flush=True)
    button(day,"AI 帮我准备").click()
    draft_input = staff.get_by_label("个人草稿内容", exact=True)
    expect(draft_input).to_be_visible()
    source = draft_input.input_value()
    assert title in source and "逐区确认数据来源" in source and "仅在团队任务内" not in source
    private = source + "\n我自己尚未核实的假设"
    draft_input.fill(private)
    button(staff,"创建个人草稿").click()
    compose = staff.get_by_label("向 Agent 发送消息",exact=True)
    expect(compose).to_have_value(private)
    personal, = quick["get"](staff,"projects")
    session = quick["unsent"](staff,personal["id"])
    back = button(staff,"回到团队任务")
    expect(back).to_be_visible()
    link = "/api/teamops/inbox/draft-link/latest?tenantId=" + tenant + "&id=" + task["id"]
    assert member.call(link) == {"projectId":personal["id"], "sessionId":session}
    admin.call(link, expect=204)
    back.click()
    expect(detail).to_contain_text(title)
    close(staff,detail)
    # A real navigation across workspaces destroys the personal page.
    staff.goto("/#/team?tenant="+tenant)
    expect(staff.get_by_role("navigation",name="团队工作台")).to_be_visible()
    staff.goto("/#/")
    expect(day).to_contain_text(title)
    button(day,"AI 帮我准备").click()
    button(staff,"继续上次工作").click()
    expect(compose).to_have_value(private)
    assert quick["unsent"](staff,personal["id"]) == session
    assert "尚未核实" not in str(admin.call(path))
    assert admin.call(path)["task"]["version"] == saved["version"]
    lead=verify_lead(browser, port, passwords, args, tenant, title, errors)
    button(staff, "返回个人首页").click()
    expect(day).to_contain_text(title)
    # From this point the employee completes the round trip on the personal page.
    changes=[]
    staff.on("framenavigated",lambda frame: changes.append(frame.url) if frame==staff.main_frame and "#/team" in frame.url else None)
    button(day,"反馈困难").click()
    detail.get_by_label("遇到什么困难，需要谁协助？").fill("需要区域经理提供复核人")
    button(detail,"确认上报阻塞").click()
    expect(detail).to_contain_text("已阻塞 · 已保存")
    close(staff,detail)
    blocked=member.call(path)["task"]
    assert blocked["status"]=="BLOCKED"

    minutes=admin.call(api + "/meetings",dict(title="华南评审",requestId=str(uuid4()),timeZone="Asia/Shanghai",
        participants=["alice"],projectId=project,unitId="",allowModel=False,text="决策：本周由各区独立复核。",
        heldAt=(datetime.now(UTC)-timedelta(hours=1)).isoformat()))
    personal_panel="/api/teamops/inbox/morning"
    assert not member.call(personal_panel)["items"]
    overview=admin.call(personal_panel)["items"]
    assert {x["id"] for x in overview}=={minutes["id"],task["id"]}
    assert "独立复核" not in str(overview)
    lead.set_viewport_size({"width":1366,"height":900})
    lead.goto("/#/")
    morning=lead.get_by_test_id("personal-work")
    expect(morning).to_contain_text("纪要草稿待确认")
    expect(morning).to_contain_text("同事遇到阻塞")
    for width in (1366,360):
        lead.set_viewport_size({"width":width,"height":900})
        fit(lead,morning,args.screenshots,"lead-focus-"+str(width))
    expect(morning).to_contain_text("华南评审")
    expect(day).not_to_contain_text("华南评审")
    button(morning,"帮忙协调").click()
    panel=lead.get_by_role("dialog",name="任务详情",exact=True)
    expect(panel).to_contain_text("需要区域经理提供复核人")
    editor=panel.get_by_label("协调意见",exact=True)
    editor.fill("已协调各区负责人，下午三点一起复核")
    assert admin.call(path)["task"]["version"]==blocked["version"]
    button(panel,"确认协调意见").click()
    expect(panel).to_contain_text("协调意见已写入负责人工作台")
    close(lead,panel)
    expect(day).to_contain_text("收到协调回复",timeout=40000)
    button(day,"查看回复").click()
    expect(detail).to_contain_text("下午三点一起复核")
    assert member.call(path)["task"]["status"]=="BLOCKED"
    button(detail,"解除阻塞").click()
    expect(detail).to_contain_text("已解除阻塞")
    close(staff,detail)
    assert admin.call(path)["task"]["status"]=="IN_PROGRESS"
    expect(day).not_to_contain_text("收到协调回复",timeout=40000)
    expect(morning).not_to_contain_text("同事遇到阻塞",timeout=40000)
    verify_home_submission(staff,day,detail,member,admin,path,title,personal)
    verify_return_and_resubmit(staff, day, detail, admin, path)
    verify_multiple_teams(staff, admin, "alice", tenant, 1, title)
    assert not changes and "#/team" not in staff.url
    button(morning,"核对纪要").click()
    expect(lead.locator(".meeting-content")).to_contain_text("华南评审")
    assert admin.call(api+"/meetings/"+minutes["id"])["status"]=="DRAFT"
    assert not member.call(api+"/meetings")["items"]
    print("PASS manager saw scoped draft and blocker, replied once, member saw guidance and resumed, minutes stayed private", flush=True)
    assert not errors, errors
    print("PASS private working draft, original task link, private resume after switching, no automatic submission", flush=True)


def verify_home_submission(staff,day,detail,member,admin,path,title,personal):
    personal_api=runpy.run_path(str(HERE / "verify-teamops-personal.py"))
    project=personal_api["post"](staff.context,"projects",name="第二份工作资料",description="")["id"]
    file_title="各区清单核对结果"
    file=personal_api["upload"](staff.context,project,file_title,b"area,amount\nEast,42\n")
    work=day.get_by_role("group",name="按团队任务状态筛选")
    work.get_by_role("button",name="进行中").click()
    expect(work.get_by_role("button",name="进行中")).to_have_attribute("aria-pressed","true")
    button(day,"提交验收").click()
    detail.get_by_label("提交说明",exact=True).fill("复核完成，请按各区数据核验")
    button(detail,"选择个人成果").click()
    projects=detail.get_by_label("成果所在项目",exact=True)
    pick=detail.get_by_role("combobox",name="个人成果版本")
    consent=detail.get_by_label("确认共享此版本",exact=True)
    submit=button(detail,"确认提交验收")
    for switch in (True,False):
        with staff.expect_response(lambda r: "/outputs?" in r.url and project in r.url):
            projects.select_option(project)
        expect(pick).to_be_enabled()
        pick.click()
        staff.locator("li[role=option]:visible").filter(has_text=file_title).click()
        expect(consent).not_to_be_checked()
        expect(submit).to_be_disabled()
        consent.check()
        expect(submit).to_be_enabled()
        if switch:
            projects.select_option(personal["id"])
            expect(consent).to_have_count(0)
            expect(submit).to_be_disabled()
    assert member.call(path)["task"]["status"]=="IN_PROGRESS"
    with staff.expect_request(lambda r:r.method=="POST" and r.url.endswith(path+"/actions")) as request:
        submit.click()
    assert request.value.post_data_json["output"] == {
        "projectId":project,"resourceId":file["id"],"version":1,"checksum":file["checksum"],"consent":True}
    expect(detail).to_contain_text("待验收")
    close(staff,detail)
    expect(button(day,"查看提交")).to_be_visible()
    expect(day).to_contain_text("100%")
    review=admin.call(path)
    events=[e for e in review["history"] if e["action"]=="SUBMIT"]
    assert review["task"]["status"]=="SUBMITTED" and len(events)==1
    assert events[0]["attachment"]["checksum"]==file["checksum"]
    assert project not in str(review) and personal["id"] not in str(review)
    print("PASS home submission, changing projects clears consent, exactly one frozen attachment",flush=True)
    with staff.expect_request(lambda r:r.method=="POST" and r.url.endswith("/brief")) as generated:
        button(day,"我的周报").click()
    assert generated.value.post_data_json["mine"] is True
    report=staff.get_by_test_id("personal-weekly")
    expect(report.locator(".work-report")).to_contain_text(title)
    report.get_by_title("核对原任务 · "+title,exact=True).first.click()
    expect(detail).to_contain_text(title)
    close(staff,detail)
    expect(report).to_be_visible()
    staff.keyboard.press("Escape")
    expect(report).not_to_be_visible()
    print("PASS personal weekly draft with source inspection without opening team view",flush=True)


def verify_return_and_resubmit(staff, day, detail, admin, path):
    first = admin.call(path)["task"]
    reason = "请补充窄屏下的异常列表"
    admin.call(path + "/actions", approved(action="RETURN", version=first["version"], reason=reason))
    categories = day.get_by_role("group", name="按团队任务状态筛选")
    categories.get_by_role("button", name="待修改").click()
    expect(day.locator("article")).to_have_count(1)
    button(day, "看退回意见").click()
    expect(detail).to_contain_text(reason)
    close(staff, detail)
    button(day, "提交验收").click()
    detail.get_by_label("提交说明", exact=True).fill("两种屏幕宽度均已复测，重新提交。")
    detail.get_by_label("无需交付物时请说明原因").fill("已现场核对换行与控件位置。")
    button(detail, "确认提交验收").click()
    expect(detail).to_contain_text("待验收")
    close(staff, detail)
    expect(categories.get_by_role("button", name="待修改")).to_have_count(0)
    expect(button(day, "查看提交")).to_be_visible()
    result = admin.call(path)
    assert result["task"]["status"] == "SUBMITTED"
    assert [a["action"] for a in result["history"]].count("SUBMIT") == 2
    print("PASS inspection, revision and resubmission without switching workspaces", flush=True)


def verify_multiple_teams(staff, admin, user, original_team, existing_count, original_title):
    # Cross the focus limit. Work is paged by the server; a filtered preview
    # cannot satisfy these checks. Use two independent membership scopes.
    name = "跨部门交付组"
    other = admin.call("/api/teamops/tenants", approved(name=name))["id"]
    scope = "/api/teamops/" + other
    admin.call(scope + "/members", approved(username=user, displayName="陈静",
        role="MEMBER", unitId="", enabled=True, version=0))
    project = admin.call(scope + "/projects", approved(name="联合评审", owner="organizer",
        memberIds=[user]))["id"]
    for i in range(8):
        admin.call(scope + "/tasks", approved(title=f"联合验收第{i+1}批数据", owner=user,
            reviewer="organizer", projectId=project, criteria="核对独立样本",
            dueAt=(datetime.now(UTC) + timedelta(days=3+i)).isoformat()))
    staff.reload()
    day = staff.get_by_test_id("personal-work")
    categories = day.get_by_role("group", name="按团队任务状态筛选")
    count = existing_count + 8
    categories.get_by_role("button", name=re.compile(rf"^本人任务\s*{count}$")).click()
    expect(day).to_contain_text(f"共 {count} 项")
    expect(day.locator("article")).to_have_count(6)
    first = set(day.locator("article strong").all_text_contents())
    button(day, "下一页").click()
    expect(day).to_contain_text("2 / 2")
    expect(day.locator("article")).to_have_count(count-6)
    second = set(day.locator("article strong").all_text_contents())
    assert len(first | second) == count and original_title in first | second, (first, second)
    expect(day).to_contain_text("联合验收")
    button(day, "我的周报").click()
    weekly = staff.get_by_test_id("personal-weekly")
    teams = weekly.get_by_label("周报团队", exact=True)
    expect(teams).to_have_value("")
    expect(weekly.locator(".work-report")).to_have_count(0)
    teams.select_option(original_team)
    report = weekly.locator(".work-report")
    expect(report).to_contain_text(original_title)
    expect(report).not_to_contain_text("联合验收")
    teams.select_option(other)
    expect(report).to_contain_text("联合验收")
    expect(report).not_to_contain_text(original_title)
    staff.keyboard.press("Escape")
    expect(weekly).not_to_be_visible()
    expect(day).to_contain_text("2 / 2")
    button(day,"返回重点").click()
    expect(day.locator(".team-pagination")).to_have_count(0)
    print("PASS cross-team paging beyond focus limit, team-isolated personal reports and retained page", flush=True)


def verify_lead(browser, port, passwords, args, tenant, title, errors):
    lead = web["workbench"](browser,f"http://127.0.0.1:{port}",args.dist.resolve(),"organizer",passwords[0],1366,errors)
    lead.set_default_timeout(50000)
    lead.goto("/#/team?tenant=" + tenant)
    jump = lead.get_by_test_id("today-workload-link")
    expect(jump).to_be_visible()
    expect(lead.locator("section.workload")).to_have_count(0)
    jump.click()
    lead.locator("section.workload button.person").filter(has_text="alice").click()
    with lead.expect_request(lambda r:r.url.endswith("/brief")) as read:
        button(lead.locator("section.workload"),"生成个人日报").click()
    assert read.value.post_data_json["owner"] == "alice"
    report = lead.locator(".brief .response")
    expect(report).to_contain_text("日报草稿")
    expect(report).to_contain_text(title)
    for width in (1366,1121,960,360):
        lead.set_viewport_size({"width":width,"height":840})
        fit(lead,report,args.screenshots,"report-"+str(width))
        assert lead.evaluate("""()=>[...document.querySelectorAll(".mast,.nav-bar,.brief,.workload,.listing")]
            .every(e=>e.scrollWidth<=e.clientWidth+1)""")
    print("PASS team workload, member-only report without model, responsive widths",flush=True)
    return lead


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, default=helper["DEFAULT_JAR"])
    parser.add_argument("--java", default="java")
    parser.add_argument("--dist", type=Path, default=HERE.parent / "frontend/dist")
    parser.add_argument("--chromium")
    parser.add_argument("--screenshots", type=Path)
    args = parser.parse_args()
    if not __debug__ or not args.jar.is_file() or not (args.dist / "index.html").is_file():
        parser.error("Build the backend and web client and run without -O")
    if args.screenshots:
        args.screenshots.mkdir(parents=True,exist_ok=True)
    passwords = [secrets.token_urlsafe(32) for _ in range(2)]
    expect.set_options(timeout=50000)
    with tempfile.TemporaryDirectory(prefix="teamops-day-") as root:
        with helper["backend"](args.java,args.jar.resolve(),Path(root),passwords[0]) as port,sync_playwright() as pw:
            with pw.chromium.launch(executable_path=args.chromium) as browser:
                verify(browser,port,passwords,args)


if __name__ == "__main__":
    main()
