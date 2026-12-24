"""Verify tenant policy changes, actual MCP enforcement, safe replay and JSON downloads.

Uses a loopback Java service with disposable data and built Vue files. Requires
Python 3.11+, Playwright, JDK 21 and Chromium. No model or intranet services.
"""
import argparse
import json
from pathlib import Path
import runpy
import secrets
import tempfile
from uuid import uuid4

from playwright.sync_api import expect, sync_playwright

HERE = Path(__file__).resolve().parent
handoff = runpy.run_path(str(HERE / "verify-teamops-handoff.py"))
helper = handoff["helpers"]
button, fits = handoff["button"], handoff["fits"]


def verify(browser, port, passwords, dist):
    tenant, _ = helper["bootstrap"](port, *passwords)
    admin = helper["Client"](port).login("organizer", passwords[0])
    staff = helper["Client"](port).login("alice", passwords[1])
    endpoint = f"/api/teamops/{tenant}/governance"
    staff.call(endpoint, expect=403)
    staff.call(endpoint + "/audit", expect=403)
    errors = []
    page = handoff["workbench"](browser, f"http://127.0.0.1:{port}", dist, "organizer", passwords[0], 1280, errors)
    page.goto("/#/team?tenant=" + tenant)
    button(page.get_by_role("navigation", name="团队工作台"), "更多").click()
    button(page.get_by_role("navigation", name="团队工作台"), "组织").click()
    panel = page.locator(".governance")
    panel.locator(".disclosure").click()
    panel.get_by_label("管理能力").select_option("task.create_draft")
    panel.get_by_label("允许后续调用").uncheck()
    page.once("dialog", lambda dialog: dialog.dismiss())
    button(panel, "保存策略").click()
    row = next(row for row in admin.call(endpoint)["rows"] if row["agent"]["name"] == "task.create_draft")
    assert row["policy"]["enabled"]
    page.on("dialog", lambda dialog: dialog.accept())
    button(panel, "保存策略").click()
    expect(panel).to_contain_text("策略已保存")
    admin.headers["X-TeamOps-Tenant"] = tenant
    private = "未获允许的草稿正文"
    admin.call("/api/mcp/call", dict(name="task.create_draft", arguments=dict(title=private),
                                    idempotencyKey=str(uuid4())), expect=409)
    assert not admin.call(f"/api/teamops/{tenant}/tasks")["total"]
    button(panel, "查看调用记录").click()
    entry = panel.locator(".entry")
    expect(entry).to_have_count(1)
    expect(entry).to_contain_text("已暂停")
    entry.click()
    expect(panel.locator(".trace")).to_contain_text("策略版本 1")
    assert private not in panel.inner_text()
    assert len(admin.call(endpoint + "/audit?kind=agent")["items"]) == 1
    for width in [1280, 360]:
        page.set_viewport_size({"width": width, "height": 800})
        fits(page)
        assert panel.evaluate("el => el.scrollWidth <= el.clientWidth + 1")
    with page.expect_download() as download:
        button(panel, "导出 JSON").click()
    result = download.value.path().read_text(encoding="utf-8")
    assert private not in result
    data = json.loads(result)
    assert data["tenant"] == tenant and len(data["items"]) == 1 and data["items"][0]["outcome"] == "PAUSED"
    assert len(admin.call(endpoint + "/audit?kind=audit")["items"]) == 1
    assert not errors, errors
    print("PASS denied member, cancellation, paused real MCP write, read-only trace, scoped download, mobile layout")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, default=helper["DEFAULT_JAR"])
    parser.add_argument("--java", default="java")
    parser.add_argument("--dist", type=Path, default=HERE.parent / "frontend" / "dist")
    parser.add_argument("--chromium")
    args = parser.parse_args()
    if not __debug__ or not args.jar.is_file() or not (args.dist / "index.html").is_file():
        parser.error("Build the JAR and frontend first and run without -O")
    passwords = [secrets.token_urlsafe(32) for _ in range(2)]
    with tempfile.TemporaryDirectory(prefix="teamops-governance-") as tmp:
        with helper["backend"](args.java, args.jar.resolve(), Path(tmp), passwords[0]) as port, sync_playwright() as pw:
            browser = pw.chromium.launch(executable_path=args.chromium)
            try:
                verify(browser, port, passwords, args.dist.resolve())
            finally:
                browser.close()


if __name__ == "__main__":
    main()
