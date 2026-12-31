"""Exercise a real, isolated ONLYOFFICE and two signed-in Studio workbenches.

Requires Java 21, Python Playwright, python-docx and a Chromium browser. Use only a
test Document Server and its separate JWT file. It must be able to reach the local
test API on the same loopback port, including via a test-container relay if needed.
The API runs with a fresh H2 database. No enterprise account or employee tools.
"""
import argparse
from contextlib import contextmanager
from http.client import HTTPConnection, HTTPException
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
from threading import Thread
from io import BytesIO
import os
from pathlib import Path
import runpy
import secrets
import socket
import subprocess
import tempfile
import time
from urllib.parse import urlsplit

from docx import Document
from playwright.sync_api import expect, sync_playwright

HERE = Path(__file__).resolve().parent
helpers = runpy.run_path(str(HERE / "verify-teamops-enterprise.py"))
BASE = "/api/office/collaboration"


@contextmanager
def studio(args, password):
    docs = f"http://127.0.0.1:{args.docs_port}"
    with socket.socket() as check:
        check.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        check.bind(("127.0.0.1", args.port))
    env = {k: os.environ[k] for k in ("PATH", "LANG", "SYSTEMROOT") if k in os.environ}
    env.update(
        FINFLOW_AUTH_DEFAULT_USERNAME="organizer", FINFLOW_AUTH_DEFAULT_PASSWORD=password,
        FINFLOW_AUTH_JWT_SECRET=secrets.token_hex(32), WORKER_BASE_URL="http://127.0.0.1:1",
        DATABASE_URL="jdbc:h2:file:./data/office;MODE=PostgreSQL",
        FINFLOW_OFFICE_ENABLED="true", FINFLOW_OFFICE_DOCUMENT_SERVER_URL=docs,
        FINFLOW_OFFICE_INTERNAL_URL=docs, FINFLOW_OFFICE_API_BASE_URL=f"http://127.0.0.1:{args.port}",
        FINFLOW_OFFICE_JWT_SECRET=args.jwt_file.read_text().strip(),
    )
    with tempfile.TemporaryDirectory(prefix="studio-office-") as tmp:
        log = Path(tmp) / "spring.log"
        cmd = [args.java, "-Djava.io.tmpdir=" + tmp, "-jar", str(args.jar.resolve()),
               "--server.address=127.0.0.1", f"--server.port={args.port}"]
        with log.open("wb") as stream:
            proc = subprocess.Popen(cmd, cwd=tmp, env=env, stdout=stream, stderr=subprocess.STDOUT)
            try:
                deadline = time.monotonic() + 90
                while proc.poll() is None and time.monotonic() < deadline:
                    if "Started FinBtpStudioApplication" in log.read_text(errors="replace"):
                        with web(args.dist.resolve(), args.port) as origin:
                            yield origin, docs
                        return
                    time.sleep(.25)
                raise RuntimeError("Local Studio API did not start.")
            finally:
                if proc.poll() is None:
                    proc.terminate()
                    try:
                        proc.wait(timeout=15)
                    except subprocess.TimeoutExpired:
                        proc.kill()
                        proc.wait()


