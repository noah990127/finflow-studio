"""End-to-end team conversation test with a real, explicitly approved model and an isolated workspace."""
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
button = web["button"]


def verify(port, browser, args, passwords):
    tenant, project = helper["bootstrap"](port, *passwords)
    base = "/api/teamops/" + tenant
    user = helper["Client"](port).login("organizer", passwords[0])
    item = user.call(base + "/tasks", helper["approved"](
        title="核对销售数据", description="汇总风险", criteria="给出报告", priority="P2",
        projectId=project, owner="alice", reviewer="organizer",
        dueAt=(datetime.now(UTC) + timedelta(days=2)).isoformat()))["task"]
    errors, posts = [], []
    page = web["workbench"](browser, f"http://127.0.0.1:{port}", args.dist.resolve(),
                            "organizer", passwords[0], 1280, errors)
    page.on("request", lambda r: posts.append(r.post_data_json) if
            r.method == "POST" and r.url.endswith(base + "/assistant") else None)
    page.goto("/#/team?tenant=" + tenant)
    prompt = page.get_by_label("查询团队进展", exact=True)
    area = page.get_by_role("region", name="团队 Agent 对话")
    first = "查一下当前还没完成的任务，给我一份简短的建议。"
    prompt.fill(first)
    prompt.press("Enter")
    allow = button(area, "允许并继续")
    expect(allow).to_be_visible()
    assert posts == []
    area.get_by_label("记住我的选择").uncheck()
    allow.click()
    expect(area.get_by_role("status")).to_be_visible()
    expect(area.locator("article")).to_have_count(1, timeout=400000)
    assert posts[0]["consent"] and not posts[0]["history"]
    details = area.locator("details").first
    expect(details).to_be_visible()
    details.locator("summary").focus()
    page.keyboard.press("Enter")
    expect(details).to_contain_text(item["title"])
    expect(area.locator(".reply")).not_to_contain_text("未能完成综合分析")
    expect(area.locator(".reply :is(a,img,iframe,form,button,script)")).to_have_count(0)
    expect(button(area,"复制回答")).to_be_visible()
    for width in (1280, 360):
        page.set_viewport_size({"width": width, "height": 840})
        web["fits"](page)
        assert area.evaluate("e => e.scrollWidth <= e.clientWidth + 1")
        assert area.locator(".reply").evaluate("e => parseFloat(getComputedStyle(e).fontSize) >= 14")
        if args.screenshots:
            area.screenshot(path=args.screenshots / f"agent-{width}.png")
    print("PASS real tool evidence and desktop/mobile layout", flush=True)
    button(area, "转为任务草稿").click()
    form = page.get_by_role("dialog", name="安排任务")
    expect(form).to_be_visible()
    expect(form.get_by_text("验收标准", exact=True)).to_be_visible()
    web["fits"](page)
    page.keyboard.press("Escape")
    expect(form).not_to_be_visible()
    assert user.call(base + "/tasks")["total"] == 1
    print("PASS review before any task write", flush=True)
    prompt.fill("把上面的建议写成一句简短的提醒，只写草稿，不要发送。")
    prompt.press("Enter")
    expect(area.locator("article")).to_have_count(2, timeout=400000)
    assert posts[1]["history"][0]["question"] == first
    assert item["id"] not in str(posts[1]["history"])
    expect(area.locator(".reply").last).not_to_contain_text("未能完成综合分析")
    if args.screenshots:
        area.screenshot(path=args.screenshots / "follow-up.png")
    button(area, "新对话").click()
    expect(area).to_have_count(0)
    prompt.fill("帮我写一段团队新年寄语")
    prompt.press("Enter")
    expect(allow).to_be_visible()
    assert len(posts) == 2
    allow.click()
    expect(area.locator("article")).to_have_count(1, timeout=400000)
    assert not posts[2]["history"]
    clarification = area.get_by_text("在上方继续补充即可", exact=True)
    if clarification.count():
        prompt.fill("直接写一段给全体项目组同事的新年寄语，感谢大家去年的努力，祝大家新年快乐。请给出完整正文。")
        prompt.press("Enter")
        expect(area.locator("article")).to_have_count(2, timeout=400000)
        assert posts[-1]["history"][0]["question"] == "帮我写一段团队新年寄语"
    expect(area.locator("article").last.locator(".reply")).to_contain_text("新年")
    expect(area.locator("article").last.get_by_text("在上方继续补充即可", exact=True)).to_have_count(0)
    if args.screenshots:
        area.screenshot(path=args.screenshots / "writing.png")
    if args.require_tool_call:
        # No task filter or references from prior messages. This requires a real MCP lookup.
        import json
        from http.client import HTTPConnection
        from contextlib import closing
        with closing(HTTPConnection("127.0.0.1", port, timeout=630)) as conn:
            request = dict(question="请用任务检索工具读取当前未完成的工作，回复工作标题。", history=[], consent=True,
                           permissionRevision=posts[-1]["permissionRevision"])
            conn.request("POST", base + "/assistant", json.dumps(request), user.headers)
            res = conn.getresponse()
            assert res.status == 200
            event = None
            for line in res:
                event = json.loads(line)
            assert event and event["type"] == "answer"
            assert any(s["id"] == item["id"] for e in event["evidence"] for s in e["sources"]), "Missing real tool receipt"
            assert item["title"] in event["text"], "Answer must use the retrieved record"
        print("PASS native MCP lookup without task prefetch", flush=True)
    rows = user.call(base + "/tasks")
    assert rows["total"] == 1 and rows["items"][0]["version"] == item["version"]
    print("PASS contextual writing, clear, general conversation, human draft review without task writes", flush=True)
    if args.require_task_proposal:
        employee = web["workbench"](browser, f"http://127.0.0.1:{port}", args.dist.resolve(),
                                    "alice", passwords[1], 1280, errors)
        employee.goto("/#/team?tenant=" + tenant)
        composer = employee.get_by_label("查询团队进展", exact=True)
        chat = employee.get_by_role("region", name="团队 Agent 对话")
        composer.fill("我手头有哪些还没有认领的任务？请带上任务编号和标题。")
        composer.press("Enter")
        button(chat, "允许并继续").click()
        expect(chat.locator("article")).to_have_count(1, timeout=650000)
        expect(chat.locator("details")).to_contain_text(item["title"])
        composer.fill("第一项我来做，帮我认领一下。")
        composer.press("Enter")
        card = chat.locator(".proposal")
        expect(card).to_have_count(1, timeout=650000)
        expect(card).to_contain_text(item["title"])
        expect(button(card, "确认认领任务")).to_be_enabled()
        path = base + "/tasks/" + item["id"]
        assert user.call(path)["task"]["version"] == item["version"]
        button(card, "确认认领任务").click()
        expect(card).to_contain_text("已提交")
        assert user.call(path)["task"]["status"] == "IN_PROGRESS"
        print("PASS model-selected action after a natural follow-up and explicit confirmation", flush=True)
    assert not errors, errors


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", default="java")
    parser.add_argument("--jar", type=Path, default=helper["DEFAULT_JAR"])
    parser.add_argument("--dist", type=Path, default=HERE.parent / "frontend" / "dist")
    parser.add_argument("--chromium")
    parser.add_argument("--screenshots", type=Path)
    parser.add_argument("--model-worker-port", required=True, type=int)
    parser.add_argument("--require-tool-call", action="store_true",
                        help="Additionally require a genuine model-selected MCP lookup without prefetch")
    parser.add_argument("--require-task-proposal", action="store_true",
                        help="Require a real model to turn a follow-up into a verifiable claim on the isolated task")
    args = parser.parse_args()
    if not __debug__:
        parser.error("Run without -O")
    if args.screenshots:
        args.screenshots.mkdir(parents=True, exist_ok=True)
    passwords = [secrets.token_urlsafe(28) for _ in range(2)]
    with tempfile.TemporaryDirectory() as tmp, helper["backend"](
            args.java, args.jar.resolve(), Path(tmp), passwords[0],
            worker_port=args.model_worker_port, agent_gateway=True) as port:
        with sync_playwright() as pw, pw.chromium.launch(executable_path=args.chromium) as browser:
            verify(port, browser, args, passwords)


if __name__ == "__main__":
    main()
