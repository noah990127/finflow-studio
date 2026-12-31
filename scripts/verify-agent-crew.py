"""Exercise a user's private AI members through a production build, Java, H2 and Chromium.

By default no model or Worker is called. Pass --model-url alone for an offline Worker,
or --worker-url http://127.0.0.1:17494 --model-url http://127.0.0.1:17493/v1
for real, tool-free inference with a local Worker pinned to that loopback model.
Use Python 3.11+ with Playwright, Java 21 and a built JAR and frontend.
"""
import argparse
from datetime import UTC, datetime, timedelta
from pathlib import Path
import re
import runpy
import secrets
import tempfile
from urllib.parse import urlsplit

from playwright.sync_api import expect, sync_playwright

HERE = Path(__file__).resolve().parent
personal = runpy.run_path(str(HERE / "verify-workbench-quickstart.py"))
helper, web = personal["helper"], personal["web"]
button, get, unsent = web["button"], personal["get"], personal["unsent"]
GOAL = "已核对 4 份报告，还剩 2 份。请简要总结。"
ROLES = [
    dict(name="核对员", instructions="仅用一句话列出已完成和剩余的份数。"),
    dict(name="汇报员", instructions="核对上一位的结论，输出一条不超过三十字的进度汇报。"),
]


def check_view(page, tag, shots):
    web["fits"](page)
    assert page.evaluate("""() => [...document.querySelectorAll('dialog[open], .agent-composer, .crew-stage, .crew-final')]
        .filter(el => el.clientWidth).every(el => el.scrollWidth <= el.clientWidth + 1)"""), tag
    if shots:
        page.screenshot(path=shots / (tag + ".png"), animations="disabled")


def dialog(page, title):
    return page.get_by_role("dialog", name=title, exact=True)


def settings(page, action):
    trigger = page.get_by_title("选择 Agent 运行方式", exact=True)
    if not trigger.is_visible():
        button(page, "打开 AI 助手").click()
    trigger.click()
    button(page.locator(".agent-model-dialog"), action).click()


def create_members(page, composer, shots):
    editor = dialog(page, "AI 成员")
    # An @ in an email address must stay part of the draft.
    composer.fill("请核对 member")
    composer.press("Control+End")
    page.keyboard.insert_text("@")
    expect(composer).to_have_value("请核对 member@")
    expect(editor).not_to_be_visible()
    composer.fill(GOAL)
    composer.press("End")
    composer.press("Control+End")
    composer.press("Shift+Enter")
    page.keyboard.insert_text("@")
    expect(editor).to_be_visible()
    assert get(page, "assistant/crews") == []
    button(editor, "添加 周报助手").click()
    button(editor, "编辑 周报助手").click()
    button(editor, "删除成员").click()
    button(editor, "确认删除").click()
    expect(button(editor, "添加 周报助手")).to_be_enabled()
    for member in ROLES:
        button(editor, "自定义成员").click()
        editor.get_by_label("成员名称", exact=True).fill(member["name"])
        editor.get_by_label("职责", exact=True).fill(member["instructions"])
        check_view(page, "edit-member", shots)
        button(editor, "保存并选中").click()
        expect(button(editor, "取消选择 " + member["name"])).to_be_visible()
    check_view(page, "selection", shots)
    # A single member can take a job alone. Returning to the picker can add another.
    button(editor, "取消选择 " + ROLES[1]["name"]).click()
    button(editor, "使用所选成员").click()
    desk = dialog(page, "AI 成员协作")
    order = desk.locator(".roles li")
    expect(order).to_have_count(1)
    expect(order).to_contain_text(ROLES[0]["name"])
    button(desk, "更换成员").click()
    button(editor, "选择 " + ROLES[1]["name"]).click()
    button(editor, "使用所选成员").click()
    expect(editor).not_to_be_visible()
    expect(order).to_have_count(2)
    for i, member in enumerate(ROLES):
        expect(order.nth(i)).to_contain_text(member["name"])
    entries = {item["name"]: item for item in get(page, "assistant/crews")}
    assert len(entries) == len(ROLES)
    members = []
    for member in ROLES:
        entry = entries[member["name"]]
        assert entry["roles"] == [member]
        members.append({"id": entry["id"], "version": entry["version"]})
    print("PASS @ picker, template creation and removal, two independent private AI member profiles", flush=True)
    return members


def expect_finished(desk):
    expect(desk.locator(".crew-status")).to_contain_text(re.compile("协作完成|协作失败|已停止"), timeout=180000)
    error = desk.locator(".crew-run [role=alert]")
    assert not error.count(), error.first.inner_text()
    expect(desk.locator(".crew-final")).to_be_visible()


