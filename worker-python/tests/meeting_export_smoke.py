"""Run with python -m tests.meeting_export_smoke or PYTHONPATH=. python tests/meeting_export_smoke.py."""
import asyncio
import json
import tempfile
import threading
from pathlib import Path
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from playwright.async_api import async_playwright
from app.manual_recorder.capture_worker import Capture, attach
from app.manual_recorder.program import import_codegen
from app.manual_recorder import downloads, meeting_export
from app.manual_recorder.engine import replay
import os,base64


class Meetings(BaseHTTPRequestHandler):
    def do_GET(self):
        key = self.path.split("=")[-1]
        self.send_response(200)
        if self.path.startswith("/export?"):
            self.send_header("Content-Disposition", 'attachment; filename="meeting.md"')
            content = "week "+key
        else:
            self.send_header("Content-Type", "text/html; charset=utf-8")
            content = f'<a href="/export?id={key}" download>导出口水稿</a>'
        self.end_headers()
        self.wfile.write(content.encode())


async def simulate(base):
    url=base+"1"
    with tempfile.TemporaryDirectory() as tmp:
        folder=Path(tmp)
        batch=downloads.new_batch(folder)
        async with async_playwright() as pw:
            b=await pw.chromium.launch(headless=True,executable_path=os.getenv("MANUAL_RECORDER_EXECUTABLE"))
            ctx=await b.new_context()
            page=await ctx.new_page()
            await page.goto(url)
            cap=Capture(folder)
            cap.actions.append({"code":"    page.goto("+repr(url)+")","action":"navigate","proof":None})
            await attach(ctx,cap,existing_page=page)
            await page.wait_for_timeout(400)
            box=await page.locator("a").bounding_box()
            async with page.expect_download(timeout=5000):
                await page.mouse.click(box["x"]+5,box["y"]+5)
            await page.wait_for_timeout(700)
            await asyncio.gather(*list(cap.download_jobs))
            cap.flush()
            program=import_codegen(cap.raw.read_text(),url,"导出",json.loads(cap.sidecar.read_text()))
            await b.close()
        assert base64.b64decode(meeting_export.read_file(batch)["content"])==b"week 1"
        for n in ("2","3"):
            batch=downloads.new_batch(folder)
            receipt=await replay(program,{}, {},folder/"profile",lambda _:None,headless=True,meeting_entry=base+n)
            assert receipt["status"]=="AWAITING_BUSINESS_REVIEW",receipt
            assert base64.b64decode(meeting_export.read_file(batch)["content"])==("week "+n).encode()
        for other in ["https://other.invalid/meeting?id=4",base.replace("/meeting","/admin")+"4"]:
            try:meeting_export.check_program(program,other)
            except ValueError:continue
            raise AssertionError(other)
        print("1 demonstration, 3 correct transcripts, cross-route rejected")


if __name__=="__main__":
    with ThreadingHTTPServer(("127.0.0.1",0),Meetings) as server:
        threading.Thread(target=server.serve_forever,daemon=True).start()
        asyncio.run(simulate(f"http://127.0.0.1:{server.server_port}/meeting?id="))
