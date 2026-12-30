"""Run a private, four-stage writing job with actual inference on a local Worker.
Uses synthetic task text only. No enterprise accounts. Requires a local chat model,
a local Worker configured for it, and the built Studio JAR and Vue assets.
"""
import argparse
import os
import re
import unicodedata
import xml.etree.ElementTree as ET
from io import BytesIO
from zipfile import ZipFile
from hashlib import sha256
from pathlib import Path
import runpy
import secrets
import tempfile
from playwright.sync_api import sync_playwright, expect

personal = runpy.run_path(str(Path(__file__).with_name("verify-workbench-quickstart.py")))
helper, web, button, get = (personal[key] for key in ("helper", "web", "button", "get"))


def check_weekly_report(text):
    # Only the private source mentions a budget. The goal contains instructions,
    # which must not become part of the report even if split across Word runs.
    body=re.sub(r"\s+", "", unicodedata.normalize("NFKC",text))
    assert re.search(r"模块[编号:第#-]*(?:0*1(?!\d)|一(?![一二三四五六七八九十]))|第(?:1|一)个?模块",body), \
        "Missing module 1 in weekly report"
    assert re.search(r"验收(?:状态|结果)?[:为]?(?:已)?(?:完成|通过|完毕|合格|成功)|(?:完成|通过)(?:了)?(?:模块[1一])?(?:的)?验收",body), \
        "Missing acceptance result in weekly report"
    assert not re.search(r"(?:未|没有|尚待|待)(?:完成|通过)(?:了)?(?:模块[1一])?(?:的)?验收|验收.{0,4}(?:未通过|失败|未完成)",body), \
        "Contradictory acceptance result in weekly report"
    assert set(re.findall(r"资料([0-9]+)",body))=={"1"}, "Missing or invalid private source citation"
    verify=r"(?:核对|复核|核查|校对|确认|核实|检查|核算|审核|对账|审查)"
    assert re.search(rf"{verify}[^。；!?]{{0,10}}预算|预算[^。；!?]{{0,10}}{verify}",body), \
        "Missing budget verification in weekly report"
    assert not re.search(rf"(?:无需|不用|不必|取消){verify}.{{0,10}}预算",body), "Budget action was cancelled"
    assert not re.search(r"(?:精简|压缩|浓缩|缩短|控制|限制).{0,10}字|(?:一百|百|100)字|列出模块号",body), \
        "User instructions leaked into weekly report"


def check_weekly_docx(page,other,desk,result,index):
    # Exercise the real file link and its redirect, not the in-memory preview.
    file=result["work"]["artifacts"][index]
    assert file["format"]=="docx"
    link=desk.locator(".crew-files a[download]").nth(index)
    with page.expect_download() as download:
        link.click()
    data=download.value.path().read_bytes()
    assert file["checksum"]=="sha256:"+sha256(data).hexdigest()
    for target in (link.get_attribute("href"), f'/api/deliverables/{file["resourceId"]}/download?version={file["version"]}'):
        assert target and other.request.get(target,max_redirects=0).status in (400,403,404)
    with ZipFile(BytesIO(data)) as doc:
        root=ET.fromstring(doc.read("word/document.xml"))
    check_weekly_report("".join(node.text or "" for node in root.iter("{http://schemas.openxmlformats.org/wordprocessingml/2006/main}t")))
    print("PASS downloaded private DOCX contains module acceptance and budget action without prompt echo",flush=True)


