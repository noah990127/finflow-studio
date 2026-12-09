"""Real browser regression: normal CDN-like dependency and async rendering."""
import asyncio
import json
import tempfile
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from app.manual_recorder.engine import replay
from app.manual_recorder.program import import_codegen, configure

class Resource(BaseHTTPRequestHandler):
    script_reads=0
    api_reads=0
    api_writes=0
    def do_GET(self):
        if self.path=="/bundle.js":
            Resource.script_reads+=1
            self.send_response(200)
            self.send_header("Content-Type","application/javascript")
            self.end_headers()
            self.wfile.write(b"""setTimeout(() => {
              const form=document.createElement('div');
              form.innerHTML='<button type="button" id="open">Open</button><label>Name<input id="name"></label><button type="button" id="submit">Submit</button>';
              document.body.append(form);
              document.querySelector('#open').onclick=()=>document.body.dataset.open='yes';
              document.querySelector('#submit').onclick=()=>fetch('/receipt',{method:'POST',body:JSON.stringify({name:document.querySelector('#name').value,opened:document.body.dataset.open})});
            }, 1200);""")
        else:
            Resource.api_reads+=1
            self.send_response(200);self.end_headers()
    def do_POST(self):
        Resource.api_writes+=1
        self.send_response(200);self.end_headers()
    def log_message(self,*args):pass

class Business(BaseHTTPRequestHandler):
    receipts=[]
    def do_GET(self):
        self.send_response(200);self.send_header("Content-Type","text/html");self.end_headers()
        self.wfile.write(f'<!doctype html><script src="http://127.0.0.1:{self.server.resource_port}/bundle.js"></script><script>fetch("http://127.0.0.1:{self.server.resource_port}/api").catch(()=>{{}});fetch("http://127.0.0.1:{self.server.resource_port}/api",{{method:"POST"}}).catch(()=>{{}})</script>'.encode())
    def do_POST(self):
        Business.receipts.append(json.loads(self.rfile.read(int(self.headers["Content-Length"]))))
        self.send_response(200);self.end_headers()
    def log_message(self,*args):pass

async def main():
    dependency=ThreadingHTTPServer(("127.0.0.1",0),Resource)
    server=ThreadingHTTPServer(("127.0.0.1",0),Business)
    server.resource_port=dependency.server_port
    for s in (dependency,server):threading.Thread(target=s.serve_forever,daemon=True).start()
    url=f"http://127.0.0.1:{server.server_port}/"
    source=f'''def run(playwright):
    page.goto({url!r})
    page.get_by_role("button",name="Open").click()
    page.get_by_label("Name").fill("old")
    page.get_by_label("Name").press("ControlOrMeta+a")
    page.get_by_label("Name").fill("replacement")
    page.get_by_role("button",name="Submit").click()
'''
    p=import_codegen(source,url,"Delayed form")
    p=configure(p,{},p["steps"][-1]["id"])
    try:
        with tempfile.TemporaryDirectory() as d:
            receipt=await replay(p,{"field_001":"initial value","field_002":"new value"},{},Path(d)/"profile",lambda _:None,headless=True)
        assert receipt["status"]=="AWAITING_BUSINESS_REVIEW",receipt
        assert Resource.script_reads>=1 and Resource.api_reads>=1 and Resource.api_writes==0
        assert Business.receipts==[{"name":"new value","opened":"yes"}]
        print("CDN_READ_DEPENDENCIES_ASYNC_CONTROL_WAIT_AND_CROSS_ORIGIN_WRITE_BLOCK_PASSED",flush=True)
    finally:
        dependency.shutdown();server.shutdown()
if __name__=="__main__":asyncio.run(main())
