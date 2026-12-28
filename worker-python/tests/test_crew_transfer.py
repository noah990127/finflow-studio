"""Employee-only transfer checks. Set FINFLOW_TRANSFER_CHROMIUM to run the 64 MiB HTTPS test."""
import asyncio
import hashlib
from dataclasses import FrozenInstanceError
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import io
import os
from pathlib import Path
import ssl
import subprocess
import threading

import pytest

from app.browser_runner import crew_transfer as transfers
from app.browser_runner.crew_files import MAX_BYTES, file_hash, inspect_report, save_stream, validate_report


PAGE="https://reports.example.org/app/#/projects/weekly"


@pytest.fixture
def desktop(tmp_path,monkeypatch):
    for key in ("HOME","USERPROFILE"):
        monkeypatch.setenv(key,str(tmp_path))
    monkeypatch.setenv("BROWSER_DESKTOP_SESSION","1")
    monkeypatch.setenv("BROWSER_INTERACTIVE_HEADED","true")
    return tmp_path


def test_scan_whole_file_but_only_return_bounded_excerpt(desktop):
    path=desktop/"report.csv"
    with path.open("wb") as f:
        f.write(b"month,value\n" + b"Jan,57\n"*35000 + b"December,98\n")
    with path.open("rb") as file:
        text=inspect_report("csv",file)
        assert "Jan" in text and "December" not in text and "仅为部分摘录" in text
        assert len(text.encode("utf-16-le"))<6000
        message=save_stream("csv",file,text)
        assert "December" not in message and str(desktop) not in message
    saved,=(desktop/"Downloads"/"Databuddy").glob("*.csv")
    assert saved.read_bytes()==path.read_bytes()
    saved.write_bytes(b"keep")
    with path.open("rb") as file,pytest.raises(ValueError):
        save_stream("csv",file,text)
    assert saved.read_bytes()==b"keep"
    for suffix in (b"Jan,=2+2\n",b"Jan,password\n",b"Jan,\xef\xbc\x9d1\n",b"Jan,mail;@run"):
        with pytest.raises(ValueError):
            validate_report("csv",path.read_bytes()+suffix)


def test_cross_format_and_sensitive_office_parts_are_rejected():
    docx=pytest.importorskip("docx")
    pptx=pytest.importorskip("pptx")
    openpyxl=pytest.importorskip("openpyxl")
    for fmt in ("docx","pptx","xlsx"):
        for active in (False,True):
            data=io.BytesIO()
            text="月度预算 280"
            if fmt=="xlsx":
                doc=openpyxl.Workbook()
                doc.active.append(["预算","目标"])
                doc.active.append([text,"=10+2" if active else 280])
                doc.active.auto_filter.ref="A1:B2"
            elif fmt=="docx":
                doc=docx.Document()
                doc.add_paragraph(text)
                if active:
                    doc.add_paragraph("password")
            else:
                doc=pptx.Presentation()
                slide=doc.slides.add_slide(doc.slide_layouts[0])
                slide.shapes.title.text=text
                if active:
                    slide.shapes.title.click_action.hyperlink.address="https://example.invalid/external"
            doc.save(data)
            if active:
                with pytest.raises(ValueError):
                    inspect_report(fmt,data)
            else:
                assert text in inspect_report(fmt,data)
                with pytest.raises(ValueError):
                    inspect_report("pptx" if fmt!="pptx" else "docx",data)


def test_native_approval_and_immutable_upload(desktop,monkeypatch):
    path=desktop/"周报.csv"
    path.write_bytes(b"month,count\nJan,15\n")
    original=path.read_bytes()
    monkeypatch.setattr(transfers,"_native_picker",lambda:str(path))

    async def approve(summary):
        assert path.name in summary and str(desktop) not in summary and PAGE in summary
        assert hashlib.sha256(original).hexdigest() in summary and str(len(original)) in summary
        return True

    async def decline(summary):
        return False

    async def replace(summary):
        path.write_bytes(b"month,count\nJan,16\n")
        return True

    with pytest.raises(ValueError):
        asyncio.run(transfers.choose_upload(PAGE,decline))
    file=asyncio.run(transfers.choose_upload(PAGE,approve))
    assert file.name==path.name and file.size==len(original)
    assert file.digest==hashlib.sha256(original).hexdigest()
    assert str(desktop) not in repr(file)
    with pytest.raises(FrozenInstanceError):
        file.name="changed.csv"
    file.close()
    with pytest.raises(ValueError):
        asyncio.run(transfers.choose_upload(PAGE,replace))
    monkeypatch.setattr(transfers,"_native_picker",lambda:"")
    with pytest.raises(ValueError):
        asyncio.run(transfers.choose_upload(PAGE,approve))


