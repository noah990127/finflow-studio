"""Check personal home on first and returning logins, drafts and team navigation.

Run after building the Spring Boot JAR and frontend with Java 21 and Playwright Chromium.
Only the disposable loopback app and H2 database are used. No model or vendor is required.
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
web = runpy.run_path(str(HERE / "verify-teamops-handoff.py"))
helper = web["helpers"]
upload = runpy.run_path(str(HERE / "verify-teamops-personal.py"))["upload"]
button, approved = web["button"], helper["approved"]
MARKER = "unsubmitted-" + secrets.token_hex(8)


def layout(page, name, shots):
    web["fits"](page)
    overflow = page.evaluate("""() => [...document.querySelectorAll(
        '.is-landing .project-topbar, .day-home, .personal-start, .inbox, .inbox-task, .personal-draft, .assistant-drawer'
    )].filter(el => el.clientWidth && el.scrollWidth > el.clientWidth + 1).map(el => el.className)""")
    assert not overflow, (name, overflow)
    if shots:
        page.screenshot(path=shots / (name + ".png"), animations="disabled")


def get(page, path):
    resp = page.request.get("/api/" + path)
    assert resp.ok, (path, resp.status)
    return resp.json()


def personal_home(page, goal_text=""):
    # Wait for the goal field, which is rendered only after the project list resolves.
    start = page.locator(".project-shell.is-landing")
    goal = start.get_by_test_id("personal-home").get_by_label("个人工作目标", exact=True)
    expect(goal).to_be_visible(timeout=30000)
    expect(goal).to_be_enabled()
    expect(goal).to_have_value(goal_text)
    expect(button(start, "我的项目")).to_be_visible()
    expect(button(start, "继续项目")).to_have_count(0)
    expect(start.locator(".project-switcher, .assistant-launcher")).to_have_count(0)
    expect(start.locator(".materials")).to_have_count(0)
    expect(page.get_by_role("dialog")).to_have_count(0)
    expect(page.locator(".resource-sidebar:visible, .assistant-drawer:visible, "
                        ".project-form-backdrop:visible, .daily:visible, "
                        "aside[aria-label='连接本机桌面助手']:visible")).to_have_count(0)
    return start


def reopen_project(page, project, screenshot=None, shots=None):
    start = personal_home(page)
    if screenshot:
        layout(page, screenshot, shots)
    button(start, "我的项目").click()
    chooser = page.get_by_role("dialog", name="我的项目", exact=True)
    card = chooser.get_by_role("region", name="个人项目", exact=True).locator(".project-card-main")
    card.filter(has=page.get_by_text(project["name"], exact=True)).click()
    expect(chooser).to_be_hidden()
    expect(page.locator(".project-shell:not(.is-landing)")).to_be_visible()


def unsent(page, project_id):
    history = page.get_by_label("历史对话", exact=True)
    expect(history).to_have_value(re.compile(".+"))
    session = history.input_value()
    assert get(page, f"assistant/sessions/{session}")["projectId"] == project_id
    assert get(page, f"assistant/sessions/{session}/messages") == []
    return session


def capture_inputs(page, goal, shots):
    # Exercise actual browser attachment handling without touching the operator's clipboard.
    paste_image = """async (target, name) => {
        const canvas = document.createElement('canvas')
        const png = await new Promise(resolve => canvas.toBlob(resolve, 'image/png'))
        const transfer = new DataTransfer()
        transfer.items.add(new File([png], name, { type: 'image/png' }))
        target.dispatchEvent(new ClipboardEvent('paste', { clipboardData: transfer, bubbles: true, cancelable: true }))
    }"""
    pasted = page.locator(".daily")
    text = "主持人：周五复核。\n陈静：需要确认范围。"
    goal.evaluate("""(target,text)=>{
        const transfer=new DataTransfer()
        transfer.setData("text/plain",text)
        target.dispatchEvent(new ClipboardEvent("paste",{clipboardData:transfer,bubbles:true,cancelable:true}))
    }""",text)
    expect(pasted).to_contain_text("识别到会议记录")
    expect(pasted.locator(".capture pre")).to_have_text(text)
    expect(goal).to_have_value("")
    button(pasted,"移除资料 1").click()
    page.keyboard.press("Escape")
    expect(pasted).not_to_be_visible()
    with page.expect_file_chooser() as choosing:
        button(page.locator(".personal-start"),"先添加资料").click()
    choosing.value.set_files({"name":"年度收支.csv","mimeType":"text/csv","buffer":b"region,total\nEast,42\n"})
    expect(pasted).to_contain_text("按文件名和类型推荐")
    button(pasted,"年度收支.csv · 移除").click()
    page.keyboard.press("Escape")
    expect(pasted).not_to_be_visible()
    assert not get(page,"projects")
    print("PASS structured short transcript and no-goal file picker stay local",flush=True)
    goal.evaluate(paste_image,"目标截图.png")
    expect(button(pasted, "目标截图.png · 移除")).to_be_visible()
    button(pasted,"预览资料 1 图片").click()
    expect(pasted.locator("img[src^='blob:']")).to_be_visible()
    button(pasted,"收起资料 1 图片").click()
    expect(pasted.locator("img[src^='blob:']")).to_have_count(0)
    pasted.get_by_label("本次工作内容", exact=True).evaluate(paste_image, "补充截图.png")
    expect(pasted.locator("button.file")).to_have_count(2)
    for name in ("目标截图.png", "补充截图.png"):
        button(pasted, name + " · 移除").click()
    expect(pasted.locator("button.file")).to_have_count(0)
    page.keyboard.press("Escape")
    expect(pasted).not_to_be_visible()
    assert not get(page, "projects")
    print("PASS pasted screenshots from both entry points stay local and removable before submit", flush=True)
    page.set_viewport_size({"width":360,"height":840})
    goal.evaluate(paste_image,"复核截图.png")
    box = pasted.get_by_label("本次工作内容", exact=True)
    first = "采购今天已确认样件，原付款时间待核实。" + MARKER
    box.fill(first)
    box.press("Control+Enter")
    expect(box).to_have_value("")
    expect(box).to_be_focused()
    entries = pasted.locator(".capture")
    expect(entries).to_have_count(1)
    expect(entries.first).to_contain_text("资料 2")
    entries.first.locator("summary").click()
    expect(entries.first.locator("pre")).to_have_text(first)
    button(entries.first,"取回编辑").click()
    expect(box).to_have_value(first)
    button(pasted,"收为资料").click()
    expect(box).to_have_value("")
    box.fill(first)
    button(pasted,"收为资料").click()
    expect(pasted).to_contain_text("未重复加入")
    expect(button(pasted,"开始起草")).to_be_disabled()
    expect(box).to_have_value(first)
    expect(entries).to_have_count(1)
    button(pasted,"只保留资料").click()
    expect(box).to_have_value("")
    box.fill("只按原始材料整理风险")
    pasted.locator("summary").filter(has_text="个人写作偏好").click()
    style = pasted.get_by_label("表达与格式")
    style.fill("只对本稿有效 " + MARKER)
    # A native paste over maxlength must not silently lose the end of a transcript.
    long_text = "长消息" * 4000 + MARKER
    box.evaluate("""(target, text)=>{
        const transfer = new DataTransfer()
        transfer.setData("text/plain",text)
        target.dispatchEvent(new ClipboardEvent("paste",{clipboardData:transfer,bubbles:true,cancelable:true}))
    }""",long_text)
    expect(entries).to_have_count(2)
    expect(entries.last.locator("pre")).to_have_text(long_text)
    expect(box).to_have_value("只按原始材料整理风险")
    page.keyboard.press("Escape")
    expect(pasted).not_to_be_visible()
    goal.evaluate(paste_image,"再次追加.png")
    expect(entries).to_have_count(2)
    expect(box).to_have_value("只按原始材料整理风险")
    expect(button(pasted,"再次追加.png · 移除")).to_be_visible()
    expect(pasted).to_contain_text("未记住更改")
    expect(style).to_have_value("只对本稿有效 " + MARKER)
    assert not get(page, "assistant/memory")
    expect(pasted).to_contain_text("已选 4 / 50")
    expect(button(pasted,"开始起草")).to_be_enabled()
    assert pasted.evaluate("""e=>[e,...e.querySelectorAll(".capture,fieldset")]
        .every(el=>el.clientWidth+1>=el.scrollWidth)""")
    assert not page.evaluate("""marker=>[localStorage,sessionStorage].some(s=>
        Object.keys(s).some(k=>k.includes(marker)||s.getItem(k)?.includes(marker)))""",MARKER)
    assert not get(page, "projects")
    layout(page, "personal-captures", shots)
    for title in ("移除资料 3", "移除资料 2", "复核截图.png · 移除", "再次追加.png · 移除"):
        button(pasted,title).click()
    box.fill("")
    expect(button(pasted,"开始起草")).to_be_disabled()
    page.keyboard.press("Escape")
    expect(pasted).not_to_be_visible()
    assert not get(page, "projects")
    print("PASS mobile private clips, editable sources, duplicate warning, long paste and incremental capture without upload", flush=True)
    page.set_viewport_size({"width":1366,"height":920})


def sign_in(page, account, password, path):
    # The shared loader normally authenticates through the API. Cover the real login screen too.
    page.context.clear_cookies()
    page.goto(path)
    page.get_by_placeholder("请输入账号").fill(account)
    page.get_by_placeholder("请输入密码").fill(password)
    with page.expect_response(lambda r: r.request.method == "POST" and
                              urlsplit(r.url).path == "/api/auth/login",
                              timeout=web["test_auth_timeout"]()) as response:
        button(page, "登录").click()
    assert response.value.ok, ("login", response.value.status)


def first_personal(page, password, shots):
    sign_in(page, "organizer", password, "/#/")
    start = personal_home(page)
    goal = start.get_by_label("个人工作目标", exact=True)
    prepare = button(start, "准备草稿")
    expect(prepare).to_be_disabled()
    expect(button(start, "团队待办")).not_to_be_visible()
    assert get(page, "teamops/tenants") == [] and get(page, "projects") == []
    layout(page, "personal-first", shots)
    capture_inputs(page, goal, shots)
    goal.fill("我有哪些 WeTask 项目")
    button(start, "直接查询").click()
    expect(start.locator(".personal-answer")).to_contain_text("还没有可用的团队数据")
    assert not get(page, "projects")
    button(start.locator(".personal-answer"), "关闭").click()
    goal.fill("")
    button(start, "写周报").click()
    daily = page.locator(".daily")
    expect(daily.locator('button[aria-pressed="true"]')).to_have_text("写周报")
    expect(daily.get_by_label("本次工作内容", exact=True)).to_be_focused()
    page.keyboard.press("Escape")
    expect(daily).not_to_be_visible()
    expect(goal).to_have_value("")
    goal.fill("整理我的调研结论 " + MARKER)
    button(start, "追加制定计划").click()
    expect(goal).to_have_value(re.compile(MARKER))
    draft = goal.input_value()
    assert len(draft) > len("整理我的调研结论 " + MARKER)
    assert not get(page, "projects")
    prepare.focus()
    expect(prepare).to_be_focused()
    prepare.press("Enter")
    composer = page.get_by_label("向 Agent 发送消息", exact=True)
    expect(composer).to_have_value(draft, timeout=15000)
    expect(composer).to_be_visible()
    project, = get(page, "projects")
    assert project["personalSpace"] is True
    session = unsent(page, project["id"])
    expect(button(page, "业务知识建模")).not_to_be_visible()
    layout(page, "private-draft", shots)
    print("PASS login, free text plus template, one project and an editable unsent draft", flush=True)

    # With multiple projects only the user's explicit selection should open a workspace.
    other = page.request.post("/api/projects", data=dict(name="稍后再看的项目", description=""))
    assert other.ok and other.json()["personalSpace"] is False
    page.reload()
    reopen_project(page, project, "personal-returning-1366", shots)
    expect(composer).to_have_value(draft, timeout=15000)
    assert unsent(page, project["id"]) == session
    # The scene dialog has a separate, in-memory draft. Navigation must never start a job.
    desk = page.locator(".daily")
    scene_text = "只留在本人起草窗口 " + MARKER
    page.locator(".daily-button").click()
    desk.get_by_label("本次工作内容", exact=True).fill(scene_text)
    desk.locator("input[type=file]").set_input_files(dict(
        name="仅在浏览器.txt", mimeType="text/plain", buffer=b"not uploaded"))
    desk.get_by_label("独立核查并修订初稿").uncheck()
    page.keyboard.press("Escape")
    expect(desk).not_to_be_visible()
    button(page.locator(".project-topbar"), "团队工作台").click()
    expect(page.get_by_text(scene_text, exact=True)).not_to_be_visible()
    # Hold only the original workspace GET. No response is fabricated.
    # The first click must wait for authorization and then reopen automatically.
    page.evaluate("""path=>{
        const original=window.fetch
        let release
        const gate=new Promise(resolve=>{release=resolve})
        const state=window.workspaceCheck={started:false, finish(){
            window.fetch=original
            release()
            delete window.workspaceCheck
        }}
        window.fetch=async(...args)=>{
            const resource=args[0]
            if(new URL(resource.url||resource,location.href).pathname===path){
                state.started=true
                await gate
            }
            return original.apply(window,args)
        }
    }""","/api/projects/"+project["id"]+"/workspace")
    try:
        page.get_by_role("link", name="个人工作台", exact=True).click()
        page.wait_for_function("() => window.workspaceCheck.started")
        launch = start.locator(".daily-button")
        expect(page.get_by_role("dialog")).to_have_count(0)
        expect(page.locator(".assistant-drawer")).not_to_be_visible()
        launch.click()
        expect(launch).to_have_attribute("aria-busy","true")
        expect(desk).not_to_be_visible()
    finally:
        page.evaluate("() => window.workspaceCheck.finish()")
    expect(desk.get_by_label("本次工作内容", exact=True)).to_have_value(scene_text)
    expect(desk).to_contain_text("仅在浏览器.txt")
    expect(desk.get_by_label("独立核查并修订初稿")).not_to_be_checked()
    assert not get(page, "assistant/daily?projectId="+project["id"])
    page.keyboard.press("Escape")
    expect(desk).not_to_be_visible()
    reopen_project(page, project)
    expect(composer).to_have_value(draft, timeout=15000)
    assert unsent(page, project["id"]) == session
    page.reload()
    reopen_project(page, project)
    expect(composer).to_have_value(draft, timeout=15000)
    page.locator(".daily-button").click()
    expect(desk.get_by_label("本次工作内容", exact=True)).to_have_value("")
    expect(desk).not_to_contain_text("仅在浏览器.txt")
    page.keyboard.press("Escape")
    expect(desk).not_to_be_visible()
    print("PASS private unsent scene and file survive navigation only, no model job", flush=True)
    assert unsent(page, project["id"]) == session
    if not composer.is_visible():
        button(page, "继续草稿").click()
    composer.fill("")
    button(page, "整理会议").click()
    expect(desk.locator('button[aria-pressed="true"]')).to_have_text("整理会议")
    expect(composer).to_have_value("")
    page.keyboard.press("Escape")
    expect(desk).not_to_be_visible()
    button(page, "制定计划").click()
    expect(composer).not_to_have_value("")
    expect(button(page, "继续草稿")).to_be_visible()
    button(page, "继续草稿").click()
    expect(composer).to_be_focused()
    assert unsent(page, project["id"]) == session
    assert len(get(page, "projects")) == 2
    print("PASS draft survived reload and switching workbenches, template reused the private session", flush=True)

    # Import a real versioned document. The quick action should refer only to the current project's version.
    title = "本月采购汇总"
    first = upload(page.context, project["id"], title, b"category,amount\nhardware,42\n")
    upload(page.context, other.json()["id"], "另一项目的材料", b"category,amount\nsoftware,43\n")
    composer.fill("")
    button(page, "返回个人首页").click()
    expect(personal_home(page)).not_to_contain_text(title)
    page.reload()
    reopen_project(page, project)
    materials = page.locator(".personal-start .materials")
    expect(materials).to_contain_text(title, timeout=15000)
    expect(materials).not_to_contain_text("另一项目的材料")
    layout(page, "recent-files", shots)
    materials.get_by_role("button").filter(has_text=title).click()
    expect(composer).to_have_value(re.compile(title + ".*第 1 版"))
    unsent(page, project["id"])
    # A stale tile must not silently attach a newer file to an existing private draft.
    edited = "请用选中的资料核对数字 " + MARKER
    composer.fill(edited)
    upload(page.context, project["id"], title, b"category,amount\nhardware,43\n", first["id"])
    material = materials.get_by_role("button").filter(has_text=title)
    material.click()
    expect(page.locator(".personal-start")).to_contain_text("资料已变化")
    expect(composer).to_have_value(edited)
    expect(material).to_contain_text("第 2 版")
    material.click()
    expect(composer).to_have_value(re.compile(MARKER + r".*" + title + ".*第 2 版", re.S))
    print("PASS current project and recent file version selected, other project excluded", flush=True)


def mobile_member(page, lead, tenant, project, shots):
    base = "/api/teamops/" + tenant
    page.goto("/#/")
    start = personal_home(page)
    entry = button(start, "团队待办")
    expect(entry).to_be_visible()
    entry.click()
    inbox = page.get_by_role("dialog", name="团队待办", exact=True)
    expect(inbox).to_contain_text("暂时没有待办")
    inbox.locator(".automatic-drafts > summary").click()
    expect(inbox.locator(".automatic-drafts .scope-row")).to_contain_text("验收项目")
    expect(button(inbox, "开启自动准备")).to_be_disabled()
    layout(page, "mobile-empty-inbox", shots)
    page.keyboard.press("Escape")
    expect(inbox).not_to_be_visible()
    print("PASS joined member can manage auto-draft permissions with no tasks or WeTask", flush=True)
    layout(page, "mobile-first", shots)
    due = datetime.now(UTC) + timedelta(days=3)

    def create(title, priority):
        return lead.call(base + "/tasks", approved(title=title, criteria="列出核对差异并注明依据",
                         owner="alice", unitId="", projectId=project, priority=priority,
                         description="内部沟通备注不引用", dueAt=due.isoformat()))["task"]

    low = create("整理下月预算核对清单", "P2")
    high = create("核对本月采购计划" + "与第一季度预算差异" * 4, "P1")
    expect(entry.locator("b")).to_have_text("2", timeout=15000)
    expect(entry).to_have_attribute("aria-description",re.compile("2 项待认领"))
    expect(start.locator(".personal-day article")).to_have_count(2)
    expect(start.locator(".personal-day article").filter(has_text="等你认领")).to_have_count(2)
    entry.click()
    cards = inbox.locator("button.inbox-task")
    expect(cards).to_have_count(2, timeout=15000)
    expect(cards.first).to_contain_text("建议先看")
    expect(cards.first).to_contain_text("核对要求后认领")
    expect(cards.first).to_contain_text(high["title"])
    inbox.locator(".guidance > summary").click()
    layout(page, "mobile-inbox", shots)
    cards.first.click()
    detail = page.get_by_role("dialog", name="任务详情", exact=True)
    expect(detail).to_contain_text(high["title"])
    button(detail, "认领任务").click()
    next_item = button(detail, "下一项")
    expect(next_item).to_be_visible()
    expect(detail.locator(".task-receipt")).to_contain_text("已认领")
    layout(page, "mobile-next", shots)
    next_item.click()
    expect(detail).to_contain_text(low["title"])
    expect(detail.locator(".task-receipt")).not_to_be_visible()
    assert lead.call(base + "/tasks/" + high["id"])["task"]["status"] == "IN_PROGRESS"
    assert lead.call(base + "/tasks/" + low["id"])["task"]["status"] == "PENDING_CLAIM"
    assert not get(page, "projects")
    print("PASS live mobile suggestions, priority order, claim and explicit next task without auto-claim", flush=True)

    button(detail, "认领任务").click()
    button(detail, "交给个人 Agent").click()
    draft = page.get_by_label("个人草稿内容", exact=True)
    expect(draft).to_be_visible()
    prompt = draft.input_value()
    assert low["title"] in prompt and low["criteria"] in prompt and "内部沟通备注" not in prompt
    draft.fill(prompt + "\n" + MARKER)
    button(page, "创建个人草稿").click()
    composer = page.get_by_label("向 Agent 发送消息", exact=True)
    expect(composer).to_have_value(prompt + "\n" + MARKER, timeout=15000)
    personal, = get(page, "projects")
    assert personal["personalSpace"] is True
    session = unsent(page, personal["id"])
    expect(button(page, "回到团队任务")).to_be_visible()
    layout(page, "mobile-private", shots)
    assert page.locator(".mobile-inbox button:visible").evaluate_all("""buttons => buttons.length >= 2 &&
        buttons.every(button => getComputedStyle(button).fontSize === '14px' && button.offsetHeight >= 36)""")
    button(page, "回到团队任务").click()
    expect(detail).to_contain_text(low["title"])
    assert lead.call(base + "/tasks/" + low["id"])["task"]["status"] == "IN_PROGRESS"
    print("PASS member reviewed a private draft and returned to the original team task without a model call", flush=True)
    return session, personal, low


def mobile_upload(page, shots):
    page.goto("/#/")
    start = personal_home(page)
    goal = start.get_by_label("个人工作目标", exact=True)
    text = "统计采购计划 " + MARKER
    goal.fill(text)
    attach = button(start, "先添加资料")
    sample = {"name": "costs.csv", "mimeType": "text/csv", "buffer": b"period,total\nQ1,80\n"}
    with page.expect_file_chooser() as picker:
        attach.click()
    picker.value.set_files([dict(sample, name=f"source-{i}.csv") for i in range(21)])
    expect(start.get_by_role("alert")).to_contain_text("一次最多上传")
    expect(goal).to_have_value(text)
    assert get(page, "projects") == []
    # Only check real file intake. Parsing is asynchronous and requires the optional worker.
    with page.expect_file_chooser() as picker:
        attach.click()
    with page.expect_response(lambda r: r.request.method == "POST" and r.url.endswith("/files")) as sent:
        picker.value.set_files(sample)
    assert sent.value.status == 202
    project, = get(page, "projects")
    assert project["personalSpace"] is True
    files = get(page, f"projects/{project['id']}/files")
    assert len(files) == 1 and files[0]["id"] == sent.value.json()["id"]
    resume = button(page, "继续草稿")
    expect(resume).to_be_enabled(timeout=15000)
    tile = page.locator(".personal-start .materials button").filter(has_text=sample["name"])
    expect(tile).to_contain_text(re.compile("刷新状态|重试解析|加入草稿"))
    layout(page, "mobile-upload", shots)
    resume.click()
    composer = page.get_by_label("向 Agent 发送消息", exact=True)
    expect(composer).to_have_value(text)
    session = unsent(page, project["id"])
    print("PASS mobile file picker, oversized batch refused, one private upload and draft retained", flush=True)

    page.reload()
    reopen_project(page, project, "personal-returning-360", shots)
    expect(composer).to_have_value(text)
    assert unsent(page, project["id"]) == session

    # Keep the first draft untouched. Start another in the same space from a fresh home.
    page.reload()
    expect(personal_home(page)).not_to_contain_text(sample["name"])
    another = "核对下一季度的采购计划 " + MARKER
    goal.fill(another)
    button(start, "团队工作台").click()
    back = page.get_by_role("link", name="个人工作台", exact=True)
    expect(back).to_be_visible()
    expect(page.locator("body")).not_to_contain_text(MARKER)
    back.click()
    personal_home(page, another)
    button(start, "准备草稿").click()
    expect(composer).to_have_value(another)
    assert [p["id"] for p in get(page, "projects")] == [project["id"]]
    new_session = unsent(page, project["id"])
    assert new_session != session
    history = page.get_by_label("历史对话", exact=True)
    history.select_option(value=session)
    expect(composer).to_have_value(text)
    assert unsent(page, project["id"]) == session
    history.select_option(value=new_session)
    expect(composer).to_have_value(another)
    print("PASS 360px refresh and team return open home, both drafts survive in a single project", flush=True)


def verify(browser, args, port, passwords):
    origin, errors = f"http://127.0.0.1:{port}", []

    def observe(request):
        path = urlsplit(request.url).path
        if request.method == "POST" and re.fullmatch(r"/api/assistant/sessions/[^/]+/messages", path):
            errors.append("unexpected Agent submission")
        if MARKER in request.url or MARKER.encode() in (request.post_data_buffer or b""):
            errors.append("unsent text left the browser")

    def open_page(account, password, width):
        tab = web["workbench"](browser, origin, args.dist.resolve(), account, password, width, errors)
        tab.on("request", observe)
        return tab

    if args.screenshots:
        args.screenshots.mkdir(parents=True, exist_ok=True)
    organizer = open_page("organizer", passwords[0], 1366)
    if args.capture_only:
        organizer.goto("/#/")
        goal = organizer.get_by_label("个人工作目标", exact=True)
        expect(goal).to_be_visible()
        capture_inputs(organizer,goal,args.screenshots)
        organizer.context.close()
        assert not errors, errors
        return
    first_personal(organizer, passwords[0], args.screenshots)
    organizer.context.close()
    auth_timeout = web["test_auth_timeout"]() / 1000
    tenant, project = helper["bootstrap"](port, *passwords, auth_timeout=auth_timeout)
    lead = helper["Client"](port, auth_timeout=auth_timeout).login("organizer", passwords[0])
    employee = open_page("alice", passwords[1], 360)
    session, personal, task = mobile_member(employee, lead, tenant, project, args.screenshots)
    employee.context.close()
    # A fresh browser context shares neither storage nor cookies with the employee's previous device.
    recovered = open_page("alice", passwords[1], 1366)
    sign_in(recovered, "alice", passwords[1], "/")
    reopen_project(recovered, personal, "personal-fresh-browser-1366", args.screenshots)
    assert [p["id"] for p in get(recovered, "projects")] == [personal["id"]]
    expect(recovered.get_by_label("历史对话", exact=True)).to_have_value(session, timeout=15000)
    assert unsent(recovered, personal["id"]) == session
    expect(recovered.get_by_label("向 Agent 发送消息", exact=True)).to_have_value("")
    shortcut = button(recovered, "回到团队任务")
    expect(shortcut).to_be_visible()
    with recovered.expect_response(lambda r: r.request.method == "GET" and
                                   urlsplit(r.url).path == "/api/teamops/inbox/draft-link") as response:
        shortcut.click()
    assert response.value.json() == {"tenantId": tenant, "id": task["id"]}
    expect(recovered.get_by_role("dialog", name="任务详情", exact=True)).to_contain_text(task["title"])
    print("PASS fresh login restores the original task link without transmitting the unsent draft", flush=True)
    recovered.context.close()
    invite = lead.call("/api/auth/invitations", dict(username="reporter", reset=False))
    password = secrets.token_urlsafe(32)
    helper["Client"](port, auth_timeout=auth_timeout).call("/api/auth/accept-invite", dict(token=invite["token"], password=password))
    reporter = open_page("reporter", password, 360)
    mobile_upload(reporter, args.screenshots)
    reporter.context.close()
    assert not errors, errors


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", default="java")
    parser.add_argument("--jar", type=Path, default=helper["DEFAULT_JAR"])
    parser.add_argument("--dist", type=Path, default=HERE.parent / "frontend" / "dist")
    parser.add_argument("--chromium")
    parser.add_argument("--capture-only", action="store_true", help="Verify local personal capture without scheduling inference")
    parser.add_argument("--screenshots", type=Path, help="Optional directory for screenshots of the disposable accounts")
    args = parser.parse_args()
    if not __debug__ or not args.jar.is_file() or not (args.dist / "index.html").is_file():
        parser.error("Build the backend and frontend first and run without -O")
    expect.set_options(timeout=45000 if args.capture_only else 12000)
    passwords = [secrets.token_urlsafe(32) for _ in range(2)]
    with tempfile.TemporaryDirectory(prefix="workbench-quickstart-") as tmp:
        with helper["backend"](args.java, args.jar.resolve(), Path(tmp), passwords[0]) as port, sync_playwright() as pw:
            with pw.chromium.launch(executable_path=args.chromium) as browser:
                verify(browser, args, port, passwords)


if __name__ == "__main__":
    main()
