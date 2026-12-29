"""Exercise private inbox search across team assignments and a paged WeTask snapshot."""
import argparse
import json
import runpy
import secrets
import tempfile
from datetime import UTC, datetime, timedelta
from pathlib import Path

from playwright.sync_api import expect, sync_playwright

HERE = Path(__file__).resolve().parent
web = runpy.run_path(str(HERE / "verify-teamops-handoff.py"))
helper, button = web["helpers"], web["button"]
Client = helper["Client"]


def verify(port, browser, args, passwords, tenant, token):
    user = Client(port).login("alice", passwords[1])
    base = "/api/teamops/my-wetask-inbox"
    user.call(base, {})
    todo = Client(port, f"/internal/teamops/{tenant}/wetask/todos", token)
    read = todo.call("/claim", {})
    assert read["employeeId"] == "E2"
    rows = [dict(employeeId="E2", projectKey="OTHER", projectName="其他项目", externalId=f"WT-{i:02}",
                 title="月报核对" if i == 27 else "项目汇总", status="待办理", description="内部材料",
                 actions=["PROGRESS"], version=1) for i in range(28)]
    todo.call("/receipt", dict(leaseId=read["leaseId"], page=1, state="READY", verifiedEmployeeId="E2", items=rows))
    assert "WT-27" not in {item["externalId"] for item in user.call(base, {})["items"]}
    errors, requests = [], []
    page = web["workbench"](browser, f"http://127.0.0.1:{port}", args.dist.resolve(), "alice", passwords[1], 1280, errors)
    page.on("request", lambda r: requests.append(r.url))
    page.goto("/#/")
    launcher = button(page, "我的待办").first
    expect(launcher).to_have_attribute("title", "共 29 项，1 项待认领")
    launcher.click()
    drawer = page.get_by_role("dialog", name="我的待办", exact=True)
    field = drawer.get_by_label("待办关键词")
    feed = drawer.get_by_role("region", name="WeTask 待办")
    expect(drawer.locator(".inbox-task")).to_contain_text("核对月报")
    expect(feed).to_contain_text("WeTask 待办 · 28")
    for width, keyword in ((1280, "月报"), (360, "wt-27")):
        page.set_viewport_size(dict(width=width, height=840))
        field.fill(keyword)
        field.press("Enter")
        expect(feed.locator("article")).to_have_count(1)
        expect(feed).to_contain_text("WT-27")
        expect(drawer.locator(".inbox-task")).to_have_count(1 if width == 1280 else 0)
        if width == 360:
            expect(drawer).to_contain_text("没有匹配的团队任务")
        web["fits"](page)
        assert field.evaluate("e=>e.closest('form').scrollWidth<=e.closest('form').clientWidth+1")
        assert not any("wt-27" in url.lower() for url in requests)
    button(feed, "月报核对").click()
    detail = page.get_by_role("dialog", name="WeTask 工单", exact=True)
    expect(detail).to_contain_text("WT-27")
    page.keyboard.press("Escape")
    expect(detail).not_to_be_visible()
    field.fill("%")
    field.press("Enter")
    expect(feed).to_contain_text("没有匹配的其他 WeTask 待办")
    expect(drawer).to_contain_text("没有匹配的团队任务")
    button(drawer, "清除").click()
    expect(feed).to_contain_text("WeTask 待办 · 28")
    expect(drawer.locator(".inbox-task")).to_contain_text("核对月报")
    assert not errors, errors
    assert not any(url.endswith(("/actions", "/assistant")) for url in requests)
    print("PASS private search, off-page issue, literal wildcards, task and issue access, no writes, 360/1280")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", default="java")
    parser.add_argument("--jar", type=Path, default=helper["DEFAULT_JAR"])
    parser.add_argument("--dist", type=Path, default=HERE.parent / "frontend" / "dist")
    parser.add_argument("--chromium")
    args = parser.parse_args()
    if not __debug__:
        parser.error("Run without -O")
    passwords = [secrets.token_urlsafe(28) for _ in range(2)]
    with tempfile.TemporaryDirectory() as tmp:
        folder = Path(tmp)
        params = (args.java, args.jar.resolve(), folder, passwords[0])
        with helper["backend"](*params) as port:
            tenant, project = helper["bootstrap"](port, *passwords)
            admin = Client(port).login("organizer", passwords[0])
            admin.call(f"/api/teamops/{tenant}/tasks", helper["approved"](
                title="核对月报", description="团队内部数据", criteria="给出结果", priority="P2",
                projectId=project, owner="alice", reviewer="organizer",
                dueAt=(datetime.now(UTC) + timedelta(days=2)).isoformat()))
        tokens = {k: secrets.token_hex(32) for k in helper["PROVIDERS"]}
        policy = helper["write_policy"](folder, tenant, project, tokens)
        config = json.loads(policy.read_text())
        config["tenants"][tenant].update(wetaskWorkspace=True)
        policy.write_text(json.dumps(config))
        with helper["backend"](*params, policy, worker_port=1) as port:
            with sync_playwright() as pw, pw.chromium.launch(executable_path=args.chromium) as browser:
                verify(port, browser, args, passwords, tenant, tokens["wetask"])


if __name__ == "__main__":
    main()
