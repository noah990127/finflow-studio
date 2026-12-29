"""Run a private, four-stage writing job with actual inference on a local Worker.
Uses synthetic task text only. No enterprise accounts. Requires a local chat model,
a local Worker configured for it, and the built Studio JAR and Vue assets.
"""
import argparse
from pathlib import Path
import runpy
import secrets
import tempfile
from playwright.sync_api import sync_playwright, expect

personal = runpy.run_path(str(Path(__file__).with_name("verify-workbench-quickstart.py")))
helper, web, button, get = (personal[key] for key in ("helper", "web", "button", "get"))


def verify(browser, port, passwords, args):
    helper["bootstrap"](port, *passwords)
    base = f"http://127.0.0.1:{port}"
    errors = []
    page = web["workbench"](browser, base, args.dist.resolve(), "alice", passwords[1], 360, errors)
    other = web["workbench"](browser, base, args.dist.resolve(), "organizer", passwords[0], 1280, errors)
    page.goto("/#/")
    page.get_by_label("个人工作目标", exact=True).fill("/周报 本周已交付两份报告。请精简至一百字。")
    button(page, "打开场景").click()
    desk = page.locator(".daily")
    expect(button(desk,"写周报")).to_have_attribute("aria-pressed", "true")
    desk.get_by_text("个人写作偏好", exact=True).click()
    desk.get_by_label("表达与格式").fill("先结论再列依据")
    button(desk,"记住偏好").click()
    expect(desk).to_contain_text("已记住")
    assert not get(other,"assistant/memory") and not get(page,"projects")
    assert desk.evaluate("e=>e.scrollWidth<=e.clientWidth+1")
    desk.locator("input[type=file]").set_input_files([dict(
        name=f"工作记录-{n}.txt", mimeType="text/plain", buffer=f"资料 {n}。本周交付两份报告。后续安排：核对预算。".encode())
        for n in range(1,args.files+1)])
    print("PASS zero-project slash launch and private preference, 360px", flush=True)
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
    page.set_viewport_size(dict(width=1280,height=820))
    page.reload()
    expect(page.locator(".daily-button")).to_be_visible()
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
    assert not result["work"]["submitted"]
    if args.files==1:
        assert "核对预算" in result["work"]["sourceText"]
    else:
        batch=result["work"]["batch"]
        assert len(batch["inputs"])==len(batch["sources"])==args.files
        assert all("核对预算" in f["text"] for f in batch["inputs"])
    assert get(page,url)[0]["id"]==row["id"]
    print("PASS actual parsing, four inference steps, private file and recovery after reload",flush=True)
    page.locator(".daily-button").click()
    if desk.get_by_text("最近的起草记录",exact=False).is_visible() and not button(desk,"在画布中编辑").is_visible():
        desk.locator("summary").filter(has_text="最近的起草记录").click()
        desk.locator("button.file").filter(has_text="协作完成").first.click()
    expect(button(desk,"在画布中编辑")).to_be_visible(timeout=15000)
    desk.locator("summary").filter(has_text="核对原始输入与依据").click()
    links=desk.locator("details").filter(has_text="核对原始输入与依据").locator("a[download]")
    expect(links).to_have_count(args.files)
    original=page.request.get(links.last.get_attribute("href"))
    assert original.ok and "核对预算" in original.body().decode()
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
    args=parser.parse_args()
    if not __debug__ or not all(1<=p<=65535 for p in [args.worker_port,args.model_port]):
        parser.error("Run with assertions and valid local ports")
    expect.set_options(timeout=15000)
    passwords=[secrets.token_urlsafe(32) for _ in range(2)]
    with tempfile.TemporaryDirectory(prefix="daily-studio-") as tmp:
        work=Path(tmp)
        (work/"application.properties").write_text(f"finflow.crew.model-base-url=http://127.0.0.1:{args.model_port}/v1\n")
        with helper["backend"](args.java,args.jar.resolve(),work,passwords[0],worker_port=args.worker_port) as server, sync_playwright() as pw:
            with pw.chromium.launch(executable_path=args.chromium) as browser:
                verify(browser,server,passwords,args)


if __name__=="__main__":
    main()
