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
    tenant, _ = helper["bootstrap"](port, *passwords[:2])
    base = "/api/teamops/" + tenant
    origin, errors = f"http://127.0.0.1:{port}", []
    admin = helper["Client"](port).login("organizer", passwords[0])
    alice = helper["Client"](port).login("alice", passwords[1])
    invite = admin.call("/api/auth/invitations", dict(username="bob", reset=False))
    helper["Client"](port).call("/api/auth/accept-invite", dict(token=invite["token"], password=passwords[2]))
    admin.call(base + "/members", approved(username="bob", displayName="李江", role="MEMBER",
                                           unitId="", enabled=True, version=0))
    bob = helper["Client"](port).login("bob", passwords[2])
    lead = checks["workbench"](browser, origin, dist, "organizer", passwords[0], 1280, errors)
    staff = checks["workbench"](browser, origin, dist, "alice", passwords[1], 360, errors)
    team = "/#/team?tenant=" + tenant
    due = (datetime.now(UTC) + timedelta(days=2)).isoformat()
    task = admin.call(base + "/tasks", approved(title="交接项目报告", owner="alice", reviewer="organizer",
                                                 dueAt=due, criteria="完成核对"))["task"]
    staff.goto("/#/personal?tenant=" + tenant + "&task=" + task["id"])
    detail = staff.get_by_role("dialog", name="任务详情")
    button(detail, "认领任务").click()
    button(detail, "更多操作").click()
    staff.get_by_role("menuitem", name="申请转派").click()
    detail.get_by_label("原因", exact=True).fill("调整后由李江继续跟进")
    fits(staff)
    button(detail, "确认申请转派").click()
    expect(detail).to_contain_text("转派申请待审批")
    lead.goto(team + "&task=" + task["id"])
    review = lead.get_by_role("dialog", name="任务详情")
    expect(review).to_contain_text("调整后由李江继续跟进")
    button(review, "同意并转派").click()
    choose(lead, review, "负责人", "李江")
    button(review, "确认同意并转派").click()
    expect(review).to_contain_text("同意转派给 李江")
    assert bob.call("/api/teamops/inbox")["items"][0]["role"] == "OWNER"
    alice.call(base + "/tasks/" + task["id"], expect=403)
    print("PASS mobile transfer request, manager approval, access changes and new owner inbox", flush=True)

    staff.goto(team)
    button(staff.get_by_role("navigation", name="团队工作台"), "更多").click()
    button(staff.get_by_role("navigation", name="团队工作台"), "组织").click()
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
