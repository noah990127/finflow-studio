"""Verify real personal and team AI tool runs against a local Worker and its loopback model.

Build the Java JAR and frontend first. Supply a local Worker that supports document
parsing, DOCX creation and fixed-model streaming. The script bootstraps its own
database, accounts and browser sessions. No browser API calls are stubbed.
"""
import argparse
from contextlib import suppress
from datetime import UTC, datetime, timedelta
from hashlib import sha256
from io import BytesIO
from pathlib import Path
import re
import runpy
import secrets
import tempfile
import time
from urllib.parse import urlsplit
from xml.etree import ElementTree
from zipfile import ZipFile

from playwright.sync_api import expect, sync_playwright

HERE = Path(__file__).resolve().parent
crew = runpy.run_path(str(HERE / "verify-agent-crew.py"))
helper, web = crew["helper"], crew["web"]
button, get, dialog = crew["button"], crew["get"], crew["dialog"]
MEMBER = "核对助理"
DUTY = "用简洁中文列出核对结论和需要确认的事项，只写有依据的信息。"
RECONCILE = "直接输出一句“资料 2 合计 ... 减资料 1 合计 ...，差额 ...”。从同名列核对结果中复制结论。无需再计算或调用工具。"
COMPARISON = "请按以下格式用一句话报告核对结果，直接引用同名列核对结果，不需要再计算。格式为「资料 1 合计…，资料 2 合计…，差额…。」"
FILE = "private-amounts.csv"
GOAL = "依据个人文件的统计结果，报告采购金额。"
PRIVATE = "LOCAL-ONLY-" + secrets.token_hex(6)


def denied(response):
    assert response.status in (400, 403, 404), (urlsplit(response.url).path, response.status)
    assert all(secret.encode() not in response.body() for secret in (PRIVATE, GOAL, DUTY, RECONCILE))


def download(page, link):
    with page.expect_download() as event:
        link.click()
    result = event.value
    assert result.suggested_filename.lower().endswith(".docx"), result.suggested_filename
    data = result.path().read_bytes()
    with ZipFile(BytesIO(data)) as doc:
        assert doc.testzip() is None and "[Content_Types].xml" in doc.namelist()
        root = ElementTree.fromstring(doc.read("word/document.xml"))
        assert "".join(root.itertext()).strip(), "empty Word document"
    return data


def authorize_counts(page, desk, args, tag):
    if not args.check_project_tools:
        return
    summary = desk.locator(".project-tool summary")
    summary.focus()
    summary.press("Enter")
    choice = desk.get_by_label("授权项目统计", exact=True)
    expect(choice).to_have_value("")
    expect(desk.locator(".project-tool")).to_contain_text("验收项目")
    choice.focus()
    assert choice.evaluate("e => document.activeElement === e && parseFloat(getComputedStyle(e).fontSize) >= 14")
    choice.select_option("project.get_objective_risks" if tag == "personal" else "team.get_overview")
    expect(summary).to_contain_text("量化目标" if tag == "personal" else "交付与风险")
    expect(desk.get_by_label("自动提交验收", exact=True)).not_to_be_visible()
    crew["check_view"](page, tag + "-counts", args.screenshots)
    if tag == "SUBMIT":
        choice.select_option("")
        expect(desk.get_by_label("自动提交验收", exact=True)).not_to_be_checked()


def quotes_difference(text, value):
    # 1.25 must not match the bill's 51.25, or the opposite sign.
    return re.search(r"(?<![\d.−-])" + re.escape(value) + r"(?!\d)", text) is not None


