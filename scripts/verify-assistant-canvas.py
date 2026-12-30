"""Run a real personal crew, edit its result and recover versions in Chromium.

Requires an isolated loopback Worker and a pinned, tool-free model. Uses real
model results and two users against a fresh, disposable local Spring/H2 instance.
"""
import argparse
from pathlib import Path
import runpy
import secrets
import tempfile
import time
from zipfile import ZipFile

from playwright.sync_api import expect, sync_playwright

HERE = Path(__file__).resolve().parent
crew = runpy.run_path(str(HERE / "verify-agent-crew.py"))
web, helper, button = crew["web"], crew["helper"], crew["button"]


def verify(browser, port, passwords, args):
    helper["bootstrap"](port, *passwords, auth_timeout=web["test_auth_timeout"]() / 1000)
    origin, errors = f"http://127.0.0.1:{port}", []
    lead = web["workbench"](browser, origin, args.dist.resolve(), "organizer", passwords[0], 1280, errors)
    page = web["workbench"](browser, origin, args.dist.resolve(), "alice", passwords[1], 1280, errors)
    for tab in (page, lead):
        tab.set_default_timeout(40000)
    page.goto("/#/")
    goal = crew["GOAL"]
    page.get_by_label("个人工作目标", exact=True).fill(goal)
    button(page, "准备草稿").click()
    composer = page.get_by_label("向 Agent 发送消息", exact=True)
    expect(composer).to_have_value(goal)
    project, = crew["get"](page, "projects")
    upload = page.request.post(f"/api/projects/{project['id']}/files", multipart={"file": {
        "name": "counts.txt", "mimeType": "text/plain", "buffer": "报告 6 份，已完成 4 份，待完成 2 份。".encode(),
    }})
    assert upload.ok, upload.status
    file_id = upload.json()["id"]
    for _ in range(60):
        if crew["get"](page, "files/" + file_id)["parseStatus"] == "READY":
            break
        time.sleep(0.5)
    else:
        raise AssertionError("Local Worker did not finish parsing the evidence")
    crew["create_members"](page, composer, None)
    desk = crew["dialog"](page, "AI 成员协作")
    button(desk, "开始协作").click()
    expect(desk.locator(".crew-final, .crew-run .danger[role=alert]").first).to_be_visible(timeout=210000)
    failure = desk.locator(".crew-run .danger[role=alert]")
    assert not failure.count(), failure.first.inner_text()
    original = desk.locator(".crew-final").text_content()
    assert original and original.strip()
    with page.expect_response(lambda r: r.url.endswith("/api/assistant/canvases")) as opened:
        button(desk, "在画布中编辑").click()
    assert opened.value.ok, opened.value.status
    resource = opened.value.json()["resourceId"]
    route = "/api/assistant/canvases/" + resource
    assert lead.request.get(route + "/evidence").status in {400, 403, 404}
    assert lead.request.post(route + "/export",data=dict(version=1,format="docx",confirmed=True)).status in {400,403,404}
    panel = crew["dialog"](page, "成果画布")
    editor = panel.get_by_label("Markdown 原文", exact=True)
    expect(editor).to_have_value(original)
    expect(panel.get_by_role("button", name="保存文档")).to_be_disabled()
    source = "# 进展\n\n已完成 4 份，还剩 2 份。\n\n| 类别 | 份数 |\n|---|---|\n| 已完成 | 4 |\n\n" + original
    editor.fill(source)
    expect(panel.locator("table").first).to_be_visible()
    heading = panel.locator("h1", has_text="进展").first
    heading.dblclick()
    expect(heading).to_have_attribute("contenteditable", "plaintext-only")
    heading.fill("核对进展")
    heading.press("Enter")
    source = source.replace("# 进展", "# 核对进展", 1)
    expect(editor).to_have_value(source)
    button(panel, "保存文档").click()
    expect(panel).to_contain_text("第 2 版")
    print("PASS private crew result, owner checks, rendered table, inline edit and version 2", flush=True)

    page.set_viewport_size({"width": 360, "height": 840})
    editor.focus()
    editor.evaluate("el=>el.setSelectionRange(el.value.indexOf('已完成'),el.value.indexOf('。')+1)")
    with page.expect_response(lambda r: r.url.endswith(route + "/suggest"), timeout=110000) as request:
        button(panel, "改专业点").click()
    assert request.value.ok, request.value.status
    assert request.value.request.post_data_json["text"] == "已完成 4 份，还剩 2 份。"
    replacement = request.value.json()["text"]
    assert replacement
    expect(editor).to_have_value(source)
    web["fits"](page)
    assert panel.evaluate("""el => [el,...el.querySelectorAll('header,.native-toolbar,.canvas-tools,.native-body,.tools')]
        .every(x => x.scrollWidth <= x.clientWidth+1)""")
    suggestion = panel.get_by_role("region", name="AI 建议")
    expect(suggestion).to_be_visible()
    check = suggestion.get_by_role("checkbox", name="我已核对数字变化")
    if check.is_visible():
        expect(button(panel, "替换选区")).to_be_disabled()
        check.check()
        print("PASS figure changes blocked replacement until manual confirmation", flush=True)
    else:
        print("INFO this response did not trigger a figure change", flush=True)
    button(panel, "替换选区").click()
    revised = source.replace("已完成 4 份，还剩 2 份。", replacement, 1)
    expect(editor).to_have_value(revised)
    if revised == source:
        editor.fill(revised + "\n\n已复核。")
    button(panel, "保存文档").click()
    expect(panel).to_contain_text("第 3 版")
    button(panel, "原文与版本").click()
    panel.get_by_label("查看版本",exact=True).fill("2")
    button(panel,"查看").click()
    for extension in ("docx","pdf"):
        panel.get_by_label("选择导出格式").select_option(extension)
        with page.expect_download(timeout=310000) as transfer:
            button(panel,"导出第 2 版").click()
        download=transfer.value
        assert download.suggested_filename.endswith("2版."+extension)
        if extension=="docx":
            with ZipFile(download.path()) as archive:
                assert "核对进展" in archive.read("word/document.xml").decode()
        else:
            assert download.path().read_bytes().startswith(b"%PDF-")
    panel.get_by_label("查看版本",exact=True).fill("1")
    button(panel,"查看").click()
    print("PASS Word and PDF download of a selected saved version",flush=True)
    button(panel, "恢复到草稿").click()
    expect(editor).to_have_value(original)
    button(panel, "保存文档").click()
    expect(panel).to_contain_text("第 4 版")
    button(panel, "关闭画布").click()
    expect(desk.locator(".crew-final")).to_have_text(original)
    button(desk, "在画布中编辑").click()
    expect(panel).to_contain_text("第 4 版")
    previous = page.request.get(f"/api/native-documents/deliverables/{resource}?requestedVersion=2")
    assert previous.ok and previous.json()["content"] == source
    # Change the text while the suggestion is outstanding. Forward the real
    # request unchanged and ensure even undoing the edit cannot re-arm it.
    manual = original + "\n\n我已手动补充结论。"
    def edit_while_waiting(pending):
        editor.fill(manual)
        pending.continue_()

    editor.focus()
    editor.evaluate("el=>el.setSelectionRange(0,Math.min(100,el.value.length))")
    page.route("**"+route+"/suggest",edit_while_waiting,times=1)
    with page.expect_response(lambda r:r.url.endswith(route+"/suggest"),timeout=110000) as old:
        button(panel, "改专业点").click()
    assert old.value.ok and old.value.json()["text"]
    expect(suggestion).to_be_visible()
    expect(panel).to_contain_text("旧建议仅供参考")
    expect(button(panel, "替换选区")).not_to_be_visible()
    expect(editor).to_have_value(manual)
    editor.fill(original)
    expect(button(panel, "替换选区")).not_to_be_visible()
    button(panel,"收起").click()
    print("PASS a late model answer cannot overwrite changed text, even after undo",flush=True)

    editor.focus()
    editor.evaluate("el=>el.setSelectionRange(0,Math.min(100,el.value.length))")
    button(panel, "核对数据").click()
    panel.get_by_label("选择核对依据", exact=True).select_option(file_id)
    panel.get_by_label("定位词").fill("报告")
    with page.expect_response(lambda r: r.url.endswith(route + "/suggest"), timeout=110000) as checked:
        button(panel, "开始核对").click()
    assert checked.value.ok, checked.value.status
    assert checked.value.request.post_data_json["source"] == dict(id=file_id, version=1)
    assert checked.value.request.post_data_json["keyword"] == "报告"
    proof = checked.value.json()
    assert proof["text"] and "报告 6 份" in proof["evidence"]
    panel.get_by_text("实际核对的资料片段", exact=True).click()
    expect(panel.get_by_text("报告 6 份，已完成 4 份", exact=False).last).to_be_visible()
    expect(button(panel, "替换选区")).not_to_be_visible()
    expect(editor).to_have_value(original)
    print("PASS pinned source, real parser and check-only model review with visible evidence", flush=True)
    verify_reviews(page, lead, panel, editor, resource, original)
    assert not errors, errors
    print("PASS 360px, selected text only, explicit acceptance, restore without rewriting history, reopen", flush=True)


