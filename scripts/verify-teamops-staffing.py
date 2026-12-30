"""Verify transfer and delegated acceptance with three real accounts, H2 and Chromium.

Run with the packaged Java 21 application and the production frontend build.
Requires Python 3.11+ and Playwright. No enterprise services are contacted.
"""
import argparse
from datetime import UTC, datetime, timedelta
from pathlib import Path
import runpy
import secrets
import tempfile

from playwright.sync_api import expect, sync_playwright

HERE = Path(__file__).resolve().parent
checks = runpy.run_path(str(HERE / "verify-teamops-handoff.py"))
helper = checks["helpers"]
button, fits = checks["button"], checks["fits"]
approved = helper["approved"]


def choose(page, drawer, field, text):
    drawer.get_by_role("combobox", name=field, exact=True).click()
    page.get_by_role("option").filter(has_text=text).first.click()


def verify(browser, port, passwords, dist):
    auth_timeout = checks["test_auth_timeout"]() // 1000
    tenant, _ = helper["bootstrap"](port, *passwords[:2], auth_timeout=auth_timeout)
    base = "/api/teamops/" + tenant
    origin, errors = f"http://127.0.0.1:{port}", []
    admin = helper["Client"](port, auth_timeout=auth_timeout).login("organizer", passwords[0])
    alice = helper["Client"](port, auth_timeout=auth_timeout).login("alice", passwords[1])
    invite = admin.call("/api/auth/invitations", dict(username="bob", reset=False))
    helper["Client"](port, auth_timeout=auth_timeout).call("/api/auth/accept-invite", dict(token=invite["token"], password=passwords[2]))
    admin.call(base + "/members", approved(username="bob", displayName="李江", role="MEMBER",
                                           unitId="", enabled=True, version=0))
    bob = helper["Client"](port, auth_timeout=auth_timeout).login("bob", passwords[2])
    lead = checks["workbench"](browser, origin, dist, "organizer", passwords[0], 1280, errors)
    staff = checks["workbench"](browser, origin, dist, "alice", passwords[1], 360, errors)
    for page in (lead, staff):
        page.set_default_timeout(45000)
    team = "/#/team?tenant=" + tenant
    due = (datetime.now(UTC) + timedelta(days=2)).isoformat()
    task = admin.call(base + "/tasks", approved(title="交接项目报告", owner="alice", reviewer="organizer",
                                                 dueAt=due, criteria="完成核对"))["task"]
    staff.goto("/#/personal?tenant=" + tenant + "&task=" + task["id"])
    detail = staff.get_by_role("dialog", name="任务详情")
    button(detail, "认领任务").click()
    button(detail, "更新进展").click()
    detail.get_by_label("进展说明", exact=True).fill("已完成 60%，整理原始数据，下一步：核对各部门差额")
    button(detail, "确认更新进展").click()
    expect(button(detail, "委派 AI 成员")).to_be_visible()
    prior = admin.call(base + "/tasks/" + task["id"])["task"]
    assert prior["progress"] == 60
    button(detail, "@同事 · 申请转派").click()
    draft = detail.get_by_role("textbox", name="交接摘要")
    before = draft.input_value()
    assert "验收标准" in before and "核对各部门差额" in before and "整理原始数据" in before
    button(detail, "核对 v" + str(prior["version"])).click()
    expect(detail.locator('[data-history-version="' + str(prior["version"]) + '"]')).to_be_focused()
    button(detail, "返回交接摘要").click()
    expect(draft).to_be_focused()
    picker=detail.locator(".excerpts")
    picker.locator("summary").click()
    picker.get_by_role("checkbox",name="整理原始数据").check()
    button(picker,"加入草稿（1）").click()
    assert "已报进展 · 第1段" in draft.input_value()
    assert admin.call(base + "/tasks/" + task["id"])["task"]["version"] == prior["version"]
    handoff = before + "\n请复核未结账单"
    draft.fill(handoff)
    assert admin.call(base + "/tasks/" + task["id"])["task"]["version"] == prior["version"]
    detail.get_by_label("原因", exact=True).fill("调整后由李江继续跟进")
    fits(staff)
    button(detail, "确认申请转派").click()
    expect(detail).to_contain_text("转派申请待审批")
    lead.bring_to_front()
    lead.goto(team + "&task=" + task["id"])
    review = lead.get_by_role("dialog", name="任务详情")
    expect(review).to_contain_text("调整后由李江继续跟进")
    button(review, "同意并转派").click()
    approval = review.get_by_role("textbox", name="交接摘要")
    expect(approval).to_have_value(handoff)
    approved_note = handoff + "\n按交付标准复核"
    approval.fill(approved_note)
    choose(lead, review, "负责人", "李江")
    button(review, "确认同意并转派").click()
    expect(review).to_contain_text("同意转派给 李江")
    print("PASS owner transfer request reviewed and approved",flush=True)
    assert bob.call("/api/teamops/inbox")["items"][0]["role"] == "OWNER"
    alice.call(base + "/tasks/" + task["id"], expect=403)
    receiver = checks["workbench"](browser, origin, dist, "bob", passwords[2], 360, errors)
    receiver.set_default_timeout(45000)
    receiver.goto(team + "&task=" + task["id"])
    received = receiver.get_by_role("dialog", name="任务详情")
    start = received.get_by_role("region", name="接手要点", exact=True)
    expect(start).to_contain_text("调整后由李江继续跟进")
    source = button(start, "交接前进展 60% · v" + str(prior["version"]))
    source.focus()
    source.press("Enter")
    expect(received.locator('[data-history-version="' + str(prior["version"]) + '"]')).to_be_focused()
    button(received, "返回任务要点").click()
    expect(source).to_be_focused()
    assert start.evaluate("""el=>[el,...el.querySelectorAll('button,p,.tf-row')]
      .every(x=>x.scrollWidth<=x.clientWidth+1 && parseFloat(getComputedStyle(x).fontSize)>=14)""")
    print("PASS keyboard and mobile reception with prior progress source",flush=True)
    summary = received.locator(".confirmed-handoff")
    expect(summary).to_be_visible()
    expect(summary).to_contain_text(approved_note)
    expect(button(received, "委派 AI 成员")).to_be_visible()
    button(summary, "核对 v" + str(prior["version"])).click()
    expect(received.locator('[data-history-version="' + str(prior["version"]) + '"]')).to_be_focused()
    fits(receiver)
    # Exercise automatic refresh while the drawer is open, including a status
    # transition through BLOCKED and back to IN_PROGRESS after the return.
    path = base + "/tasks/" + task["id"]
    def advance(client, action, current, **fields):
        return client.call(path + "/actions", approved(action=action, version=current["version"], **fields))["task"]

    claimed = advance(bob, "CLAIM", bob.call(path)["task"])
    original = advance(bob, "SUBMIT", claimed, note="已核对一二月凭证", noEvidenceReason="已现场复验")
    returned = advance(admin, "RETURN", original, reason="请补三月付款记录")
    blocked = advance(bob, "BLOCK", returned, reason="等待财务共同核查")
    resumed = advance(bob, "RESUME", blocked)
    assert resumed["status"] == "IN_PROGRESS"
    revise = received.get_by_role("region", name="返修要点", exact=True)
    expect(revise).to_contain_text("请补三月付款记录")
    expect(revise).to_contain_text("重新提交")
    expect(start).to_have_count(0)
    previous = button(revise, "被退回的交付 · v" + str(original["version"]))
    previous.click()
    expect(received.locator('[data-history-version="' + str(original["version"]) + '"]')).to_be_focused()
    button(received, "返回任务要点").click()
    expect(previous).to_be_focused()
    revised = advance(bob, "SUBMIT", resumed, note="已补齐三月", noEvidenceReason="按三月原始凭证现场核查")
    lead.bring_to_front()
    recheck = review.get_by_role("region", name="复验要点", exact=True)
    expect(recheck).to_contain_text("请补三月付款记录")
    expect(button(recheck, "本次提交 · v" + str(revised["version"]))).to_be_visible()
    expect(button(recheck, "被退回的交付 · v" + str(original["version"]))).to_be_visible()
    assert admin.call(path)["task"]["version"] == revised["version"]
    accepted = advance(admin, "ACCEPT", revised)
    expect(review).to_contain_text("已验收")
    expect(recheck).to_have_count(0)
    assert accepted["status"] == "ACCEPTED"
    print("PASS version-linked transfer, return through resume, revised submission and closure", flush=True)
    receiver.context.close()
    print("PASS reviewed and edited handoff, version links, approval, revocation and mobile new-owner access", flush=True)

    staff.bring_to_front()
    staff.goto(team)
    button(staff, "切换组织").click()
    staff.get_by_role("menuitem", name="组织与成员", exact=True).click()
    button(staff, "我的忙闲与代理").click()
    availability = staff.get_by_role("dialog", name="我的忙闲与代理")
    availability.get_by_role("checkbox", name="委托他人代理验收").check()
    choose(staff, availability, "授权范围", "组织直属")
    choose(staff, availability, "代理人", "organizer")
    fits(staff)
    button(availability, "保存并授权").click()
    expect(availability).not_to_be_visible()
    assert alice.call(base + "/availability")["deputy"] == "organizer"
    assert admin.call(base + "/availability")["state"] == "AVAILABLE"
    second = admin.call(base + "/tasks", approved(title="委托验收报告", owner="bob", reviewer="alice",
                                                   dueAt=due, criteria="现场复核"))["task"]
    path = base + "/tasks/" + second["id"]
    claimed = bob.call(path + "/actions", approved(action="CLAIM", version=second["version"]))["task"]
    bob.call(path + "/actions", approved(action="SUBMIT", version=claimed["version"],
                                        note="现场确认", noEvidenceReason="现场复核"))
    lead.bring_to_front()
    lead.goto("/#/")
    button(lead.locator(".project-manager-toolbar"), "团队待办").click()
    row = lead.locator(".inbox-task").filter(has_text="委托验收报告")
    expect(row).to_contain_text("我代理验收")
    row.click()
    expect(review).to_contain_text("可代理验收或退回")
    button(review, "验收通过").click()
    with lead.expect_response(lambda r: r.url.endswith(path + "/actions")) as response:
        button(review, "确认验收通过").click()
    assert response.value.ok
    result = admin.call(path)
    assert result["task"]["status"] == "ACCEPTED" and result["task"]["reviewer"] == "alice"
    assert result["history"][0]["actor"] == "organizer"
    staff.bring_to_front()
    button(staff, "我的忙闲与代理").click()
    button(availability, "取消安排并撤销代理").click()
    expect(availability).not_to_be_visible()
    assert alice.call(base + "/availability")["state"] == "AVAILABLE"
    assert not errors, errors
    print("PASS explicit delegation, personal review, actor retained and delegation revoked", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, default=helper["DEFAULT_JAR"])
    parser.add_argument("--java", default="java")
    parser.add_argument("--dist", type=Path, default=HERE.parent / "frontend" / "dist")
    parser.add_argument("--chromium")
    args = parser.parse_args()
    if not __debug__ or not args.jar.is_file() or not (args.dist / "index.html").is_file():
        parser.error("Build the JAR and frontend first and run without -O")
    expect.set_options(timeout=45000)
    passwords = [secrets.token_urlsafe(32) for _ in range(3)]
    with tempfile.TemporaryDirectory(prefix="teamops-staffing-") as tmp:
        with helper["backend"](args.java, args.jar.resolve(), Path(tmp), passwords[0]) as port, sync_playwright() as pw:
            browser = pw.chromium.launch(executable_path=args.chromium)
            try:
                verify(browser, port, passwords, args.dist.resolve())
            finally:
                browser.close()


if __name__ == "__main__":
    main()