def add_tables(page, lead, project, session):
    rows = []
    for name, value in (("estimate.csv", "50.00"), ("settled.csv", "51.25")):
        body = ("category,amount\nservices," + value + "\n").encode()
        result = page.request.post(f"/api/projects/{project}/files",
                                   multipart={"file": dict(name=name, mimeType="text/csv", buffer=body)})
        assert result.status == 202, result.status
        file = result.json()
        rows.append(file["id"])
        denied(lead.request.get(f"/api/files/{file['id']}/download"))
    deadline = time.monotonic() + 60
    while time.monotonic() < deadline:
        choices = page.request.get(f"/api/assistant/sessions/{session}/crew-runs/sources").json()
        if all(any(item["id"] == row for item in choices) for row in rows):
            return
        time.sleep(0.5)
    raise AssertionError("Second and third CSV failed to parse")


def choose_pair(desk, primary, secondary):
    desk.get_by_label("选择授权资料", exact=True).select_option(label=primary + " · 第 1 版")
    extra = desk.get_by_label("添加对照资料", exact=True)
    extra.select_option(label=secondary + " · 第 1 版")
    rows = desk.get_by_label("本次授权资料", exact=True).get_by_role("listitem")
    expect(rows).to_have_count(2)
    expect(rows.nth(0)).to_contain_text(primary)
    expect(rows.nth(1)).to_contain_text(secondary)
    expect(desk.get_by_label("自动提交验收", exact=True)).not_to_be_visible()
    button(desk, "移除资料 2").click()
    expect(rows).to_have_count(1)
    extra.select_option(label=secondary + " · 第 1 版")
    expect(rows).to_have_count(2)


def start_and_check(page, lead, args, tag):
    desk = dialog(page, "AI 成员协作")
    crew["check_view"](page, tag + "-ready", args.screenshots)
    with page.expect_response(lambda r: r.url.endswith("/crew-runs") and r.request.method == "POST") as sent:
        button(desk, "开始协作").click()
    response = sent.value
    assert response.ok, (tag, response.status, response.text()[:300])
    path = urlsplit(response.url).path
    command = response.request.post_data_json
    run_id = response.json()["id"]
    route = path + "/" + run_id
    denied(lead.request.get(route))
    if args.check_project_tools:
        denied(lead.request.get(path + "/project-tools"))
    denied(lead.request.post(route + "/submit", data={"confirmed": True}))
    try:
        crew["expect_finished"](desk)
    except Exception as error:
        run = page.request.get(route).json()
        raise AssertionError((tag, run["status"], run.get("error"),
                              (run.get("work") or {}).get("phase"))) from error
    result = page.request.get(route).json()
    assert result["status"] == "SUCCEEDED" and result["completed"] == result["total"] == 1
    assert result["outputs"][0].strip() and result["crew"]["roles"][0]["name"] == MEMBER
    work = result["work"]
    assert work["log"] and work["phase"] and work["output"]["version"] >= 1
    if args.check_project_tools and tag != "SUBMIT":
        receipt = work["receipt"]
        assert receipt["projectName"] == "验收项目" and receipt["traceId"]
        assert work["report"]["access"] == "MEMBER"
        assert ("待填报 0 项" if tag == "personal" else "可见正式任务 1 项") in receipt["summary"]
        assert all(value not in receipt["summary"] for value in ("验收项目", "alice", "复核验收清单", PRIVATE))
        desk.locator("details summary").filter(has_text="核对项目统计").click()
        expect(desk).to_contain_text(receipt["traceId"])
        crew["check_view"](page, tag + "-receipt", args.screenshots)
        print("PASS " + tag + " explicit project tool, aggregate-only result and private receipt", flush=True)
    else:
        assert not work.get("report") and not work.get("receipt")
    if args.check_multiple_sources and tag != "SUBMIT":
        batch = work["batch"]
        assert command["work"]["sources"] == batch["sources"] and not command["work"].get("source")
        assert len(batch["inputs"]) == len(batch["sources"]) == 2
        assert all(item["version"] == 1 and item["checksum"].startswith("sha256:") for item in batch["inputs"])
        difference = "7.25" if tag == "personal" else "1.25"
        assert "差额 " + difference in batch["comparison"]
        assert quotes_difference(result["outputs"][-1], difference), "AI answer omitted or changed the exact difference"
        expect(desk.locator(".crew-material")).to_have_count(2)
        desk.locator(".crew-compare summary").click()
        expect(desk.locator(".crew-compare")).to_contain_text("差额 " + difference)
        desk.locator(".crew-material summary").first.click()
        expect(desk.locator(".crew-material").first).to_contain_text(batch["inputs"][0]["checksum"])
        crew["check_view"](page, tag + "-sources", args.screenshots)
        print("PASS " + tag + " versioned multi-source reconciliation and scoped input receipts", flush=True)
    else:
        assert not work.get("batch")
    output = work["output"]
    artifact = route + "/artifact"
    link = desk.get_by_role("link", name="下载 Word", exact=True)
    expect(link).to_be_visible()
    data = download(page, link)
    assert "sha256:" + sha256(data).hexdigest() == output["checksum"]
    original = "/api/deliverables/" + output["resourceId"] + "/download?version=" + str(output["version"])
    assert page.request.get(original).body() == data
    assert page.request.get(artifact).body() == data
    denied(lead.request.get(original))
    denied(lead.request.get(artifact))
    # Retry the original command after a lost browser response. No second file or task update.
    replay = page.request.post(path, data=command)
    assert replay.ok and replay.json()["id"] == run_id and len(page.request.get(path).json()) == 1
    crew["check_view"](page, tag + "-finished", args.screenshots)
    return route, command["work"], work, data


