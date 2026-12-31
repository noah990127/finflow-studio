"""Run the review, stage verification, objective and personal reuse workflow with two real logins.

Build the frontend and backend first. Only loopback is used. All data lives in an ephemeral
database and no model call, mail, enterprise connector or other external service is needed.
"""
import argparse
from datetime import UTC, datetime, timedelta
from pathlib import Path
import re
import runpy
import secrets
import tempfile

from playwright.sync_api import expect, sync_playwright

HERE = Path(__file__).resolve().parent
web = runpy.run_path(str(HERE / "verify-teamops-handoff.py"))
helper = web["helpers"]
Client, approved = helper["Client"], helper["approved"]
button, fits = web["button"], web["fits"]


def verify_reuse(a,b,member,tenant,base,task,make_task,change,errors):
    method = b.call(base + "/playbooks", approved(taskId=task["id"], taskVersion=task["version"], baseVersion=0,
        publish=False, validDays=30, content=dict(title="核对项目预算", scenario="预算与成本复核", steps="先锁定基线，再核对变动",
                                              checks="确认差异清单", pitfalls="记录期间")))
    assert method["state"] == "PENDING" and not b.call(base + "/playbooks")["items"]
    a.call(base + "/playbooks/" + method["id"] + "/actions", approved(action="APPROVE", version=method["version"]))
    next_task = change(b, make_task(), "CLAIM")
    path = base + "/tasks/" + next_task["id"] + "/stages"
    plan = b.call(path)
    b.call(path, approved(action="PLAN", taskVersion=next_task["version"], version=0, stages=plan["draft"]))
    member.goto("/#/personal?tenant=" + tenant + "&task=" + next_task["id"])
    button(member.locator(".tf-drawer:visible"), "交给个人 Agent").click()
    draft = member.get_by_label("个人草稿内容", exact=True)
    expect(draft).not_to_have_value(re.compile("锁定基线"))
    expect(draft).to_have_value(re.compile("未提交"))
    button(member, "移除阶段计划 · 已核验 0%").click()
    expect(draft).not_to_have_value(re.compile("阶段计划"))
    button(member, "加入阶段计划 · 已核验 0%").click()
    button(member, "加入相似项目方法 · 核对项目预算").click()
    expect(draft).to_have_value(re.compile("先锁定基线"))
    expected = draft.input_value()
    assert "未提交" in expected and "alice" not in expected and "现场复核明细" not in expected
    fits(member)
    button(member, "创建个人草稿").click()
    expect(member.get_by_label("向 Agent 发送消息", exact=True)).to_have_value(expected, timeout=15000)
    session = member.get_by_label("历史对话", exact=True).input_value()
    assert b.call("/api/assistant/sessions/" + session + "/messages") == []
    assert b.call(base + "/playbooks")["items"][0]["uses"] == 1
    assert not errors, errors
    print("PASS project review, personally selected method and plan in an unsent Agent draft", flush=True)

