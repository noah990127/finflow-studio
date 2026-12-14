"""Check repeat-meeting suggestions and reversible links in the real UI on an isolated local service.

Requires a packaged Java backend, the built frontend, Python 3.11+ and Playwright Chromium.
"""
import argparse
from datetime import UTC, datetime, timedelta
from pathlib import Path
import runpy
import secrets
import tempfile
from uuid import uuid4

from playwright.sync_api import expect, sync_playwright

HERE = Path(__file__).resolve().parent
web = runpy.run_path(str(HERE / "verify-teamops-handoff.py"))
helper = web["helpers"]
button, fits, approved = web["button"], web["fits"], helper["approved"]


def verify(browser, dist, port, passwords):
    tenant, project = helper["bootstrap"](port, *passwords)
    base = "/api/teamops/" + tenant
    admin = helper["Client"](port).login("organizer", passwords[0])
    member = helper["Client"](port).login("alice", passwords[1])
    due = (datetime.now(UTC) + timedelta(days=8)).isoformat()
    topic = "客户登录问题" + "在不同终端和系统版本下的复现条件" * 3
    original = admin.call(base + "/tasks", approved(title="请陈静周五跟进" + topic, projectId=project, unitId="",
                          owner="alice", dueAt=due, reviewer="organizer", criteria="复现并提供回归记录"))["task"]
    draft = admin.call(base + "/meetings", dict(title="周会复盘", requestId=str(uuid4()), timeZone="Asia/Shanghai",
                       participants=["alice"], projectId=project, unitId="", text="请陈静下周一继续推进" + topic))
    assert not member.call(base + "/meetings")["items"]
    segment = draft["items"][0]["segmentId"]
    assert draft["matches"][segment][0]["id"] == original["id"]
    errors = []
    lead = web["workbench"](browser, f"http://127.0.0.1:{port}", dist, "organizer", passwords[0], 1280, errors)
    lead.goto("/#/team?tenant=" + tenant)
    button(lead.get_by_role("navigation", name="团队工作台"), "会议").click()
    record = lead.locator(".meeting-content")
    expect(record).to_contain_text("可能已有任务", timeout=30000)
    expect(record.locator(".match")).to_contain_text(original["title"])
    expect(button(record, "关联原任务")).to_have_count(0)
    fits(lead)
    button(record, "确认并发布").click()
    button(lead.locator(".el-message-box"), "确认发布").click()
    expect(button(record, "关联原任务")).to_be_visible()
    assert not member.call(base + "/meetings/" + draft["id"])["matches"]
    for width in (1280, 360):
        lead.set_viewport_size({"width": width, "height": 820})
        fits(lead)
        assert record.locator("h3").first.evaluate("el => getComputedStyle(el).fontSize") == "16px"
        assert record.locator(".match").evaluate("el => el.scrollWidth <= el.clientWidth + 1")
        link = button(record, "关联原任务")
        assert link.evaluate("el => getComputedStyle(el).fontSize") == "14px"
        link.focus()
        link.press("Enter")
        expect(button(record, "查看任务")).to_have_count(1)
        assert admin.call(base + "/tasks")["total"] == 1
        assert admin.call(base + "/meetings/" + draft["id"])["linkedTasks"][segment] == original["id"]
        assert not member.call(base + "/meetings/" + draft["id"])["linkedTasks"]
        button(record, "取消关联").click()
        expect(link).to_be_visible()
        assert admin.call(base + "/tasks/" + original["id"])["task"]["version"] == original["version"]
        fits(lead)
    assert not errors, errors
    print("PASS 1280px and 360px long task titles, keyboard linking, unlinking, attendee isolation and stable original task")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", default="java")
    parser.add_argument("--jar", type=Path, default=helper["DEFAULT_JAR"])
    parser.add_argument("--dist", type=Path, default=HERE.parent / "frontend" / "dist")
    parser.add_argument("--chromium")
    args = parser.parse_args()
    if not __debug__ or not args.jar.is_file() or not (args.dist / "index.html").is_file():
        parser.error("Build the backend and frontend and run without -O")
    passwords = [secrets.token_urlsafe(32) for _ in range(2)]
    with tempfile.TemporaryDirectory(prefix="teamops-meeting-review-") as tmp:
        with helper["backend"](args.java, args.jar.resolve(), Path(tmp), passwords[0]) as port:
            with sync_playwright() as pw:
                browser = pw.chromium.launch(executable_path=args.chromium)
                try:
                    verify(browser, args.dist.resolve(), port, passwords)
                finally:
                    browser.close()


if __name__ == "__main__":
    main()