def personal_work(page, lead, args):
    page.goto("/#/")
    starter = page.locator(".project-shell.is-landing")
    starter.get_by_label("个人工作目标", exact=True).fill(GOAL)
    with page.expect_file_chooser() as picker:
        button(starter, "先添加资料").click()
    with page.expect_response(lambda r: r.request.method == "POST" and r.url.endswith("/files")) as sent:
        picker.value.set_files(dict(name=FILE, mimeType="text/csv",
                                    buffer=("category,amount\n" + PRIVATE + ",32.25\nservices,10.50\n").encode()))
    assert sent.value.status == 202
    source = sent.value.json()
    ref = {"id": source["id"], "version": source["currentVersion"]}
    expect(page.locator(".personal-start .materials button").filter(has_text=FILE)).to_contain_text(
        "加入草稿", timeout=60000)
    button(page, "继续草稿").click()
    composer = page.get_by_label("向 Agent 发送消息", exact=True)
    expect(composer).to_have_value(GOAL)
    session = crew["unsent"](page, source["projectId"])
    if args.check_multiple_sources:
        add_tables(page, lead, source["projectId"], session)
    composer.press("Control+End")
    composer.press("Shift+Enter")
    page.keyboard.insert_text("@")
    picker = dialog(page, "AI 成员")
    button(picker, "自定义成员").click()
    picker.get_by_label("成员名称", exact=True).fill(MEMBER)
    picker.get_by_label("职责", exact=True).fill(RECONCILE if args.check_multiple_sources else DUTY)
    button(picker, "保存并选中").click()
    button(picker, "使用所选成员").click()
    desk = dialog(page, "AI 成员协作")
    tools = desk.get_by_label("用工具完成", exact=True)
    expect(tools).not_to_be_checked()
    tools.check()
    select = desk.get_by_label("选择授权资料", exact=True)
    expect(select.locator("option:checked")).to_have_text("仅用任务文字")
    if args.check_multiple_sources:
        choose_pair(desk, FILE, "estimate.csv")
        desk.get_by_label("协作任务", exact=True).fill(COMPARISON)
    else:
        select.select_option(label=f"{FILE} · 第 {ref['version']} 版")
    authorize_counts(page, desk, args, "personal")
    route, command, work, _ = start_and_check(page, lead, args, "personal")
    assert route.startswith(f"/api/assistant/sessions/{session}/crew-runs/")
    assert not command.get("target") and not work["submitted"]
    if args.check_multiple_sources:
        assert command["sources"][0] == ref and "合计 42.75" in work["batch"]["inputs"][0]["text"]
    else:
        assert command["source"] == ref and "合计 42.75" in work["sourceText"]
    assert PRIVATE in page.request.get(f"/api/files/{source['id']}/download").text()
    assert work["output"]["projectId"] == source["projectId"]
    denied(lead.request.get(f"/api/assistant/sessions/{session}/crew-runs/sources"))
    denied(lead.request.get(f"/api/files/{source['id']}/download"))
    expect(button(desk, "提交验收")).not_to_be_visible()
    button(desk, "关闭协作").click()
    assert composer.input_value().strip() == GOAL and crew["unsent"](page, source["projectId"]) == session
    print("PASS selected private CSV, exact sum 42.75, versioned Word output and cross-account isolation", flush=True)
    return source