def verify(browser, dist, port, tenant, project, passwords, delivery_reuse=False):
    origin, errors = f"http://127.0.0.1:{port}", []
    lead = web["workbench"](browser, origin, dist, "organizer", passwords[0], 1280, errors)
    member = web["workbench"](browser, origin, dist, "alice", passwords[1], 360, errors)
    a = Client(port,auth_timeout=web["test_auth_timeout"]()/1000).login("organizer", passwords[0])
    b = Client(port,auth_timeout=web["test_auth_timeout"]()/1000).login("alice", passwords[1])
    base = "/api/teamops/" + tenant
    project_url = base + "/projects/" + project
    due = (datetime.now(UTC) + timedelta(days=5)).isoformat()
    title = "核对项目预算与成本"
    criteria = "核实预算基线；确认成本差异"

    def make_task():
        return a.call(base + "/tasks", approved(title=title, criteria=criteria, owner="alice", reviewer="organizer",
                      projectId=project, unitId="", dueAt=due, priority="P1"))["task"]

    def change(client, task, action, **fields):
        return client.call(base + "/tasks/" + task["id"] + "/actions",
                           approved(action=action, version=task["version"], **fields))["task"]

    def open_plan(client, task):
        return client.call(base + "/tasks/" + task["id"] + "/stages")

    if delivery_reuse:
        current=change(b,make_task(),"CLAIM")
        old=change(b,current,"SUBMIT",note="第一轮预算",noEvidenceReason="已在线下汇报")
        returned=change(a,old,"RETURN",reason="需要补充各项依据")
        latest=change(b,returned,"SUBMIT",note="已补充本轮差异",noEvidenceReason="已在会上复核")
        lead.goto("/#/personal?tenant="+tenant+"&task="+latest["id"])
        panel=lead.get_by_role("dialog",name="任务详情",exact=True)
        versions=panel.get_by_label("切换交付记录",exact=True)
        expect(versions).to_be_visible()
        versions.select_option(str(old["version"]))
        delivery=panel.get_by_role("region",name="本次交付",exact=True)
        expect(delivery).to_contain_text("第一轮预算")
        expect(button(panel,"验收通过")).to_be_disabled()
        button(panel,"交接验收与协作").click()
        button(panel,"返回").click()
        expect(versions).to_have_value(str(old["version"]))
        expect(button(panel,"验收通过")).to_be_disabled()
        button(delivery,"回到最新记录").click()
        expect(delivery).to_contain_text("已补充本轮差异")
        button(panel,"验收通过").click()
        button(panel,"确认验收通过").click()
        expect(panel).to_contain_text("已验收")
        finished=a.call(base+"/tasks/"+latest["id"])["task"]
        assert finished["status"]=="ACCEPTED" and finished["version"]==latest["version"]+1
        print("PASS reviewing a historical version remains blocked across handover and cancellation",flush=True)
        verify_reuse(a,b,member,tenant,base,finished,make_task,change,errors)
        return

    goal = a.call(project_url + "/objectives", approved(name="完成首轮验收", source="ACCEPTED_TASKS",
                  baseline=0, target=1, dueAt=due))
    assert goal["actual"] == 0
    task = make_task()
    lead.goto("/#/team?tenant=" + tenant)
    member.goto("/#/team?tenant=" + tenant)
    today = lead.locator("section.today")
    button(today, "查看简报").click()
    expect(today).to_contain_text("我交办的未结任务 1", timeout=20000)
    expect(today).to_contain_text("目标达成 0 / 1")
    button(lead, "进展分布").click()
    breakdown = lead.get_by_role("dialog", name="按部门、项目或负责人查看")
    button(breakdown, "项目").click()
    breakdown.locator("button.group").first.click()
    expect(breakdown).not_to_be_visible()
    expect(lead.get_by_label("按任务状态筛选")).to_have_value("ALL")
    button(lead.locator(".filters"), "重置").click()
    button(today, "跟踪变化").click()
    button(lead, "开始跟踪").click()
    expect(button(today, "新变化 0")).to_be_visible()
    heading = member.get_by_role("heading", name="团队任务", level=1, exact=True)
    expect(heading).to_be_visible()
    expect(member.locator("section.today")).to_have_count(0)
    row = member.locator(".listing button.task").filter(has_text=title)
    expect(row).to_contain_text("待认领")
    expect(row).to_contain_text("去认领")
    fits(member)
    assert heading.evaluate("e => parseFloat(getComputedStyle(e).fontSize) >= 16")
    row.click()
    panel = member.locator(".tf-drawer:visible")
    button(panel, "认领任务").click()
    button(panel, "更新进展").click()
    panel.get_by_label("进展说明", exact=True).fill("已完成 75%，初步核实预算基线")
    button(panel, "确认更新进展").click()
    expect(panel).to_contain_text("75%")
    stages = panel.locator(".stages")
    stages.locator("> summary").click()
    button(stages, "确认并锁定计划").click()
    button(stages, "选择证据申请核验").first.click()
    button(stages, "提交核验").click()
    expect(stages.locator("> summary")).to_contain_text("1 项待核验")
    fits(member)
    expect(today).to_contain_text("待我核验阶段", timeout=15000)
    expect(today).to_contain_text("新变化 1")
    assert a.call("/api/teamops/inbox?filter=REVIEW")["items"][0]["id"] == task["id"]
    button(today, "新变化 1").click()
    review = lead.locator(".review:visible")
    expect(review).to_contain_text("提交阶段证据")
    button(review, "已回顾全部 1 项，继续跟踪").click()
    expect(today).to_contain_text("新变化 0")
    today.locator(".lead").click()
    lead_panel = lead.locator(".tf-drawer:visible")
    lead_stages = lead_panel.locator(".stages")
    lead_stages.locator("> summary").click()
    button(lead_stages, "核验通过").click()
    expect(stages.locator("> summary")).to_contain_text("已核验 50%", timeout=15000)
    assert a.call("/api/teamops/inbox?filter=REVIEW")["total"] == 0
    task = b.call(base + "/tasks/" + task["id"])["task"]
    assert task["progress"] == 75 and open_plan(a, task)["verifiedProgress"] == 50
    assert a.call(project_url + "/objectives")["items"][0]["actual"] == 0
    print("PASS 360px member, 1280px manager, live review, reported 75%, verified 50%, accepted 0", flush=True)

    task = change(b, task, "SUBMIT", note="核对完成", noEvidenceReason="现场复核明细")
    assert a.call(project_url + "/objectives")["items"][0]["actual"] == 0
    task = change(a, task, "ACCEPT")
    expect(today).to_contain_text("目标达成 1 / 1", timeout=15000)
    assert a.call(project_url + "/objectives")["items"][0]["state"] == "MET"
    assert not b.call(base + "/today")["objectives"]["activeCount"]
    print("PASS goal advanced on final acceptance only and is scoped to project managers", flush=True)

    verify_reuse(a,b,member,tenant,base,task,make_task,change,errors)

    # Managers must be able to reach every pending intervention and must not
    # accidentally mark unseen changes as read from the first page.
    a.call(base + "/today/checkpoint", approved(revision=a.call(base + "/today")["revision"]))
    for index in range(21):
        item = a.call(base + "/tasks", approved(title=f"资源核对{index} " + "跨部门配合" * 15,
                      criteria=criteria, owner="alice", reviewer="organizer", projectId=project,
                      unitId="", dueAt=due, priority="P1"))["task"]
        item = change(b, item, "CLAIM")
        change(b, item, "BLOCK", reason="需要协调接手人")
    lead.set_viewport_size(dict(width=360, height=840))
    lead.reload()
    button(today, "查看简报").click()
    follow = today.locator(".follow-items")
    expect(follow.locator(".row")).to_have_count(10)
    assert follow.evaluate("e => e.scrollWidth <= e.clientWidth + 1")
    button(follow, "下一页").click()
    expect(follow.locator(".team-pagination")).to_contain_text("2 / 3")
    button(follow, "下一页").click()
    expect(follow.locator(".team-pagination")).to_contain_text("3 / 3")
    expect(follow).to_contain_text("资源核对")
    button(today, "需协调 1").click()
    expect(follow).to_contain_text("同日有 22 项交付")
    fits(lead)
    button(today, "新变化 21").click()
    expect(review).to_contain_text("还有 1 项变化")
    expect(button(review, "已回顾全部 21 项，继续跟踪")).not_to_be_visible()
    button(review, "下一页").click()
    button(review, "已回顾全部 21 项，继续跟踪").click()
    expect(today).to_contain_text("新变化 0")
    assert not errors, errors
    print("PASS manager follow-up paging, capacity signal and guarded multi-page review at 360px", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", default="java")
    parser.add_argument("--jar", type=Path, default=helper["DEFAULT_JAR"])
    parser.add_argument("--dist", type=Path, default=HERE.parent / "frontend" / "dist")
    parser.add_argument("--chromium")
    parser.add_argument("--delivery-reuse",action="store_true",help="Run the two-version handoff and reuse path")
    args = parser.parse_args()
    if not __debug__ or not args.jar.is_file() or not (args.dist / "index.html").is_file():
        parser.error("Build the backend and frontend and run without -O")
    passwords = [secrets.token_urlsafe(32) for _ in range(2)]
    with tempfile.TemporaryDirectory(prefix="teamops-review-") as tmp:
        with helper["backend"](args.java, args.jar.resolve(), Path(tmp), passwords[0]) as port:
            tenant, project = helper["bootstrap"](port, *passwords, auth_timeout=web["test_auth_timeout"]()/1000)
            with sync_playwright() as pw:
                browser = pw.chromium.launch(executable_path=args.chromium)
                try:
                    verify(browser, args.dist.resolve(), port, tenant, project, passwords,args.delivery_reuse)
                finally:
                    browser.close()


if __name__ == "__main__":
    main()
