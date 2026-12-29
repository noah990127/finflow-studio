"""Verify two real ONLYOFFICE clients edit and save the same XLSX and PPTX originals.

Use the same local-only arguments and isolated deployment as verify-office-collaboration.py.
Requires openpyxl and python-pptx in addition to that script's dependencies.
"""
from io import BytesIO
from pathlib import Path
import runpy
import secrets
import time
from openpyxl import Workbook, load_workbook
from pptx import Presentation
from playwright.sync_api import sync_playwright

suite = runpy.run_path(str(Path(__file__).with_name("verify-office-collaboration.py")))
base = suite["BASE"]


def native_file(ext):
    stream = BytesIO()
    if ext == "xlsx":
        book = Workbook()
        book.active.append(["项目", "金额"])
        book.active.append(["A", 45])
        book.save(stream)
    else:
        deck = Presentation()
        deck.slides.add_slide(deck.slide_layouts[0]).shapes.title.text = "协同验收"
        deck.save(stream)
    return dict(name="协同验收." + ext, buffer=stream.getvalue(), mimeType="application/octet-stream")


def post(page, path, data):
    r = page.request.post(path, data=data)
    assert r.ok, (path, r.status)
    return r.json() if r.body() else None


def mount(page, origin, docs, config):
    # Exercise the official editor API independently of the Studio UI acceptance script.
    page.goto(origin + "/")
    page.set_content('<html><body><div id="editor"></div></body></html>')
    page.add_script_tag(url=docs + "/web-apps/apps/api/documents/api.js")
    page.evaluate("""config => {
      window.state='loading'
      config.events={onDocumentReady:()=>window.state='ready',
                     onError:e=>window.state='error '+e.data.errorCode}
      window.editor = new DocsAPI.DocEditor("editor",config)
    }""", config)
    page.wait_for_function("window.state !== 'loading'", timeout=90000)
    state = page.evaluate("window.state")
    assert state == 'ready', state


def validate(content, ext, count):
    stream = BytesIO(content)
    if ext == "xlsx":
        sheet = load_workbook(stream).active
        return (sheet["B2"].value == 45
                and all(sheet.cell(i + 4, 1).value == "User" + str(i) for i in range(count)))
    slides = Presentation(stream).slides
    return len(slides) == 1 + count and slides[0].shapes.title.text == "协同验收"


def edit(page, ext, i):
    page.bring_to_front()
    page.wait_for_timeout(1500)
    page.mouse.click(660, 400)  # Focus the engine's canvas in our fixed 1280px viewport.
    if ext == "xlsx":
        page.keyboard.press("Control+Home")
        for _ in range(i + 3):
            page.keyboard.press("ArrowDown")
        page.keyboard.type("User" + str(i), delay=70)
        page.keyboard.press("Enter")
    else:
        page.keyboard.press("Escape")
        page.keyboard.press("Control+m")
    page.wait_for_timeout(2000)
    page.keyboard.press("Control+s")


def run(args):
    passwords = [secrets.token_hex(24) for _ in range(2)]
    with suite["studio"](args, passwords[0]) as (origin, docs), sync_playwright() as pw:
        tenant, project = suite["helpers"]["bootstrap"](args.port, *passwords)
        with pw.chromium.launch(executable_path=args.chromium) as browser:
            pages = [suite["tab"](browser, origin, docs, user, password, 1280)
                     for user, password in zip(("organizer", "alice"), passwords)]
            owner = pages[0]
            pid = post(owner, "/api/projects", dict(name="原件验收", description=""))["id"]
            for ext, expected in (("xlsx", "cell"), ("pptx", "slide")):
                original = native_file(ext)
                upload = owner.request.post("/api/projects/" + pid + "/files", multipart={"file": original})
                assert upload.ok
                room = post(owner, base, dict(kind="files", resourceId=upload.json()["id"], version=1, tenant=tenant,
                                              project=project, recipients=["alice"], confirmed=True))
                path = base + "/" + room["id"]
                sessions = [post(p, path + "/session", {})["config"] for p in pages]
                assert sessions[0]["document"]["key"] == sessions[1]["document"]["key"]
                for page, session in zip(pages, sessions):
                    assert session["documentType"] == expected and session["editorConfig"]["mode"] == "edit"
                    assert session["editorConfig"]["coEditing"]["mode"] == "fast"
                    mount(page, origin, docs, session)
                print("PASS", ext, "both real editors ready on a single document key", flush=True)
                version = 1
                for i, page in enumerate(pages):
                    edit(page, ext, i)
                    until = time.monotonic() + 45
                    while time.monotonic() < until:
                        saved = owner.request.get(path).json()
                        assert saved["state"] == "ACTIVE"
                        if (saved["version"] > version and
                                validate(suite["contents"](owner, room["resourceId"], saved["version"]), ext, i + 1)):
                            version = saved["version"]
                            break
                        time.sleep(.5)
                    else:
                        raise AssertionError(f"{ext} lost edits by user {i}")
                for p in pages:
                    p.evaluate("window.editor.destroyEditor()")
                until = time.monotonic() + 35
                while time.monotonic() < until:
                    current = owner.request.get(path).json()
                    if current["generation"] > room["generation"]:
                        break
                    time.sleep(.5)
                assert current["generation"] == room["generation"] + 1
                assert current["version"] >= version and current["state"] == "ACTIVE"
                assert validate(suite["contents"](owner, room["resourceId"], current["version"]), ext, 2)
                assert suite["contents"](owner, room["resourceId"], 1) == original["buffer"]
                post(owner, path + "/close", dict(confirmed=True))
                assert pages[1].request.post(path + "/session", data={}).status == 403
                print("PASS", ext, "both edits preserved, original retained, key rotated, access revoked", flush=True)
            for page in pages:
                page.context.close()


if __name__ == "__main__":
    run(suite["arguments"]())
