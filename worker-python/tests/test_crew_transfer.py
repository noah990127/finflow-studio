"""Set FINFLOW_TRANSFER_CHROMIUM to run real HTTPS checks. Add FINFLOW_TRANSFER_BATCH_128=1
to exercise a 128 MiB native form submission (requires several GiB free on the test desktop).
"""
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
        if self.path=="/multi":
            self.send_response(200)
            self.send_header("Content-Type","text/html; charset=utf-8")
            self.end_headers()
            self.wfile.write(b"""<form method="post" enctype="multipart/form-data" action="/batch">
                <input name="title" value="March">
                <input type="file" name="reports" multiple>
                <input type="file" name="details">
                <input name="count" value="3">
                <button>Save</button></form>
                <button id="blob" onclick="const a=document.createElement('a');
                a.href=window.URL.createObjectURL(new Blob(['status,value\\nQ2,71'],{type:'text/csv'}));
                a.download='report.csv';a.click()">Download CSV</button>""")
            return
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
        if self.path=="/batch":
            from email.parser import BytesParser
            from email.policy import default
            body=self.rfile.read(int(self.headers["Content-Length"]))
            msg=BytesParser(policy=default).parsebytes(b"Content-Type: "+self.headers["Content-Type"].encode()+b"\r\n\r\n"+body)
            self.server.uploads.append([(part.get_param("name",header="content-disposition"),
                                         part.get_filename(),part.get_payload(decode=True)) for part in msg.iter_parts()])
            self.send_response(204)
            self.end_headers()
            return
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


@pytest.fixture
def office(desktop):
    key,cert=desktop/"tmp.key",desktop/"tmp.crt"
    subprocess.run(["openssl","req","-x509","-newkey","rsa:2048","-nodes","-keyout",key,"-out",cert,
                    "-subj","/CN=reports.localhost","-days","1"],capture_output=True,check=True)
    server=ThreadingHTTPServer(("127.0.0.1",0),_OfficeSite)
    context=ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(cert,key)
    server.socket=context.wrap_socket(server.socket,server_side=True)
    server.source,server.uploads=desktop/"budget.csv",[]
    threading.Thread(target=server.serve_forever,daemon=True).start()
    base="https://reports.localhost:"+str(server.server_port)
    try:
        yield server,base
    finally:
        server.shutdown()
        server.server_close()