@contextmanager
def web(dist, port):
    # Same topology as the product: serve real local web bundles separately from
    # the API. The API intentionally disallows rendering its own responses as pages.
    errors = []

    class Site(SimpleHTTPRequestHandler):
        def __init__(self, *args, **kwargs):
            super().__init__(*args, directory=str(dist), **kwargs)

        def log_message(self, *args):
            pass

        def forward(self):
            if not self.path.startswith("/api/"):
                return self.send_error(404)
            api = HTTPConnection("127.0.0.1", port, timeout=35)
            try:
                payload = self.rfile.read(int(self.headers.get("Content-Length", 0)))
                api.request(self.command, self.path, body=payload, headers=dict(self.headers))
                result = api.getresponse()
                if result.status >= 500:
                    errors.append((self.command, urlsplit(self.path).path, result.status))
                content = result.read()
                self.send_response(result.status)
                for name, value in result.getheaders():
                    if name.lower() not in ("transfer-encoding", "content-length", "connection"):
                        self.send_header(name, value)
                self.send_header("Content-Length", str(len(content)))
                self.end_headers()
                self.wfile.write(content)
            except (ConnectionError, HTTPException, TimeoutError):
                # Closing an editor can cancel in-flight preview or long polling requests.
                self.close_connection = True
            finally:
                api.close()

        def do_GET(self):
            if self.path.startswith("/api/"):
                return self.forward()
            asset = Path(self.translate_path(self.path)).resolve()
            if not asset.is_relative_to(dist) or (asset != dist and not asset.is_file()):
                return self.send_error(404)
            return super().do_GET()

        do_POST = forward

    with ThreadingHTTPServer(("127.0.0.1", 0), Site) as server:
        thread = Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            yield f"http://127.0.0.1:{server.server_port}"
        finally:
            server.shutdown()
            thread.join()
        assert not errors, errors


def tab(browser, api, docs, user, password, width):
    ctx = browser.new_context(base_url=api, locale="zh-CN", timezone_id="Asia/Shanghai",
                              viewport={"width": width, "height": 900}, service_workers="block")
    login = ctx.request.post("/api/auth/login", data=dict(username=user, password=password))
    assert login.ok and login.json()["username"] == user

    def serve(route):
        url = urlsplit(route.request.url)
        origin = url.scheme + "://" + url.netloc
        return route.continue_() if origin in (api, docs) else route.abort()

    ctx.route("**/*", serve)
    page = ctx.new_page()
    page.set_default_timeout(15000)
    return page


