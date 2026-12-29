"""Check AI contribution reporting in a disposable local Java + Vue instance.

Requires a built app, JDK 21 and Python Playwright with Chromium. Real task
transitions and separate logins, without enterprise systems or model calls.
"""
import argparse
from datetime import UTC, datetime, timedelta
from pathlib import Path
import runpy
import secrets
import tempfile

from playwright.sync_api import expect, sync_playwright

HERE = Path(__file__).resolve().parent
web = runpy.run_path(str(HERE / "verify-teamops-handoff.py"))
helper = web["helpers"]
Client, approved = helper["Client"], helper["approved"]
button, fits = web["button"], web["fits"]


def verify(browser, dist, port, tenant, passwords):
    admin = Client(port).login("organizer", passwords[0])
    base = "/api/teamops/" + tenant
    root = base + "/impact"
    people = ["alice", "member2", "member3"]
    for index, person in enumerate(people[1:], 2):
        invite = admin.call("/api/auth/invitations", dict(username=person, reset=False))
        Client(port).call("/api/auth/accept-invite", dict(token=invite["token"], password=passwords[index]))
        admin.call(base + "/members", approved(username=person, displayName=person, role="MEMBER",
                                              unitId="", enabled=True, version=0))
    project = admin.call(base + "/projects", approved(name="改进日常工作", owner="organizer", memberIds=people))
    due = (datetime.now(UTC) + timedelta(days=5)).isoformat()
    workflow = "/api/teamops/my-workflows"
    alice = Client(port).login("alice", passwords[1])
    draft = alice.call(workflow + "/personal", approved(actor="alice", action="SAVE", version=0, id="",
                     title="预算复核标准", instructions="先核对原始票据再校验小计"))["id"]
    def act(client, person, action, target):
        return client.call(workflow + "/actions", approved(actor=person, action=action, id=target,
                           tenant=tenant, projectId=project["id"], version=1))["id"]
    edition = act(alice, "alice", "SUBMIT", draft)
    act(admin, "organizer", "APPROVE", edition)
    ids = []
    for index, person in enumerate(people, 1):
        employee = Client(port).login(person, passwords[index])
        employee.call(root, expect=403)
        task = admin.call(base + "/tasks", approved(title="复核预算", criteria="逐笔查对", owner=person, reviewer="organizer",
                          projectId=project["id"], unitId="", dueAt=due, priority="P1"))["task"]
        ids.append(task["id"])
        path = base + "/tasks/" + task["id"] + "/actions"
        task = employee.call(path, approved(version=task["version"], action="CLAIM"))["task"]
        act(employee, person, "USE", edition)
        task = employee.call(path, approved(version=task["version"], action="SUBMIT",
                             note="已核对", noEvidenceReason="现场展示"))["task"]
        admin.call(path, approved(version=task["version"], action="ACCEPT"))
        sample = root + "/tasks/" + task["id"]
        if person != "alice":
            employee.call(sample, dict(version=0, confirmed=True, remove=False, workflow="ANALYSIS", changes="NONE", manual=35, assisted=15))
        admin.call(sample, expect=403)
    overview = admin.call(root)
    assert not overview["comparisons"]
    flow, = overview["flows"]["items"]
    assert flow["uses"] == 3 and not flow.get("comparison") and flow["edition"]["id"] == edition
    assert sum(item["submitted"] for item in overview["deliveries"]) == 3
    assert not any(item["assisted"] for item in overview["deliveries"])
    errors = []
    origin = f"http://127.0.0.1:{port}"
    lead = web["workbench"](browser, origin, dist, "organizer", passwords[0], 1280, errors)
    member = web["workbench"](browser, origin, dist, "alice", passwords[1], 360, errors)
    route = "/#/team?tenant=" + tenant
    member.goto(route + "&task=" + ids[0])
    form = member.get_by_role("region", name="AI 协作反馈")
    button(form, "这次用 AI 省时了吗？").click()
    form.get_by_label("AI 参与的流程").select_option("ANALYSIS")
    form.get_by_label("同类工作纯人工用时").fill("20")
    form.get_by_label("本次人工用时").fill("30")
    form.get_by_label("对 AI 初稿做了多少修改").select_option("REDONE")
    assert form.locator("button").first.evaluate("e => getComputedStyle(e).fontSize") == "14px"
    assert form.evaluate("e => e.scrollWidth <= e.clientWidth + 1")
    form.get_by_label("对 AI 初稿做了多少修改").focus()
    member.keyboard.press("Tab")
    expect(button(form, "保存反馈")).to_be_focused()
    fits(member)
    button(form, "保存反馈").click()
    expect(form).to_contain_text("已记录")
    lead.goto(route)
    today = lead.locator("section.today")
    button(today, "查看简报").click()
    button(today, "AI 成效").click()
    panel = lead.get_by_role("region", name="团队 AI 成效")
    expect(panel).to_contain_text("平均节省 10 分钟")
    expect(panel).to_contain_text("人工修改 1 份（33.3%）")
    expect(panel).to_contain_text("含重做 1 份")
    assert panel.locator("h3").first.evaluate("e => getComputedStyle(e).fontSize") == "16px"
    for width in (1280, 360):
        lead.set_viewport_size(dict(width=width, height=840))
        fits(lead)
        assert panel.evaluate("e => e.scrollWidth <= e.clientWidth + 1")
    button(form, "这次用 AI 省时了吗？").click()
    expect(form.get_by_label("本次人工用时")).to_have_value("30")
    for index, person in enumerate(people[1:], 2):
        employee = Client(port).login(person, passwords[index])
        employee.call(root + "/tasks/" + ids[index-1],
                      dict(version=1, confirmed=True, workflow="STANDARD", editionId=edition,
                           remove=False, changes="NONE", manual=35, assisted=15))
    assert not admin.call(root)["flows"]["items"][0].get("comparison")
    form.get_by_label("AI 参与的流程").select_option("edition/" + edition)
    button(form, "保存反馈").click()
    expect(form).to_contain_text("已记录")
    button(panel, "刷新").click()
    row = panel.locator("article").filter(has=button(lead, "查看流程与版本")).filter(has_text="预算复核标准")
    expect(row).to_contain_text("3 份反馈")
    expect(row).to_contain_text("平均节省 10 分钟")
    expect(row).to_contain_text("人工修改 33.3%")
    expect(panel).to_contain_text("暂无达到汇总条件的反馈")
    button(row, "查看流程与版本").click()
    standard = lead.locator(".tf-drawer:visible .flow")
    expect(standard).to_contain_text("先核对原始票据再校验小计")
    lead.keyboard.press("Escape")
    expect(standard).not_to_be_visible()
    button(form, "这次用 AI 省时了吗？").click()
    expect(form.get_by_label("AI 参与的流程")).to_have_value("edition/" + edition)
    button(form, "撤回记录").click()
    button(form, "确认撤回").click()
    expect(form).to_contain_text("已撤回")
    button(panel, "刷新").click()
    expect(panel).to_contain_text("暂无达到汇总条件的反馈")
    expect(row).not_to_contain_text("份反馈")
    assert not admin.call(root)["comparisons"] and not admin.call(root)["flows"]["items"][0].get("comparison")
    assert not errors, errors
    print("PASS actual template uses, separate explicit attribution, scope threshold, review exact template and retract feedback")
    print("PASS AI impact paired comparisons, three distinct owners, no per-person access, withdrawal, keyboard and 360/1280")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", default="java")
    parser.add_argument("--jar", type=Path, default=helper["DEFAULT_JAR"])
    parser.add_argument("--dist", type=Path, default=HERE.parent / "frontend" / "dist")
    parser.add_argument("--chromium")
    args = parser.parse_args()
    if not __debug__ or not args.jar.is_file() or not (args.dist / "index.html").is_file():
        parser.error("Build the backend and frontend and run without -O")
    passwords = [secrets.token_urlsafe(32) for _ in range(4)]
    with tempfile.TemporaryDirectory(prefix="teamops-impact-") as tmp:
        with helper["backend"](args.java, args.jar.resolve(), Path(tmp), passwords[0]) as port:
            tenant, _ = helper["bootstrap"](port, *passwords[:2])
            with sync_playwright() as pw:
                browser = pw.chromium.launch(executable_path=args.chromium)
                try:
                    verify(browser, args.dist.resolve(), port, tenant, passwords)
                finally:
                    browser.close()


if __name__ == "__main__":
    main()