def verify_reviews(page, lead, panel, editor, resource, original):
    button(panel, "收起").click()
    editor.focus()
    editor.evaluate("el=>el.setSelectionRange(0,Math.min(10,el.value.length))")
    excerpt = original[:10]
    button(panel, "@ 评审").click()
    reviews = panel.get_by_role("region", name="画布评审")
    button(reviews, "@ 同事").click()
    reviews.get_by_label("选择评审同事").select_option("organizer")
    expect(reviews.locator("pre")).to_have_text(excerpt)
    expect(button(reviews, "发起评审")).to_be_disabled()
    reviews.get_by_role("checkbox").check()
    with page.expect_response(lambda r: r.url.endswith(resource + "/reviews") and r.request.method == "POST") as created:
        button(reviews, "发起评审").click()
    assert created.value.ok, created.value.status
    assert created.value.request.post_data_json["text"] == excerpt
    review = created.value.json()["id"]
    endpoint = "/api/assistant/canvases/reviews/" + review
    expect(reviews).to_contain_text("待评审")
    assert lead.request.get("/api/assistant/canvases/" + resource + "/reviews").status in (400,403,404)
    lead.goto("/#/")
    button(lead.locator(".project-manager-toolbar"), "团队待办").click()
    inbox = lead.get_by_role("region", name="画布评审")
    button(inbox,"画布评审 · 1 项待处理").click()
    inbox.locator(".review-entry").click()
    expect(inbox.locator("pre")).to_have_text(excerpt)
    assert resource not in lead.request.get(endpoint).text()
    inbox.get_by_label("我的评审意见").fill("请补充报告来源")
    lead.once("dialog", lambda d: d.accept())
    button(inbox, "仅回复发起人").click()
    expect(inbox).not_to_be_visible()
    assert lead.request.get(endpoint).status in (400,403,404)
    button(reviews, "返回评审列表").click()
    reviews.locator(".review-entry").filter(has_text="已反馈").click()
    expect(reviews).to_contain_text("请补充报告来源")
    button(reviews, "标为已阅").click()
    expect(reviews.locator(".review-entry")).to_contain_text("已阅")
    expect(editor).to_have_value(original)
    print("PASS exact excerpt, private inbox review, reply and acknowledge, no document access", flush=True)

    button(reviews, "@ AI 成员").click()
    reviews.get_by_label("选择 AI 评审成员").select_option(label="核对员")
    reviews.get_by_role("checkbox").check()
    button(reviews, "发起评审").click()
    expect(reviews.locator(".review-result")).to_contain_text("AI 已完成",timeout=180000)
    expect(editor).to_have_value(original)
    web["fits"](page)
    button(reviews, "追加意见到草稿").click()
    assert editor.input_value().startswith(original+"\n\n第 4 版评审意见")
    expect(button(panel, "保存文档")).to_be_enabled()
    print("PASS private AI review, visible feedback and explicit append only to the draft", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", default="java")
    parser.add_argument("--jar", type=Path, default=helper["DEFAULT_JAR"])
    parser.add_argument("--dist", type=Path, default=HERE.parent / "frontend" / "dist")
    parser.add_argument("--chromium")
    parser.add_argument("--worker-port", type=int, required=True)
    parser.add_argument("--model-port", type=int, required=True)
    args = parser.parse_args()
    if not __debug__ or not all(1024 <= value <= 65535 for value in (args.worker_port, args.model_port)):
        parser.error("Run without -O with two loopback ports in range")
    expect.set_options(timeout=40000)
    passwords = [secrets.token_urlsafe(32) for _ in range(2)]
    with tempfile.TemporaryDirectory(prefix="private-canvas-") as directory:
        work = Path(directory)
        (work / "application.properties").write_text(f"finflow.crew.model-base-url=http://127.0.0.1:{args.model_port}/v1\n")
        with helper["backend"](args.java, args.jar.resolve(), work, passwords[0], worker_port=args.worker_port) as server:
            with sync_playwright() as pw, pw.chromium.launch(executable_path=args.chromium) as browser:
                verify(browser, server, passwords, args)


if __name__ == "__main__":
    main()