def upload(owner):
    project = owner.request.post("/api/projects", data={"name": "我的项目", "description": ""})
    assert project.ok
    source, data = Document(), BytesIO()
    source.add_paragraph("Initial document")
    source.save(data)
    file = dict(name="协同编辑验收-多部门年度经营预算复核关键事项跟踪及会后决议-原件.docx",
                mimeType="application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                buffer=data.getvalue())
    result = owner.request.post("/api/projects/" + project.json()["id"] + "/files", multipart={"file": file})
    assert result.ok, result.status
    return result.json()["id"], data.getvalue()


def button(scope, name):
    return scope.get_by_role("button", name=name, exact=True)


def arguments():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jwt-file", type=Path, required=True)
    parser.add_argument("--port", type=int, default=18981)
    parser.add_argument("--docs-port", type=int, default=18982)
    parser.add_argument("--java", default="java")
    parser.add_argument("--jar", type=Path, default=helpers["DEFAULT_JAR"])
    parser.add_argument("--dist", type=Path, default=HERE.parent / "frontend" / "dist")
    parser.add_argument("--chromium")
    args = parser.parse_args()
    if (not __debug__ or not args.jar.is_file() or not (args.dist / "index.html").is_file()
            or not args.jwt_file.is_file() or not args.jwt_file.read_text().strip()
            or not 1024 <= args.port <= 65535 or not 1024 <= args.docs_port <= 65535 or args.port == args.docs_port):
        parser.error("Use assertions, a test signing secret, local ports, and built Java and web bundles")
    return args


def authenticate(browser, args, passwords, api, docs):
    helpers["bootstrap"](args.port, *passwords)
    owner, member = (tab(browser, api, docs, user, passwords[i], width) for i, (user, width) in
                     enumerate([("organizer", 1480), ("alice", 360)]))
    rid, original = upload(owner)
    owner.goto("/#/")
    owner.locator('.day-home[data-testid="personal-home"]').wait_for()
    button(owner, "我的项目").click()
    projects = owner.get_by_role("region", name="个人项目", exact=True)
    projects.locator(".project-card-main").filter(has=owner.get_by_text("我的项目", exact=True)).click()
    # Wait for ONLYOFFICE's read-only document (not merely its iframe) before opening the toolbar.
    owner.evaluate("""docs => window.addEventListener('message', e => {
      if (e.origin !== docs) return
      try {
        const m = typeof e.data === 'string' ? JSON.parse(e.data) : e.data
        if (m?.event === 'onDocumentReady') window.previewReady = true
      } catch {}
    })""", docs)
    owner.locator(".entry-open").filter(has_text="协同编辑验收").first.click()
    owner.wait_for_function("window.previewReady === true", timeout=90000)
    print("PASS current original loaded in the native read-only preview", flush=True)
    button(owner, "协同编辑").click()
    dialog = owner.get_by_role("dialog", name="协同编辑原件")
    expect(dialog).to_be_visible()
    return owner, member, rid, original, dialog


def invite(owner, member, dialog):
    select = button(dialog, "邀请 陈静 alice")
    expect(select).to_be_visible(timeout=10000)
    owner.set_viewport_size({"width": 360, "height": 820})
    expect(dialog.locator("h2")).to_have_css("font-size", "16px")
    expect(dialog.locator("label.confirm")).to_have_css("font-size", "14px")
    expect(button(dialog, "确认邀请并进入编辑")).to_be_disabled()
    dialog.locator("input[type=search]").focus()
    owner.keyboard.press("Tab")
    expect(select).to_be_focused()
    expect(select).to_have_css("outline-style", "solid")
    select.click()
    check = dialog.get_by_role("checkbox")
    check.check()
    assert dialog.evaluate("el => el.scrollWidth <= el.clientWidth + 1")
    assert not owner.request.get(BASE).json()["rooms"]
    button(dialog, "移除 alice").click()
    expect(check).not_to_be_checked()
    select.click()
    check.check()
    owner.set_viewport_size({"width": 1480, "height": 900})
    button(dialog, "确认邀请并进入编辑").click()
    expect(button(dialog, "退出编辑")).to_be_visible(timeout=15000)
    room, = owner.request.get(BASE).json()["rooms"]
    assert room["mine"] and room["version"] == 1 and room["state"] == "ACTIVE"
    print("PASS confirmed original from the resource toolbar, recipient selection at 360px, no premature grant", flush=True)
    member.goto("/#/")
    member.locator(".inbox-entry").first.click()
    invitations = member.get_by_role("region", name="协同编辑", exact=True)
    invitations.get_by_role("button").filter(has_text="协同编辑验收").click()
    review = member.get_by_role("dialog", name="协同编辑原件")
    expect(button(review, "退出编辑")).to_be_visible()
    assert review.evaluate("el => el.scrollWidth <= el.clientWidth + 1")
    expect(button(review, "保存到工作台")).to_be_visible()
    expect(button(review, "保存到工作台")).to_have_css("font-size", "14px")
    summary = review.locator("summary")
    expect(summary).to_have_css("font-size", "14px")
    summary.click()
    expect(review.locator("details")).to_contain_text("陈静")
    assert review.evaluate("el => el.scrollWidth <= el.clientWidth + 1")
    summary.click()
    member.set_viewport_size({"width": 1380, "height": 900})
    print("PASS recipient joined the same room directly from their private inbox", flush=True)
    return room, review


def contents(owner, rid, version):
    response = owner.request.get(f"/api/files/{rid}/download?version={version}")
    assert response.ok, response.status
    return response.body()


def current(owner, rid, room, expect_text):
    deadline = time.monotonic() + 60
    version, lines = room["version"], ""
    while time.monotonic() < deadline:
        response = owner.request.get(BASE + "/" + room["id"])
        assert response.ok, response.status
        latest = response.json()
        assert latest["state"] == "ACTIVE", latest["state"]
        if latest["version"] > version:
            version = latest["version"]
            document = Document(BytesIO(contents(owner, rid, version)))
            lines = "\n".join(p.text for p in document.paragraphs)
            if not all(t in lines for t in expect_text):
                print("Test DOCX paragraphs at version", version, repr(lines[:100]), flush=True)
            if all(t in lines for t in expect_text):
                return latest
        owner.wait_for_timeout(600)
    raise AssertionError(f"Expected edits were not saved. Last original version {version}.")


def close_room(owner, member, dialog, review, room):
    button(dialog, "退出编辑").click()
    button(dialog, "结束协同").click()
    assert member.request.get(BASE + "/" + room["id"]).ok
    button(dialog, "确认结束并撤销授权").click()
    expect(dialog).to_contain_text("已结束协同")
    expect(review.locator("iframe")).to_have_count(0, timeout=22000)
    expect(review).to_contain_text("权限已变化", timeout=22000)
    assert member.request.post(BASE + "/" + room["id"] + "/session", data={}).status in (403, 404)
    assert not member.request.get(BASE).json()["rooms"]
    print("PASS explicit end invalidates the remote editor, stale session, and invite list", flush=True)


def edit(page, text):
    page.bring_to_front()
    editor = page.frame_locator(".coedit .office-editor-wrap iframe")
    canvas = editor.locator("#id_main")
    canvas.wait_for(timeout=30000)
    canvas.click(position={"x": 370, "y": 120})
    page.keyboard.press("Control+End")
    page.wait_for_timeout(200)
    page.keyboard.press("Enter")
    page.wait_for_timeout(250)
    page.keyboard.type(text, delay=120)
    # Allow autosync from the editor to the Document Server before requesting force-save.
    page.wait_for_timeout(2200)


def verify(browser, args, passwords, api, docs):
    owner, member, rid, original, dialog = authenticate(browser, args, passwords, api, docs)
    room, review = invite(owner, member, dialog)
    guest, = member.request.get(BASE).json()["rooms"]
    assert guest["id"] == room["id"] and not guest["mine"]
    assert member.request.get(f"/api/files/{rid}/download?version=1").status in (400, 403, 404)
    for panel in dialog, review:
        expect(button(panel, "保存到工作台")).to_be_enabled(timeout=90000)
    print("PASS both native editors ready, expanded permissions and Tab controls fit at 360px", flush=True)
    edit(owner, "First editor")
    owner.keyboard.press("Control+s")
    first = current(owner, rid, room, ["Initial document", "First editor"])
    print("PASS original includes the first participant’s keyboard edit", flush=True)
    expect(review.locator(".status")).to_contain_text(f"第 {first['version']} 版", timeout=20000)
    edit(member, "Second editor")
    with member.expect_response("**" + BASE + "/" + room["id"] + "/save") as result:
        button(review, "保存到工作台").click()
    assert result.value.ok and result.value.json()["status"] == "QUEUED", result.value.status
    second = current(owner, rid, first, ["Initial document", "First editor", "Second editor"])
    expect(review).to_contain_text(f"工作台已收到第 {second['version']} 版", timeout=20000)
    expect(dialog.locator(".status")).to_contain_text(f"第 {second['version']} 版", timeout=20000)
    assert contents(owner, rid, 1) == original
    assert second["generation"] == room["generation"]
    print("PASS two concurrent document editors, Ctrl+S and Studio save, both real edits in the versioned DOCX", flush=True)
    print("PASS original version remains byte-identical and owner's private history is inaccessible to the invitee", flush=True)
    owner.bring_to_front()
    close_room(owner, member, dialog, review, room)


def main():
    args = arguments()
    passwords = [secrets.token_urlsafe(32) for _ in range(2)]
    with studio(args, passwords[0]) as (api, docs), sync_playwright() as pw:
        browser = pw.chromium.launch(executable_path=args.chromium)
        try:
            verify(browser, args, passwords, api, docs)
        finally:
            browser.close()


if __name__ == "__main__":
    main()