def team_work(page, lead, admin, peer, tenant, project, source, mode, args):
    base = "/api/teamops/" + tenant
    title = "复核验收清单 " + mode
    comparison = args.check_multiple_sources and mode == "REVIEW"
    description = "复核预算与实收明细的金额差异。" if comparison else "项目共三份报告，已核对两份，另一份待确认。"
    criteria = "引用两张表的合计与差额，并注明资料编号。" if comparison else "概述已核对的报告和待确认项"
    task = admin.call(base + "/tasks", helper["approved"](
        title=title, description=description, criteria=criteria, priority="P1", owner="alice", unitId="", projectId=project,
        dueAt=(datetime.now(UTC) + timedelta(days=2)).isoformat()))["task"]
    assert task["status"] == "PENDING_CLAIM"
    task_path = base + "/tasks/" + task["id"]
    link = "/#/team?tenant=" + tenant + "&task=" + task["id"]
    lead.goto(link)
    review = dialog(lead, "任务详情")
    expect(review).to_contain_text(title)
    expect(button(review, "委派 AI 成员")).not_to_be_visible()
    if mode == "REVIEW":
        page.set_viewport_size(dict(width=360, height=820))
        button(page.locator(".mobile-inbox"), "团队待办").click()
        dialog(page, "团队待办").locator("button.inbox-task").filter(has_text=title).click()
    else:
        page.set_viewport_size(dict(width=1280, height=840))
        page.goto(link)
    detail = dialog(page, "任务详情")
    expect(detail).to_contain_text(title)
    button(detail, "委派 AI 成员").click()
    editor = dialog(page, "AI 成员")
    if args.check_multiple_sources and mode == "SUBMIT":
        # Restore the general-purpose role before exercising automatic submission without files.
        button(editor, "编辑 " + MEMBER).click()
        expect(editor.get_by_label("职责", exact=True)).to_have_value(RECONCILE)
        editor.get_by_label("职责", exact=True).fill(DUTY)
        button(editor, "保存并选中").click()
    else:
        button(editor, "选择 " + MEMBER).click()
    button(editor, "使用所选成员").click()
    desk = dialog(page, "AI 成员协作")
    auto = desk.get_by_label("自动提交验收", exact=True)
    expect(auto).not_to_be_checked()
    if args.check_multiple_sources and mode == "REVIEW":
        choose_pair(desk, "estimate.csv", "settled.csv")
        instruction = desk.get_by_label("协作任务", exact=True)
        original_task = instruction.input_value().strip()
        assert original_task
        guide = button(desk, "补充要求 · 核对多份资料")
        expect(guide).to_be_enabled()
        guide.click()
        expect(guide).not_to_be_visible()
        after = instruction.input_value()
        assert after.startswith(original_task) and "同名列" in after[len(original_task):]
        expect(desk.locator('input[aria-label="自动提交验收"]:checked')).to_have_count(0)
        instruction.fill(COMPARISON)
    authorize_counts(page, desk, args, mode)
    if mode == "SUBMIT":
        auto.check()
    assert admin.call(task_path)["task"]["version"] == task["version"]
    route, command, work, original = start_and_check(page, lead, args, mode)
    assert command["target"] == dict(tenantId=tenant, taskId=task["id"], version=task["version"], mode=mode)
    assert not command.get("source") and not work.get("sourceText")
    expect(button(desk, "追加到个人草稿")).not_to_be_visible()
    assert work["submitted"] == (mode == "SUBMIT")
    current = admin.call(task_path)
    assert current["task"]["owner"] == "alice" and current["task"]["reviewer"] == "organizer"
    claims = [h for h in current["history"] if h["action"] == "CLAIM"]
    reports = [h for h in current["history"] if h["action"] == "PROGRESS"]
    assert len(claims) == 1 and claims[0]["actor"] == "alice" and MEMBER in str(claims)
    assert not reports and current["task"]["progress"] == task["progress"]
    attention = "/api/teamops/inbox?filter=AI_ATTENTION"
    assert lead.request.get(attention).json()["total"] == 0
    queue = page.request.get(attention).json()
    assert queue["total"] == (1 if mode == "REVIEW" else 0)
    assert all(value not in str(queue) for value in (PRIVATE, DUTY, RECONCILE, FILE, work["output"]["resourceId"]))
    assert PRIVATE not in str(current)
    with ZipFile(BytesIO(original)) as doc:
        body = doc.read("word/document.xml")
        assert all(secret.encode() not in body for secret in (PRIVATE, FILE, GOAL, DUTY, RECONCILE))
        if args.check_multiple_sources and mode == "REVIEW":
            text = "".join(ElementTree.fromstring(body).itertext())
            assert quotes_difference(text, "1.25"), "Shared Word omitted the quoted difference"

    if mode == "REVIEW":
        assert current["task"]["status"] == "IN_PROGRESS" and not any(h.get("attachment") for h in current["history"])
        expect(review.locator(".task-progress progress")).to_have_attribute(
            "value", str(current["task"]["progress"]), timeout=18000)
        expect(button(review, "验收通过")).not_to_be_visible()
        # The owner can leave the run, reopen the same document, and explicitly share just the output.
        button(desk, "关闭协作").click()
        assert queue["items"][0]["id"] == task["id"] and queue["items"][0]["delegation"] == "REVIEW"
        # Leave the task, rediscover the result on its original inbox row and dismiss just that reminder.
        detail.locator(".el-drawer__close-btn").click()
        inbox = dialog(page, "团队待办")
        pick = inbox.get_by_role("button", name=re.compile("AI 待处理"))
        expect(pick).to_be_visible(timeout=16000)
        pick.focus()
        pick.press("Enter")
        row = inbox.locator("button.inbox-task").filter(has_text=title)
        expect(row).to_contain_text("AI 成果待核对")
        crew["check_view"](page, tag="handoff-inbox", shots=args.screenshots)
        row.click()
        reminder = button(detail, "从待处理移除")
        reminder.focus()
        with page.expect_response(lambda r: r.url.endswith("/task-crew-session/dismiss")) as result:
            reminder.press("Enter")
        assert result.value.ok and result.value.json()["latest"]["attentionDismissed"]
        hidden = page.request.get(attention).json()
        assert hidden["total"] == 0 and hidden["revision"] != queue["revision"]
        assert hidden["counts"]["ALL"] == queue["counts"]["ALL"]
        assert admin.call(task_path)["task"]["version"] == current["task"]["version"]
        button(detail, "查看 AI 成员委派结果").click()
        expect(desk.get_by_role("link", name="下载 Word")).to_be_visible()
        expect(desk.locator(".criteria")).to_contain_text(current["task"]["criteria"])
        denied(page.request.post(route + "/submit", data={"confirmed": False}))
        button(desk, "提交验收").click()
        assert admin.call(task_path)["task"]["version"] == current["task"]["version"]
        with page.expect_response(lambda r: r.url.endswith(route + "/submit") and r.request.method == "POST") as sent:
            button(desk, "确认提交验收").click()
        assert sent.value.ok, sent.value.text()[:300]
    expect(desk).to_contain_text("已提交验收")
    button(desk, "关闭协作").click()
    expect(review).to_contain_text("待验收", timeout=18000)
    shared = admin.call(task_path)
    assert shared["task"]["status"] == "SUBMITTED" and "ACCEPT" in shared["task"]["actions"]
    event, = [h for h in shared["history"] if h["action"] == "SUBMIT"]
    attachment = event["attachment"]
    assert event["actor"] == "alice" and attachment["format"] == "docx"
    assert attachment["sizeBytes"] == len(original) and attachment["checksum"] == work["output"]["checksum"]
    assert all(secret not in str(shared) for secret in (
        source["id"], source["projectId"], work["output"]["resourceId"], work["output"]["projectId"], PRIVATE, DUTY, RECONCILE))
    if args.check_multiple_sources and mode == "REVIEW":
        for row in work["batch"]["sources"]:
            assert row["id"] not in str(shared)
            denied(lead.request.get("/api/files/" + row["id"] + "/download"))
    evidence = task_path + "/evidence/" + str(event["version"])
    denied(peer.request.get(evidence))
    denied(lead.request.get(route + "/artifact"))
    denied(lead.request.get("/api/files/" + source["id"] + "/download"))
    proof = review.locator(".delivery a[download]")
    expect(proof).to_have_attribute("href", evidence)
    assert download(lead, proof) == original
    crew["check_view"](lead, mode + "-reviewer", args.screenshots)
    button(review, "验收通过").click()
    button(review, "确认验收通过").click()
    expect(detail).to_contain_text("已验收", timeout=18000)
    accepted = admin.call(task_path)
    assert accepted["task"]["status"] == "ACCEPTED"
    assert any(h["actor"] == "organizer" and h["action"] == "ACCEPT" for h in accepted["history"])
    assert get(page, "teamops/inbox")["total"] == 0
    if mode == "SUBMIT":
        # The reviewer's copy must remain reproducible even after its private original is removed.
        private = "/api/deliverables/" + work["output"]["resourceId"]
        assert page.request.delete(private).ok
        denied(page.request.get(private + "/download"))
        assert lead.request.get(evidence).body() == original
    print("PASS", mode, "owner-delegated claim, preserved progress, private handoff, scoped Word evidence, human acceptance",
          flush=True)


