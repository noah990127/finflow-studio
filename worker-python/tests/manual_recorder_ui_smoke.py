"""Business-user guided screen: isolated demo, real browser replay and save."""
import json,os,subprocess,sys,tempfile,time,urllib.request,signal
from pathlib import Path
from playwright.sync_api import sync_playwright

def main():
    with tempfile.TemporaryDirectory(prefix="manual-ui-proof-") as tmp:
        port=int(os.environ.get("MANUAL_UI_TEST_PORT","5187"));url=f"http://127.0.0.1:{port}"
        env={**os.environ,"MANUAL_RECORDER_DATA_DIR":tmp,"MANUAL_RECORDER_HEADLESS":"true","MANUAL_RECORDER_TEST_LOGIN_PROMPT":"true","PYTHONDONTWRITEBYTECODE":"1"}
        proc=subprocess.Popen([sys.executable,"-m","uvicorn","app.manual_recorder.service:app","--host","127.0.0.1","--port",str(port),"--no-access-log"],env=env,start_new_session=True)
        try:
            for _ in range(80):
                try:
                    urllib.request.urlopen(url,timeout=.5).close();break
                except Exception:time.sleep(.15)
            else:raise AssertionError("Preview unavailable")
            with sync_playwright() as pw:
                browser=pw.chromium.launch(headless=True,**({"executable_path":os.environ["MANUAL_RECORDER_EXECUTABLE"]} if os.environ.get("MANUAL_RECORDER_EXECUTABLE") else {}))
                p=browser.new_page(viewport={"width":1350,"height":900})
                p.goto(url+"/?workflowId=workflow-1&stepId=step-2&title=业务表单&url="+url+"/demo",wait_until="networkidle")
                p.get_by_role("heading",name="录制当前工序的网页操作").wait_for()
                assert p.locator("#site").input_value()==url+"/demo"
                assert p.get_by_role("button",name="打开业务网页").is_visible()
                # Seed one captured Codegen fixture via the engineering import endpoint;
                # actual human Codegen capture is covered by manual_recorder_real_smoke.
                rid=p.evaluate("""async () => {
                    const token=Array.from(document.scripts).map(s=>s.textContent).join('').match(/const token="([^"]+)"/)[1];
                    const r=await fetch('/api/lab',{method:'POST',headers:{'X-Recorder-Token':token,'Content-Type':'application/json'},body:JSON.stringify({title:'业务表单',url:location.origin+'/demo',workflowId:'workflow-1',stepId:'step-2'})});
                    return (await r.json()).id
                }""")
                p.get_by_role("button",name="业务表单",exact=False).click()
                p.get_by_role("button",name="打开业务网页",exact=True).wait_for()
                p.get_by_text("高级 · 技术人员查看").click()
                p.get_by_placeholder("粘贴官方 Codegen Python（可选技术导入）").fill(f'''def run(playwright):
    page = context.new_page()
    page.goto("{url}/demo")
    page.evaluate("test-private-value")
''')
                p.get_by_role("button",name="导入录制脚本").click()
                p.get_by_role("heading",name="原始操作已保存").wait_for()
                assert not p.get_by_role("button",name="准备再次执行").is_visible()
                p.get_by_text("高级 · 技术人员查看").click()
                assert p.get_by_text("evaluate",exact=False).is_visible()
                p.get_by_role("button",name="重新整理原始录制").click()
                p.get_by_role("heading",name="原始操作已保存").wait_for()
                assert not p.get_by_role("button",name="准备再次执行").is_visible()
                assert "test-private-value" not in p.locator("body").inner_text()
                p.get_by_text("高级 · 技术人员查看").click()
                p.get_by_placeholder("粘贴官方 Codegen Python（可选技术导入）").fill(f'''
def run(playwright):
    page = context.new_page()
    page.goto("{url}/demo")
    page.get_by_label("收件人").fill("original@example.test")
    page.get_by_label("主题").fill("原主题")
    page.get_by_label("正文").fill("原正文")
    page.locator("#files").set_input_files(["oldflow.md","oldgap.md","oldreport.md"])
    page.get_by_role("button", name="提交模拟交付").click()
''')
                p.get_by_role("button",name="导入录制脚本").click()
                p.get_by_role("heading",name="操作录制已保存").wait_for()
                assert p.get_by_role("button",name="完成",exact=True).is_visible()
                assert not p.get_by_text("下次办理时，哪些内容需要重新填写？").is_visible()
                assert p.get_by_text("本操作已关联原工序，其他工序不变。").is_visible()
                if os.environ.get("MANUAL_UI_SCREENSHOT"):p.screenshot(path=os.environ["MANUAL_UI_SCREENSHOT"]+"/recorded.png",full_page=True)
                p.get_by_role("button",name="准备再次执行").click()
                p.get_by_text("下次办理时，哪些内容需要重新填写？").wait_for()
                assert p.locator("pre:visible").count()==0
                p.get_by_text("会，最后一次点击就是正式提交",exact=True).click()
                p.get_by_role("button",name="确认，准备执行").click()
                p.get_by_text("再次执行网页操作").wait_for()
                p.get_by_label("收件人",exact=True).fill("fixture@example.test")
                p.get_by_label("主题",exact=True).fill("采购模拟交付")
                p.get_by_label("正文",exact=True).fill("三份模拟成果")
                for i,name in enumerate(["flow.md","gaps.md","report.md"]):
                    p.locator("input[type=file]").nth(i).set_input_files({"name":name,"mimeType":"text/markdown","buffer":name.encode()})
                p.get_by_text("我已核对本轮数据，同意办理并提交一次",exact=True).click()
                if os.environ.get("MANUAL_UI_SCREENSHOT"):p.screenshot(path=os.environ["MANUAL_UI_SCREENSHOT"]+"/configured.png",full_page=True)
                p.get_by_role("button",name="开始执行").click()
                p.get_by_role("heading",name="请确认登录后继续").wait_for()
                assert p.request.get(url+"/demo/results.json").json()["receipts"]==[]
                p.get_by_role("button",name="页面已就绪，继续执行").click()
                p.get_by_role("button",name="结果正确，保存工序").wait_for(timeout=45000)
                records=p.request.get(url+"/demo/results.json").json()["receipts"]
                assert len(records)==1 and records[0]["recipient"]=="fixture@example.test" and records[0]["subject"]=="采购模拟交付"
                assert [f["name"] for f in records[0]["files"]]==["flow.md","gaps.md","report.md"]
                if os.environ.get("MANUAL_UI_SCREENSHOT"):p.screenshot(path=os.environ["MANUAL_UI_SCREENSHOT"]+"/review.png",full_page=True)
                p.get_by_role("button",name="结果正确，保存工序").click()
                p.get_by_role("button",name="开始办理").wait_for()
                assert p.get_by_text("这项工序已保存。每次只需填写新的业务内容，即可自动办理。").is_visible()
                assert p.locator("pre:visible").count()==0
                print("RAW_CAPTURE_FAILURE_UI_AND_OPTIONAL_REPLAY_PASSED",flush=True)
                browser.close()
        finally:
            os.killpg(proc.pid,signal.SIGTERM);proc.wait(timeout=15)
if __name__=="__main__":main()
