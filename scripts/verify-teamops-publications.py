"""Verify a member's digest, independent review and recipient access on real local services.

Requires the packaged backend, production UI, Java 21, Python 3.11+ and Playwright Chromium.
Creates disposable local accounts and H2 data. No enterprise connectors or model credentials.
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
button, fits, workbench = checks["button"], checks["fits"], checks["workbench"]
approved = helper["approved"]


def verify(browser, port, passwords, dist):
    tenant, project = helper["bootstrap"](port, passwords[0], passwords[1])
    base = "/api/teamops/" + tenant
    origin, errors = f"http://127.0.0.1:{port}", []
    admin = helper["Client"](port).login("organizer", passwords[0])
    invitation = admin.call("/api/auth/invitations", dict(username="reader", reset=False))
    helper["Client"](port).call("/api/auth/accept-invite", dict(token=invitation["token"], password=passwords[2]))
    admin.call(base + "/members", approved(username="reader", displayName="何青", role="MEMBER", unitId="",
                                           enabled=True, version=0))
    admin.call(base + "/projects", approved(id=project, name="验收项目", owner="organizer",
                                             memberIds=["alice", "reader"], version=1))
    title = "核对预算异常，确认月度结转中的调整金额和长期挂账原因并提交复核说明"
    task = admin.call(base + "/tasks", approved(title=title, owner="alice", reviewer="organizer", criteria="出具明细",
                                                  projectId=project, collaborators=["reader"],
                                                  dueAt=(datetime.now(UTC) + timedelta(days=1)).isoformat()))["task"]

    def enter(index, username, width):
        page = workbench(browser, origin, dist, username, passwords[index], width, errors)
        page.goto("/#/team?tenant=" + tenant)
        expect(page.locator("button.shortcut")).to_be_visible(timeout=30000)
        return page, page.locator(".publication:visible")

    author, draft = enter(1, "alice", 360)
    author.get_by_label("查询团队进展", exact=True).fill("搜索团队资料：预算")
    button(author, "查询").click()
    item = draft.get_by_role("checkbox", name="引用" + title)
    expect(item).to_be_visible(timeout=20000)
    expect(draft.locator("h3").first).to_have_css("font-size", "16px")
    expect(draft.locator("label").first).to_have_css("font-size", "14px")
    expect(button(draft, "汇总")).to_have_css("font-size", "14px")
    item.focus()
    author.keyboard.press("Tab")
    source = draft.get_by_role("link", name="查看来源 " + title)
    expect(source).to_be_focused()
    assert task["id"] in source.get_attribute("href")
    item.check()
    fits(author)
    button(draft, "核对并送审").click()
    draft.get_by_text("选择站内收件人，最多 20 人", exact=True).click()
    draft.get_by_role("combobox", name="收件人", exact=True).fill("何青")
    author.get_by_role("option").filter(has_text="何青").click()
    draft.get_by_text(title, exact=True).click()
    fits(author)
    button(draft, "提交审核").click()
    message = author.locator(".el-message-box:visible")
    expect(message).to_contain_text("何青")
    button(message, "取消").click()
    assert admin.call(base + "/publications/counts")["pending"] == 0
    button(draft, "提交审核").click()
    with author.expect_response(lambda r: r.url.endswith("/publications") and r.request.method == "POST") as saved:
        button(message, "确认提交审核").click()
    assert saved.value.ok, saved.value.status
    report_id = saved.value.json()["id"]
    address = base + "/publications/" + report_id
    reader_api = helper["Client"](port).login("reader", passwords[2])
    assert reader_api.call(base + "/publications/counts")["unread"] == 0
    reader_api.call(address, expect=403)
    print("PASS mobile, scoped source link, cancellation and independent review boundary", flush=True)

    manager, review = enter(0, "organizer", 1260)
    expect(manager.locator("button.shortcut")).to_contain_text("待审")
    manager.locator("button.shortcut").click()
    review.locator("button.entry").first.click()
    expect(review).to_contain_text(title)
    fits(manager)
    button(review, "核准并发布").click()
    with manager.expect_response(lambda r: r.url.endswith(address) and r.request.method == "POST") as released:
        button(manager.locator(".el-message-box:visible"), "确认核准并发布").click()
    assert released.value.ok, released.value.status
    reader, inbox = enter(2, "reader", 360)
    expect(reader.locator("button.shortcut")).to_contain_text("未读")
    reader.locator("button.shortcut").click()
    with reader.expect_response(lambda r: r.url.endswith(address) and r.request.method == "POST") as read:
        inbox.locator("button.entry").first.click()
    assert read.value.ok, read.value.status
    expect(inbox).to_contain_text(title)
    fits(reader)
    assert reader_api.call(address)["readers"] == []
    assert reader_api.call(base + "/publications/counts")["unread"] == 0
    print("PASS authorized publication, third recipient read and minimized audience", flush=True)
    draft.locator("button.entry").first.click()
    button(draft, "撤回").click()
    with author.expect_response(lambda r: r.url.endswith(address) and r.request.method == "POST") as removed:
        button(message, "确认撤回").click()
    assert removed.value.ok, removed.value.status
    reader_api.call(address, expect=403)
    expect(inbox).not_to_contain_text(title, timeout=20000)
    assert not errors, errors
    print("PASS withdrawal blocked previous URL and removed open recipient view", flush=True)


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
    with tempfile.TemporaryDirectory(prefix="teamops-publications-") as tmp:
        with helper["backend"](args.java, args.jar.resolve(), Path(tmp), passwords[0]) as port, sync_playwright() as pw:
            browser = pw.chromium.launch(executable_path=args.chromium)
            try:
                verify(browser, port, passwords, args.dist.resolve())
            finally:
                browser.close()


if __name__ == "__main__":
    main()