def calculator(admin):
    """Require a real model-selected request, a logged tool reply and a rendered answer."""
    project = admin.call("/api/projects", dict(name="计算核验", description=""), 201)
    session = admin.call("/api/assistant/sessions", dict(projectId=project["id"], title="计算核验"), 201)
    runs = "/api/assistant/sessions/" + session["id"] + "/crew-runs"
    duty = ('首次只输出工具调用。输入为3和6时，正确格式为 <tool>{"op":"sum","values":[3,6]}</tool>。'
            '按本次任务填写实际数字。收到工具结果后仅报告合计。')
    member = admin.call("/api/assistant/crews", dict(name="合计审核", version=0,
                        roles=[dict(name="合计审核", instructions=duty)]))
    ref = dict(id=member["id"], version=member["version"])
    for goal, label, answer in (("调用合计工具核对采购清单中的两笔支出 23 和 28。禁止心算，请先返回工具请求。", "合计", "51"),
                                ("计算 7 占 16 的百分比。", "比例百分比", "43.75%")):
        request = dict(members=[ref], work={}, input=goal, requestId=secrets.token_hex(16))
        row = admin.call(runs, request)
        deadline = time.monotonic() + 120
        while row["status"] == "RUNNING" and time.monotonic() < deadline:
            time.sleep(0.4)
            row = admin.call(runs + "/" + row["id"])
        assert row["status"] == "SUCCEEDED", (row["status"], row.get("error"))
        assert any(label + "　" + answer in entry for entry in row["work"]["log"]), f"Missing verified {label} tool receipt"
        assert row["work"]["output"]["version"] == 1 and answer in row["outputs"][-1]
    print("PASS real model calculator call, tool response and direct percentage calculation", flush=True)