@pytest.mark.skipif(not os.getenv("FINFLOW_TRANSFER_CHROMIUM"),reason="Opt-in isolated Chromium test with OpenSSL")
def test_https_transfer_full_limit(desktop,monkeypatch,office):
    """Real static and button GETs, Blob, file input and HTTPS POST. Only the picker UI is separate."""
    from playwright.async_api import async_playwright
    from app.browser_runner.crew_read import isolated_page
    source=desktop/"budget.csv"
    with source.open("wb") as out:
        for _ in range(MAX_BYTES//4096):
            out.write(b"Q1,"+b"a"*4092+b"\n")
    with source.open("rb") as data:
        digest=file_hash(data)
    server,base=office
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
        source.unlink(missing_ok=True)
        for saved in (desktop/"Downloads"/"Databuddy").glob("*.csv"):
            saved.unlink()


@pytest.mark.skipif(not os.getenv("FINFLOW_TRANSFER_CHROMIUM"),reason="Opt-in isolated Chromium test with OpenSSL")
def test_https_multiple_inputs_and_downloads(desktop,office,monkeypatch):
    """A real HTTPS multipart submit with repeated parts and separately selected control."""
    from playwright.async_api import async_playwright
    from app.browser_runner.crew_dynamic import _FORM,review_form
    from app.browser_runner.crew_dynamic_gate import Gate

    server,base=office
    server.source.write_bytes(b"month,amount\nApril,1123\n")
    paths=[desktop/n for n in ("report 1.csv","二月.csv","appendix.csv")]
    full_batch=os.getenv("FINFLOW_TRANSFER_BATCH_128")=="1"
    for i,p in enumerate(paths):
        if full_batch:
            line=b"Q"+str(i).encode()+b","+b"x"*4092+b"\n"
            with p.open("wb") as stream:
                for _ in range((64 if i==0 else 32)*256):
                    stream.write(line)
        else:
            p.write_bytes(f"month,amount\n{i+1},520\n".encode())
    url=base+"/multi"
    state=transfers.Transfers()
    monkeypatch.setattr(transfers,"_native_picker",
                        lambda multi=False: tuple(map(str,paths[:2])) if multi else str(paths[-1]))

    async def approve(*_):
        return True

    async def run():
        async with async_playwright() as pw:
            browser=await pw.chromium.launch(executable_path=os.environ["FINFLOW_TRANSFER_CHROMIUM"],
                    args=["--host-resolver-rules=MAP reports.localhost 127.0.0.1","--no-proxy-server"])
            try:
                profile=await browser.new_context(ignore_https_errors=True,accept_downloads=False)
                page=await profile.new_page()
                gate=Gate(page,url,lambda:True)
                await gate.attach()
                await page.goto(url)
                # Two distinct transfers in one authenticated page. Reject excess before saving.
                gate.begin("download",set(),destination=base+"/report.csv")
                assert "April" in await transfers.download_link(
                    page,base+"/report.csv","csv",None,approve,transfers=state)
                gate.begin("download",set(),download_document=True)
                assert "Q2" in await transfers.download_button(
                    page,page.locator("#blob"),url,approve,transfers=state)
                assert state.download_count==2
                assert state.download_bytes==server.source.stat().st_size+len(b"status,value\nQ2,71")
                assert len(list((desktop/"Downloads"/"Databuddy").glob("*.csv")))==2
                state.download_bytes=transfers.MAX_TOTAL-1
                gate.begin("download",set(),destination=base+"/report.csv")
                with pytest.raises(ValueError):
                    await transfers.download_link(page,base+"/report.csv","csv",None,approve,transfers=state)
                assert state.download_count==2

                # Choose controls out of document order. No files may be exposed until approved.
                for name,multi in (("details",False),("reports",True)):
                    gate.begin("upload",set())
                    # The goal planner binds a widget by its observed index, while an explicit
                    # action resolves a unique accessible target.
                    el=page.locator('input').nth(1) if multi else page.locator(f'[name="{name}"]')
                    selection=await state.choose(url,name,multi,approve)
                    try:
                        assert await el.evaluate("e=>e.files.length")==0
                        message=await transfers.upload_file(page,el,url,selection,approve)
                        assert all(p.name not in message for p in paths)
                        assert await el.evaluate("e=>e.files.length")==len(selection.files)
                        with pytest.raises(ValueError):
                            await transfers.upload_file(page,el,url,selection,approve)
                    finally:
                        selection.close()
                assert state.upload_count==3 and state.upload_bytes==sum(p.stat().st_size for p in paths)
                if full_batch:
                    assert state.upload_bytes==transfers.MAX_TOTAL
                save=page.get_by_text("Save",exact=True)
                form=await save.evaluate(_FORM,None)
                fields,lines=review_form(form,url,state.uploads)
                assert all(f.name in str(lines) for f in paths)
                gate.begin("submit",set(),fields,base+"/batch",state.uploads)
                async with page.expect_response(lambda r:r.url==base+"/batch",timeout=75000 if full_batch else 5000) as reply:
                    await save.click(timeout=5000,no_wait_after=True)
                assert (await reply.value).status==204 and gate.posted
                assert server.uploads==[[("title",None,b"March"),
                                        ("reports",paths[0].name,paths[0].read_bytes()),
                                        ("reports",paths[1].name,paths[1].read_bytes()),
                                        ("details",paths[2].name,paths[2].read_bytes()),("count",None,b"3")]]
            finally:
                await browser.close()

    asyncio.run(run())


def test_multi_picker_windows_format_and_limits():
    windows=transfers._windows_selection
    assert windows("C:\\team\\report 1.csv\0\0")==("C:\\team\\report 1.csv",)
    assert windows("C:\\team\0report 1.csv\0二月.csv\0\0")==("C:\\team\\report 1.csv","C:\\team\\二月.csv")
    for invalid in ("", "C:\\team\0report.csv\0", "C:\\team\0..\\other.csv\0\0", "C:\\team\0D:\\other.csv\0\0",
                    "C:\\team\0file.csv:x\0\0", "C:\\team\0\\\\desktop\\secret.csv\0\0"):
        with pytest.raises(ValueError):
            windows(invalid)
    state=transfers.Transfers()
    state.charge_download(MAX_BYTES)
    state.charge_download(MAX_BYTES-1)
    assert state.remaining_download()==1
    with pytest.raises(ValueError):
        state.charge_download(2)
    state.charge_download(1)
    with pytest.raises(ValueError):
        state.remaining_download()
    state=transfers.Transfers()
    for _ in range(transfers.MAX_FILES):
        state.charge_download(1)
    with pytest.raises(ValueError):
        state.charge_download(1)


def test_multiple_selection_atomic_approval_and_expiry(desktop,monkeypatch):
    paths=[desktop/f"monthly-{i}.csv" for i in range(transfers.MAX_FILES+1)]
    for i,path in enumerate(paths):
        path.write_bytes(f"month,count\n{i},7\n".encode())
    state=transfers.Transfers()
    def offer(items):
        monkeypatch.setattr(transfers,"_native_picker",lambda multi=True:tuple(map(str,items)))

    questions=[]
    async def approve(text):
        assert PAGE in text and str(desktop) not in text
        questions.append(text)
        return True

    async def decline_second(text):
        await approve(text)
        return len(questions)==1

    async def change_first(text):
        paths[0].write_bytes(b"month,count\n0,9\n")
        return True

    async def verify():
        for invalid in ((),paths,[paths[0]]*2):
            offer(invalid)
            with pytest.raises(ValueError):
                await state.choose(PAGE,"files",True,approve)
        offer(paths[:2])
        with pytest.raises(ValueError):
            await state.choose(PAGE,"files",True,approve,remaining_files=1)
        assert not state.uploads and not state.upload_count
        with pytest.raises(ValueError):
            await state.choose(PAGE,"files",False,approve)
        with pytest.raises(ValueError):
            await state.choose(PAGE,"files",True,change_first)
        state.upload_bytes=transfers.MAX_TOTAL-paths[0].stat().st_size
        with pytest.raises(ValueError):
            await state.choose(PAGE,"files",True,approve)
        state.upload_bytes=0
        assert not questions
        offer(paths[:-1])
        with pytest.raises(ValueError):
            await state.choose(PAGE,"files",True,decline_second)
        assert len(questions)==2 and state.upload_count==0 and state.upload_bytes==0 and not state.uploads
        questions.clear()
        batch=await state.choose(PAGE,"files",True,approve)
        try:
            assert len(batch.files)==state.upload_count==transfers.MAX_FILES
            assert state.upload_bytes==sum(p.stat().st_size for p in paths[:-1])
            assert all(p.name in "".join(questions) and hashlib.sha256(p.read_bytes()).hexdigest() in "".join(questions)
                       for p in paths[:-1])
            offer(paths[-1:])
            with pytest.raises(ValueError):
                await state.choose(PAGE,"next",True,approve)
        finally:
            batch.close()
        assert all(f._file.closed and not f._expires for f in batch.files)
        with pytest.raises(ValueError):
            await transfers.upload_file(None,None,PAGE,batch,None)

    asyncio.run(verify())


def test_multipart_pins_each_filename_digest_and_position():
    import base64
    from types import SimpleNamespace
    from app.browser_runner.crew_dynamic_gate import _multipart,matches

    first,second=b"Jan,8\n",b"Feb,9\n"
    def item(name,data):
        return SimpleNamespace(name=name,size=len(data),digest=hashlib.sha256(data).hexdigest())

    def body(*entries,extra=b""):
        chunks=[]
        for field,name,data in entries:
            head=(f'--fixtureBound\r\nContent-Disposition: form-data; name="{field}"; filename="{name}"\r\n'
                  f'Content-Type: text/csv\r\n\r\n').encode()
            chunks.extend([(b"\r\n" if chunks else b"")+head,data])
        chunks.append(b"\r\n"+extra+b"--fixtureBound--\r\n")
        return dict(headers={"Content-Type":"multipart/form-data; boundary=fixtureBound"},
                    postDataEntries=[dict(bytes=base64.b64encode(x).decode()) for x in chunks])

    a,b=("files","one.csv",first),("files","two.csv",second)
    expected={"files":(item(a[1],first),item(b[1],second))}
    parsed=_multipart(body(a,b),expected)
    assert matches(parsed,{"files":(("one.csv","two.csv"),True)})
    assert not matches(parsed,{"files":(("two.csv","one.csv"),True)})
    for altered in (body(a),body(a,b,a),body(b,a),body(a,a),body(a,("files","two.csv",first)),
                    body(("other","one.csv",first),b),body(a,("files","three.csv",second)),
                    body(a,b,extra=b'--fixtureBound\r\nContent-Disposition: form-data; name="files"\r\n\r\nextra\r\n')):
        with pytest.raises(ValueError):
            _multipart(altered,expected)
