"""Three-file procurement-shaped delivery through the same model-free runner."""
import asyncio,hashlib,json,tempfile,threading
from pathlib import Path
from http.server import BaseHTTPRequestHandler,ThreadingHTTPServer
from app.manual_recorder.engine import replay
from app.manual_recorder.program import import_codegen,configure

class Page(BaseHTTPRequestHandler):
    receipts=[]
    def do_GET(self):
        self.send_response(200);self.send_header("Content-Type","text/html; charset=utf-8");self.end_headers()
        self.wfile.write("""<!doctype html><meta charset=utf-8><h1>模拟采购邮件</h1>
        <label>收件人<input id="recipient"></label><label>主题<input id="subject"></label>
        <label>正文<textarea id="body"></textarea></label><input id="files" type="file" multiple>
        <div role="status"></div><button id="send" type="button">发送</button><script>
        send.onclick=async()=>{const es=id=>document.getElementById(id), fs=await Promise.all([...es('files').files].map(async f=>({name:f.name,bytes:Array.from(new Uint8Array(await f.arrayBuffer()))})));
        await fetch('/receipt',{method:'POST',body:JSON.stringify({recipient:es('recipient').value,subject:es('subject').value,body:es('body').value,files:fs,url:location.href})});
        if(es('subject').value.endsWith('1'))setTimeout(()=>document.querySelector('[role=status]').textContent='模拟已接收',400)}</script>""".encode())
    def do_POST(self):
        self.receipts.append(json.loads(self.rfile.read(int(self.headers["Content-Length"]))))
        self.send_response(200);self.end_headers()
    def log_message(self,*a):pass

async def main():
    server=ThreadingHTTPServer(("127.0.0.1",0),Page);threading.Thread(target=server.serve_forever,daemon=True).start()
    url=f"http://127.0.0.1:{server.server_port}/?recordId=42&sort=a&sort=b&empty=#/detail?tab=files&mode=edit"
    code=f'''def run(playwright):
    browser = playwright.chromium.launch(headless=False)
    context = browser.new_context()
    page = context.new_page()
    page.goto({url!r})
    page.get_by_label("收件人").fill("old@example.test")
    page.get_by_label(re.compile(r"^主题$")).fill("old subject")
    page.get_by_label("正文").fill("old body")
    page.locator("#files").set_input_files(["flow.md","gaps.md","report.md"])
    page.locator("button").filter(has_text=re.compile(r"^发送$")).first.click()
    page.close()
    context.close()
    browser.close()
'''
    p=import_codegen(code,url,"模拟采购交付");p=configure(p,{},p["steps"][-1]["id"])
    with tempfile.TemporaryDirectory() as d:
        for batch in (1,2):
            params={"field_001":f"recipient-{batch}@example.test","field_002":f"采购成果 {batch}","field_003":f"模拟正文 {batch}"}
            files={f"file_{i+4:03}":(name,f"batch-{batch}-{name}".encode()) for i,name in enumerate(["flow.md","gaps.md","report.md"])}
            results=[]
            receipt=await replay(p,params,files,Path(d)/"profile",lambda v:results.append(json.loads(json.dumps(v))),headless=True)
            assert receipt["status"]=="AWAITING_BUSINESS_REVIEW",receipt
            assert receipt["submission"]=="DISPATCHED" and receipt["completed"]==len(p["steps"])
            assert receipt["entries"][-1]["pageFeedback"]==("MESSAGE_CHANGED" if batch==1 else "UNCONFIRMED")
            assert len(Page.receipts)==batch
            sent=Page.receipts[-1]
            assert [sent[k] for k in ("recipient","subject","body")]==list(params.values())
            assert sent["url"]==url, sent["url"]
            assert {f["name"]:bytes(f["bytes"]) for f in sent["files"]}==dict(files.values())
            assert any(r["submission"]=="DISPATCHING" for r in results)
            print("PROCUREMENT_EXACT_PARAMETERS_THREE_FILES_ONE_SUBMISSION",batch,flush=True)
        broken=import_codegen(code.replace('page.locator("button").filter(has_text=re.compile(r"^发送$")).first.click()','page.locator("#missing-submit").click()'),url,"失败模拟")
        broken=configure(broken,{},broken["steps"][-1]["id"])
        result=await replay(broken,params,files,Path(d)/"profile",lambda v:None,headless=True)
        assert result["status"]=="FAILED" and result["submission"]=="NOT_STARTED"
        assert result["attachmentSelected"] and len(Page.receipts)==2
        print("MISSING_FINAL_CONTROL_BLOCKED_WITHOUT_RESEND",flush=True)
    server.shutdown()
if __name__=="__main__":asyncio.run(main())