def test_refuses_links_reparse_overflow_and_dangerous_types(desktop):
    for name in ("password.csv","payroll.exe.csv","hidden.lnk","run.xlsm",".credentials.csv","id.docm"):
        path=desktop/name
        path.write_bytes(b"a,b\nc,d")
        with pytest.raises(ValueError):
            transfers._snapshot(str(path),PAGE)
    big=desktop/"big.csv"
    with big.open("wb") as f:
        f.truncate(MAX_BYTES+1)
    with pytest.raises(ValueError):
        transfers._snapshot(str(big),PAGE)
    big.unlink()
    folder=desktop/".ssh"
    folder.mkdir()
    (folder/"export.csv").write_bytes(b"report,total\nJan,100\n")
    with pytest.raises(ValueError):
        transfers._snapshot(str(folder/"export.csv"),PAGE)
    private=desktop/"private.csv"
    private.write_bytes(b"a,b\nc,d")
    alias=desktop/"public.csv"
    if os.name!="nt":
        alias.symlink_to(private)
        with pytest.raises(ValueError):
            transfers._snapshot(str(alias),PAGE)
        alias.unlink()
    os.link(private,alias)
    with pytest.raises(ValueError):
        transfers._snapshot(str(alias),PAGE)

class _OfficeSite(BaseHTTPRequestHandler):
    def log_message(self,*args):
        pass

    def do_GET(self):
        if self.path=="/report.csv":
            self.send_response(200)
            self.send_header("Content-Type","text/csv")
            self.send_header("Content-Disposition",'attachment; filename="../../report.csv"')
            self.send_header("Content-Length",str(self.server.source.stat().st_size))
            self.end_headers()
            with self.server.source.open("rb") as f:
                while block:=f.read(262144):
                    self.wfile.write(block)
            return
        self.send_response(200)
        self.send_header("Content-Type","text/html")
        self.end_headers()
        self.wfile.write(br"""<input type="file" id="file">
            <button id="download" onclick="location.href='/report.csv'">Get report</button>
            <button id="blob" onclick="const a=document.createElement('a');
            a.href=window.URL.createObjectURL(new Blob(['status,value\nQ2,71'],{type:'text/csv'}));
            a.download='report.csv';a.click()">Download CSV</button>""")

    def do_POST(self):
        assert self.path=="/receive"
        remaining=int(self.headers["Content-Length"])
        digest=hashlib.sha256()
        while remaining:
            block=self.rfile.read(min(262144,remaining))
            if not block:
                raise ValueError()
            remaining-=len(block)
            digest.update(block)
        self.server.uploads.append(digest.hexdigest())
        self.send_response(204)
        self.end_headers()


@pytest.mark.skipif(not os.getenv("FINFLOW_TRANSFER_CHROMIUM"),reason="Opt-in isolated Chromium test with OpenSSL")
def test_https_transfer_full_limit(desktop,monkeypatch):
    """Real static and button GETs, Blob, file input and HTTPS POST. Only the picker UI is separate."""
    from playwright.async_api import async_playwright
    from app.browser_runner.crew_read import isolated_page
    source=desktop/"budget.csv"
    with source.open("wb") as out:
        for _ in range(MAX_BYTES//4096):
            out.write(b"Q1,"+b"a"*4092+b"\n")
    with source.open("rb") as data:
        digest=file_hash(data)
    key,cert=desktop/"tmp.key",desktop/"tmp.crt"
    subprocess.run(["openssl","req","-x509","-newkey","rsa:2048","-nodes","-keyout",key,"-out",cert,
                    "-subj","/CN=reports.localhost","-days","1"],capture_output=True,check=True)
    server=ThreadingHTTPServer(("127.0.0.1",0),_OfficeSite)
    context=ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(cert,key)
    server.socket=context.wrap_socket(server.socket,server_side=True)
    server.source,server.uploads=source,[]
    threading.Thread(target=server.serve_forever,daemon=True).start()
    base="https://reports.localhost:"+str(server.server_port)
    url=base+"/app/#/reports"
    monkeypatch.setattr(transfers,"_native_picker",lambda:str(source))

    async def approved(*_):
        return True

    async def verify():
        async with async_playwright() as pw:
            browser=await pw.chromium.launch(executable_path=os.environ["FINFLOW_TRANSFER_CHROMIUM"],
                    args=["--host-resolver-rules=MAP reports.localhost 127.0.0.1","--no-proxy-server"])
            try:
                profile=await browser.new_context(ignore_https_errors=True,accept_downloads=False)
                async with isolated_page(profile,base+"/app/") as (page,permit):
                    text=await transfers.download_link(page,base+"/report.csv","csv",permit,approved)
                    assert len(text)<3000 and "Q1" in text
                page=await profile.new_page()
                await page.goto(url)
                button=page.locator("#download")
                assert await transfers.download_button(page,button,url,approved)==text
                saved,=(desktop/"Downloads"/"Databuddy").glob("*.csv")
                with saved.open("rb") as f:
                    assert file_hash(f)==digest
                assert "Q2" in await transfers.download_button(page,page.locator("#blob"),url,approved)
                upload=await transfers.choose_upload(url,approved)
                field=page.locator("#file")
                try:
                    result=await transfers.upload_file(page,field,url,upload,approved)
                    assert source.name not in result and str(desktop) not in result
                    with pytest.raises(ValueError):
                        await transfers.upload_file(page,field,url,upload,approved)
                finally:
                    upload.close()
                status=await page.evaluate("""async()=> {
                    const file=document.querySelector('#file').files[0];
                    return (await fetch('/receive',{method:'POST',body:file})).status;
                }""")
                assert status==204 and server.uploads==[digest]
            finally:
                await browser.close()
    try:
        asyncio.run(verify())
    finally:
        server.shutdown()
        server.server_close()
        source.unlink(missing_ok=True)
        for saved in (desktop/"Downloads"/"Databuddy").glob("*.csv"):
            saved.unlink()