def verify(browser, port, passwords, args):
    helper["bootstrap"](port, *passwords, auth_timeout=web["test_auth_timeout"]()//1000)
    # Keep business timeouts unchanged. A slow CI host can opt into longer local UI waits.
    nav_timeout=1000*max(1,min(180,int(os.environ.get("STUDIO_TEST_NAV_SECONDS","15"))))
    expect.set_options(timeout=nav_timeout)
    base = f"http://127.0.0.1:{port}"
    errors = []
    page = web["workbench"](browser, base, args.dist.resolve(), "alice", passwords[1], 360, errors)
    other = web["workbench"](browser, base, args.dist.resolve(), "organizer", passwords[0], 1280, errors)
    page.set_default_timeout(nav_timeout)
    page.goto("/#/")
    # Distinct evidence at both ends and in the middle. The target never gives away
    # the three identifiers. Input presence and output coverage are separate checks.
    markers = {1:"AX735", (args.files+1)//2:"BL482", args.files:"CZ916"} if args.files>=3 else {}
    def source(n):
        state = f"阻塞，风险编号 {markers[n]}。" if n in markers else "验收完成。"
        return f"模块 {n}。{state}后续安排：核对预算。"
    goal = ("本周只列出所有阻塞模块的风险编号和对应资料号。保留字母和数字原样，每项一行，省略其他内容。"
            if markers else "本周已交付两份报告。列出模块号、验收结果、下一步和资料编号。请精简至一百字。")
    page.get_by_label("个人工作目标", exact=True).fill("/周报 "+goal)
    button(page, "打开场景").click()
    desk = page.locator(".daily")
    expect(button(desk,"写周报")).to_have_attribute("aria-pressed", "true")
    desk.get_by_text("个人写作偏好", exact=True).click()
    desk.get_by_label("表达与格式").fill("先结论再列依据")
    chat=desk.get_by_label("个人项目对话（默认模型）")
    private_crew=desk.get_by_label("私人 AI 成员协作")
    expect(chat).not_to_be_checked()
    expect(private_crew).not_to_be_checked()
    chat.check()
    button(desk,"记住偏好").click()
    expect(desk).to_contain_text("已记住")
    preferences,=get(page,"assistant/memory")
    assert preferences["value"]["chat"] is True and preferences["value"]["crew"] is False
    assert not get(other,"assistant/memory") and not get(page,"projects")
    assert desk.evaluate("e=>e.scrollWidth<=e.clientWidth+1")
    # The first record is a captured message, not a prompt or direct model input.
    notes = desk.get_by_label("本次工作内容",exact=True)
    expect(notes).to_have_value(goal)
    notes.fill(source(1))
    button(desk,"收为资料").click()
    expect(notes).to_have_value("")
    notes.fill(goal)
    if args.files>1:
        desk.locator("input[type=file]").set_input_files([dict(
            name=f"工作记录-{n}.txt", mimeType="text/plain", buffer=source(n).encode())
            for n in range(2,args.files+1)])
    print("PASS zero-project slash launch and private preference, 360px", flush=True)
    if args.formats:
        desk.locator("summary").filter(has_text="成果格式").click()
        for kind in args.formats:
            desk.locator(f'input[type=checkbox][value="{kind}"]').check()
    button(desk,"开始起草").click()
    expect(desk).to_contain_text("核对原始输入与依据",timeout=180000)
    page.keyboard.press("Escape")
    expect(desk).not_to_be_visible()
    project, = get(page, "projects")
    url = "assistant/daily?projectId="+project["id"]
    row, = get(page,url)
    assert not get(other,url)
    detail = f'assistant/sessions/{row["sessionId"]}/crew-runs/{row["id"]}'
    assert other.request.get("/api/"+detail).status in (400,403,404)
    # Close the entire originating tab. Only use the authenticated API context
    # to observe progress until completion. No live Vue timer can advance the job.
    ctx=page.context
    page.close()
    page=ctx.new_page()
    page.set_default_timeout(nav_timeout)
    page.set_default_navigation_timeout(nav_timeout)
    page.on("pageerror", lambda error: errors.append(str(error)))
    page.set_viewport_size(dict(width=1280,height=820))
    desk=page.locator(".daily")
    observed=None
    for _ in range(600):
        result = get(page,detail)
        if result["completed"]!=observed:
            observed=result["completed"]
            print("Progress",observed,"of",result["total"],"stages with",args.files,"input files",flush=True)
        if result["status"]!="RUNNING":
            break
        page.wait_for_timeout(1000)
    assert result["status"]=="SUCCEEDED", (result["status"],result["completed"],result.get("error"))
    assert len(result["outputs"])==4 and all(result["outputs"]) and "先结论再列依据" in result["input"]
    assert source(1) not in result["input"]
    assert not result["work"]["submitted"]
    if args.files==1:
        assert "核对预算" in result["work"]["sourceText"]
    else:
        batch=result["work"]["batch"]
        assert len(batch["inputs"])==len(batch["sources"])==args.files
        assert all(source(n) in f["text"] for n,f in enumerate(batch["inputs"],1))
        if markers:
            absent=[n for n,code in markers.items() if code not in result["outputs"][-1]]
            assert not absent, f"Missing distinct risk codes in final draft for sources {absent}"
            print("PASS first, middle and last risk identifiers appear in final draft",flush=True)
    assert get(page,url)[0]["id"]==row["id"]
    print("PASS actual parsing, four inference steps, private file and completion with the workbench tab closed",flush=True)
    entries=get(page,"assistant/daily/attention")
    assert [m["id"] for m in entries["results"]]==[row["id"]]
    assert not get(other,"assistant/daily/attention")["results"]
    other.request.post("/api/assistant/daily/"+row["id"]+"/seen",data={})
    assert get(page,"assistant/daily/attention")["results"]==entries["results"]
    page.goto("/#/")
    expect(page.locator(".daily-button .unread")).to_have_text("1")
    page.locator(".daily-button").click()
    if desk.get_by_text("最近的起草记录",exact=False).is_visible() and not button(desk,"在画布中编辑").is_visible():
        desk.locator("summary").filter(has_text="最近的起草记录").click()
        desk.locator("button.file").filter(has_text="协作完成").first.click()
    expect(button(desk,"在画布中编辑")).to_be_visible(timeout=nav_timeout)
    expect(page.locator(".daily-button .unread")).to_have_count(0)
    assert not get(page,"assistant/daily/attention")["results"]
    print("PASS persistent owner-only result, visible acknowledgement, and cross-account read protection",flush=True)
    if args.files==1:
        check_weekly_report(result["outputs"][-1])
        if not args.formats or "docx" in args.formats:
            check_weekly_docx(page,other,desk,result,args.formats.index("docx") if args.formats else 0)
    if args.formats:
        assert result["dailyFormats"]==args.formats
        outputs=result["work"]["artifacts"]
        assert [f["format"] for f in outputs]==args.formats
        with page.expect_download() as download:
            desk.get_by_text("下载全部",exact=True).click()
        office_parts={"docx":"word/document.xml","xlsx":"xl/workbook.xml","pptx":"ppt/presentation.xml"}
        with ZipFile(download.value.path()) as archive:
            assert len(archive.namelist())==len(outputs)
            for name,f in zip(archive.namelist(),outputs):
                data=archive.read(name)
                assert name.lower().endswith("."+f["format"]) and f["checksum"]=="sha256:"+sha256(data).hexdigest()
                if f["format"]=="pdf":
                    assert data.startswith(b"%PDF-")
                else:
                    with ZipFile(BytesIO(data)) as content:
                        assert office_parts[f["format"]] in content.namelist()
        assert other.request.get("/api/"+detail+"/artifacts.zip").status in (400,403,404)
        print("PASS ordered, checksummed multi-format delivery and private ZIP download",flush=True)
    coverage=desk.locator("details").filter(has=page.locator("summary").filter(has_text="资料覆盖"))
    expect(coverage).to_contain_text(f"已整理 {args.files} / {args.files}")
    coverage.locator("summary").click()
    expect(coverage.locator("a[download]")).to_have_count(args.files)
    coverage.get_by_label("筛选资料覆盖").select_option("missing")
    expect(coverage).not_to_contain_text("终稿已标注")
    coverage.locator("summary").click()
    desk.locator("summary").filter(has_text="核对原始输入与依据").click()
    links=desk.locator("details").filter(has_text="核对原始输入与依据").locator("a[download]")
    expect(links).to_have_count(args.files)
    original=page.request.get(links.last.get_attribute("href"))
    assert original.ok and source(args.files)==original.body().decode()
    assert other.request.get(links.last.get_attribute("href")).status in (400,403,404)
    button(desk,"在画布中编辑").click()
    canvas=page.get_by_role("dialog",name="成果画布")
    expect(canvas).to_be_visible()
    page.keyboard.press("Escape")
    expect(canvas).not_to_be_visible()
    expect(desk).to_be_visible()
    print("PASS persisted result opens in the editable canvas",flush=True)
    button(desk,"存为我的常用流程").click()
    mine=page.locator(".tf-drawer:visible .flow")
    recipe=mine.get_by_label("流程内容",exact=True)
    initial=recipe.input_value()
    assert initial.startswith("/周报") and "独立核查" in initial
    assert not any(secret in initial for secret in ["先结论再列依据","一百字","核对预算","工作记录-"])
    recipe.fill(initial+"每次附预算核对说明。")
    button(mine,"保存到我的流程").click()
    expect(mine).to_contain_text("已保存到我的流程")
    button(mine,"用作草稿").click()
    expect(desk.locator("textarea")).to_have_value(initial.split("\n",1)[1]+"每次附预算核对说明。")
    expect(button(desk,"写周报")).to_have_attribute("aria-pressed","true")
    assert len(get(page,url))==1 and not errors,errors
    print("PASS private recipe saves instructions and starts an editable draft without running another job",flush=True)


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java",default="java")
    parser.add_argument("--jar",type=Path,default=helper["DEFAULT_JAR"])
    parser.add_argument("--dist",type=Path,default=Path("frontend/dist"))
    parser.add_argument("--chromium")
    parser.add_argument("--files",type=int,default=1,choices=range(1,51))
    parser.add_argument("--worker-port",type=int,default=18494)
    parser.add_argument("--model-port",type=int,default=18493)
    parser.add_argument("--formats",nargs="+",choices=["docx","xlsx","pptx","pdf"])
    args=parser.parse_args()
    if args.formats and not 2<=len(set(args.formats))==len(args.formats):
        parser.error("Choose 2 to 4 distinct formats for the archive check")
    if not __debug__ or not all(1<=p<=65535 for p in [args.worker_port,args.model_port]):
        parser.error("Run with assertions and valid local ports")
    passwords=[secrets.token_urlsafe(32) for _ in range(2)]
    with tempfile.TemporaryDirectory(prefix="daily-studio-") as tmp:
        work=Path(tmp)
        (work/"application.properties").write_text(f"finflow.crew.model-base-url=http://127.0.0.1:{args.model_port}/v1\n")
        with helper["backend"](args.java,args.jar.resolve(),work,passwords[0],worker_port=args.worker_port) as server, sync_playwright() as pw:
            with pw.chromium.launch(executable_path=args.chromium) as browser:
                verify(browser,server,passwords,args)


if __name__=="__main__":
    main()