def run_private(page, lead, args, composer, session, members, personal_project):
    root = "assistant/sessions/" + session + "/crew-runs"
    desk = dialog(page, "AI 成员协作")
    expect(desk.get_by_label("协作任务", exact=True)).to_have_value(re.compile("^" + re.escape(GOAL) + r"\s*$"))
    assert get(page, root) == []
    check_view(page, "ready", args.screenshots)
    with page.expect_response(lambda r: r.url.endswith("/" + root) and r.request.method == "POST") as sent:
        button(desk, "开始协作").click()
    response = sent.value
    body = response.request.post_data_json
    assert body["members"] == members and body["input"] == GOAL
    assert set(body) == {"members", "input", "requestId"}
    if not args.model_url:
        assert 400 <= response.status < 500
        expect(desk).to_contain_text("工作台模型暂不可用，请管理员检查工作服务")
        assert get(page, root) == []
        print("PASS unconfigured inference blocked, draft intact and no background job created", flush=True)
    else:
        assert response.ok, response.status
        run_id = response.json()["id"]
        path = root + "/" + run_id
        if not args.worker_url:
            expect(desk).to_contain_text("推理服务暂不可用", timeout=30000)
            expect(button(desk, "从失败处继续")).to_be_visible()
            failed = get(page, path)
            assert failed["status"] == "FAILED" and not failed["outputs"]
            print("PASS unavailable Worker resulted in a recoverable failure without invented outputs", flush=True)
        else:
            expect_finished(desk)
            finished = get(page, path)
            assert finished["status"] == "SUCCEEDED" and finished["completed"] == finished["total"] == 2
            assert finished["crew"]["roles"] == ROLES and finished["input"] == GOAL
            first, final = finished["outputs"]
            assert first.strip() and final.strip()
            expect(desk.locator(".crew-final")).to_contain_text(final)
            # A real model may drop the completed count. Check the warning in that case.
            for number in ("4", "2"):
                if number not in final and number.translate(str.maketrans("42", "４２")) not in final:
                    expect(desk.locator(".review")).to_contain_text(number + "份")
            stage = desk.locator("details.crew-stage").first
            expect(stage.locator("summary")).to_contain_text(ROLES[0]["name"])
            if not stage.evaluate("el => el.open"):
                stage.locator("summary").click()
            expect(stage.locator(".crew-result")).to_contain_text(first)
            check_view(page, "two-roles", args.screenshots)
            # Replaying a request with an uncertain delivery must not repeat inference.
            replay = page.request.post("/api/" + root, data=body)
            assert replay.ok and replay.json()["id"] == run_id and len(get(page, root)) == 1
            button(desk, "追加到个人草稿").click()
            expect(desk).not_to_be_visible()
            expect(composer).to_have_value(re.compile(re.escape(GOAL) + ".*" + re.escape(final), re.S))
            page.reload()
            personal["reopen_project"](page, personal_project)
            expect(composer).to_have_value(re.compile(re.escape(final)), timeout=15000)
            settings(page, "协作记录")
            desk.locator(".crew-row").first.click()
            expect(desk.locator(".crew-final")).to_contain_text(final)
            print("PASS two genuine inferences, visible individual outputs, idempotency, private append and reload", flush=True)
        denied = lead.request.get("/api/" + path)
        assert denied.status in {400, 403, 404} and GOAL not in denied.text()
        button(desk, "删除记录").click()
        button(desk, "确认删除").click()
        expect(desk).to_contain_text("还没有协作记录")
        assert not get(page, root)
        print("PASS second account denied run, owner removed history", flush=True)
    if desk.is_visible():
        page.keyboard.press("Escape")
        expect(desk).not_to_be_visible()
    if not args.worker_url:
        assert composer.input_value().strip() == GOAL
    assert not get(page, f"assistant/sessions/{session}/messages")


def team_handoff(page, admin, base, project, personal_id, prior, composer, args):
    task = admin.call(base + "/tasks", helper["approved"](
        title="核对采购计划", description="内部备注不带入", criteria="列出需补充的材料",
        priority="P1", owner="alice", unitId="", projectId=project,
        dueAt=(datetime.now(UTC) + timedelta(days=2)).isoformat()))["task"]
    page.set_viewport_size(dict(width=360, height=820))
    mobile = page.locator(".mobile-inbox")
    button(mobile, "团队待办").click()
    dialog(page, "团队待办").locator("button.inbox-task").filter(has_text=task["title"]).click()
    detail = dialog(page, "任务详情")
    button(detail, "认领任务").click()
    button(detail, "交给个人 Agent").click()
    draft = page.get_by_label("个人草稿内容", exact=True)
    expect(draft).to_be_visible()
    text = draft.input_value().strip()
    assert task["title"] in text and "内部备注不带入" not in text
    button(page, "创建个人草稿").click()
    expect(composer).to_have_value(text)
    session = unsent(page, personal_id)
    assert session != prior
    settings(page, "AI 成员")
    editor = dialog(page, "AI 成员")
    for member in ROLES:
        button(editor, "选择 " + member["name"]).click()
    check_view(page, "mobile-saved", args.screenshots)
    button(editor, "使用所选成员").click()
    desk = dialog(page, "AI 成员协作")
    expect(desk.get_by_label("协作任务", exact=True)).to_have_value(text)
    expect(button(desk, "开始协作")).to_be_enabled()
    check_view(page, "mobile-review", args.screenshots)
    root = f"assistant/sessions/{session}/crew-runs"
    assert get(page, root) == []
    before = admin.call(base + "/tasks/" + task["id"])["task"]
    if args.worker_url:
        button(desk, "开始协作").click()
        expect_finished(desk)
        summary, = get(page, root)
        finished = get(page, root + "/" + summary["id"])
        assert finished["input"] == text and finished["crew"]["roles"] == ROLES
        assert finished["completed"] == 2 and finished["status"] == "SUCCEEDED"
        check_view(page, "mobile-result", args.screenshots)
        button(desk, "追加到个人草稿").click()
        expect(composer).to_have_value(text + "\n\n" + finished["outputs"][-1])
    else:
        page.keyboard.press("Escape")
        assert not get(page, root)
    expect(desk).not_to_be_visible()
    assert unsent(page, personal_id) == session
    button(mobile, "回到团队任务").click()
    expect(detail).to_contain_text(task["title"])
    current = admin.call(base + "/tasks/" + task["id"])
    assert current["task"]["version"] == before["version"]
    assert current["task"]["status"] == "IN_PROGRESS" and current["task"]["progress"] == 0
    assert all(member["name"] not in str(current) for member in ROLES) and GOAL not in str(current)
    print("PASS 360px team handoff reused saved members and kept the team task unchanged", flush=True)