def verify(browser, port, passwords, args):
    tenant, project = helper["bootstrap"](port, *passwords)
    admin = helper["Client"](port).login("organizer", passwords[0])
    origin, errors = f"http://127.0.0.1:{port}", []
    lead = web["workbench"](browser, origin, args.dist.resolve(), "organizer", passwords[0], 1280, errors)
    page = web["workbench"](browser, origin, args.dist.resolve(), "alice", passwords[1], 1280, errors)
    invite = admin.call("/api/auth/invitations", dict(username="outsider", reset=False))
    secret = secrets.token_urlsafe(32)
    helper["Client"](port).call("/api/auth/accept-invite", dict(token=invite["token"], password=secret))
    peer = web["workbench"](browser, origin, args.dist.resolve(), "outsider", secret, 1280, errors)
    source = personal_work(page, lead, args)
    for mode in ("REVIEW", "SUBMIT"):
        team_work(page, lead, admin, peer, tenant, project, source, mode, args)
    if args.check_calculator:
        calculator(admin)
    assert not errors, errors


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", default="java")
    parser.add_argument("--jar", type=Path, default=helper["DEFAULT_JAR"])
    parser.add_argument("--dist", type=Path, default=HERE.parent / "frontend" / "dist")
    parser.add_argument("--chromium")
    parser.add_argument("--worker-url", required=True, help="Local Worker URL, e.g. http://127.0.0.1:17494")
    parser.add_argument("--model-url", required=True, help="Loopback model in that Worker, e.g. http://127.0.0.1:17493/v1")
    parser.add_argument("--screenshots", type=Path)
    parser.add_argument("--check-multiple-sources", action="store_true", help="Check personal and team file comparisons")
    parser.add_argument("--check-project-tools", action="store_true", help="Also verify scoped project tools and receipts")
    parser.add_argument("--check-calculator", action="store_true", help="Also require model/tool round-trip and percentage")
    args = parser.parse_args()
    if not __debug__ or not args.jar.is_file() or not (args.dist / "index.html").is_file():
        parser.error("Build the backend and frontend first, then run without -O")
    for url, path in ((args.worker_url, ""), (args.model_url, "/v1")):
        if not re.fullmatch("http://127[.]0[.]0[.]1:[1-9][0-9]{0,4}" + path, url) or int(url.split(":")[2].split("/")[0]) > 65535:
            parser.error("Use explicit loopback addresses and nonzero ports")
    if args.screenshots:
        args.screenshots.mkdir(parents=True, exist_ok=True)
    expect.set_options(timeout=18000)
    passwords = [secrets.token_urlsafe(32) for _ in range(2)]
    with tempfile.TemporaryDirectory(prefix="member-work-") as tmp:
        work = Path(tmp)
        (work / "application.properties").write_text("finflow.crew.model-base-url=" + args.model_url + "\n")
        with helper["backend"](args.java, args.jar.resolve(), work, passwords[0],
                               worker_port=urlsplit(args.worker_url).port) as port, sync_playwright() as pw:
            with pw.chromium.launch(executable_path=args.chromium) as browser:
                try:
                    verify(browser, port, passwords, args)
                except Exception:
                    if args.screenshots:
                        for i, ctx in enumerate(browser.contexts):
                            for j, tab in enumerate(ctx.pages):
                                if tab.url != "about:blank" and not tab.is_closed():
                                    with suppress(Exception):
                                        tab.screenshot(path=args.screenshots / f"failure-{i}-{j}.png", timeout=8000)
                    raise


if __name__ == "__main__":
    main()