def verify(browser, port, passwords, args):
    tenant, project = helper["bootstrap"](port, *passwords)
    admin = helper["Client"](port).login("organizer", passwords[0])
    origin, errors = f"http://127.0.0.1:{port}", []
    lead = web["workbench"](browser, origin, args.dist.resolve(), "organizer", passwords[0], 1280, errors)
    page = web["workbench"](browser, origin, args.dist.resolve(), "alice", passwords[1], 1280, errors)
    writes = []
    page.on("request", lambda req: writes.append(urlsplit(req.url).path) if req.method == "POST" else None)
    page.goto("/#/")
    page.get_by_label("个人工作目标", exact=True).fill(GOAL)
    button(page, "准备草稿").click()
    composer = page.get_by_label("向 Agent 发送消息", exact=True)
    expect(composer).to_have_value(GOAL)
    personal_project, = get(page, "projects")
    session = unsent(page, personal_project["id"])
    members = create_members(page, composer, args.screenshots)
    assert get(lead, "assistant/crews") == []
    assert lead.request.get(f"/api/assistant/sessions/{session}/crew-runs").status in {400, 403, 404}
    run_private(page, lead, args, composer, session, members, personal_project)
    team_handoff(page, admin, "/api/teamops/" + tenant, project, personal_project["id"], session, composer, args)
    assert not any(path.endswith("/messages") for path in writes)
    assert len([path for path in writes if path.endswith("/crew-runs")]) == (2 if args.worker_url else 1)
    assert not errors, errors


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", default="java")
    parser.add_argument("--jar", type=Path, default=helper["DEFAULT_JAR"])
    parser.add_argument("--dist", type=Path, default=HERE.parent / "frontend" / "dist")
    parser.add_argument("--chromium")
    parser.add_argument("--worker-url", help="Optional local Worker base URL, http://127.0.0.1:port")
    parser.add_argument("--model-url", help="Pin local model, defaults to http://127.0.0.1:17493/v1 with --worker-url")
    parser.add_argument("--screenshots", type=Path)
    args = parser.parse_args()
    if not __debug__ or not args.jar.is_file() or not (args.dist / "index.html").is_file():
        parser.error("Build the backend and frontend first and run without -O")
    if args.worker_url and not args.model_url:
        args.model_url = "http://127.0.0.1:17493/v1"
    for url, path in ((args.worker_url, ""), (args.model_url, "/v1")):
        if url and (not re.fullmatch("http://127[.]0[.]0[.]1:[1-9][0-9]{0,4}" + path, url)
                    or int(url.split(":")[2].split("/")[0]) > 65535):
            parser.error("Use an explicit 127.0.0.1 loopback HTTP endpoint and port")
    if args.screenshots:
        args.screenshots.mkdir(parents=True, exist_ok=True)
    expect.set_options(timeout=15000)
    passwords = [secrets.token_urlsafe(32) for _ in range(2)]
    with tempfile.TemporaryDirectory(prefix="agent-crew-") as tmp:
        work = Path(tmp)
        if args.model_url:
            (work / "application.properties").write_text("finflow.crew.model-base-url=" + args.model_url + "\n")
        port = urlsplit(args.worker_url).port if args.worker_url else 1
        with helper["backend"](args.java, args.jar.resolve(), work, passwords[0], worker_port=port) as server, sync_playwright() as pw:
            with pw.chromium.launch(executable_path=args.chromium) as browser:
                try:
                    verify(browser, server, passwords, args)
                except Exception:
                    if args.screenshots:
                        for ctx in browser.contexts:
                            for tab in ctx.pages:
                                if tab.url != "about:blank":
                                    tab.screenshot(path=args.screenshots / "failure.png", timeout=3000)
                    raise


if __name__ == "__main__":
    main()
