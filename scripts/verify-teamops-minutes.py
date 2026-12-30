"""Check Studio minutes, cited evidence, and the approved Outlook payload on loopback.

Uses only a disposable H2 database, synthetic users and .example addresses. The bridge
receives a job for verification only. No email provider, desktop CLI or external site is used.
"""
import argparse
from hashlib import sha256
import json
from pathlib import Path
import runpy
import secrets
import tempfile
from uuid import uuid4

from playwright.sync_api import expect, sync_playwright

HERE = Path(__file__).resolve().parent
web = runpy.run_path(str(HERE / "verify-teamops-handoff.py"))
helper = web["helpers"]
button, fits = web["button"], web["fits"]


def write_policy(work, tenant, token):
    policy = {"outlookToken":token, "outlookMinutesAttachment":True, "people":{
        "organizer":{"employeeId":"E1","email":"organizer@corp.example"},
        "alice":{"employeeId":"E2","email":"alice@corp.example"},
    }}
    path = work / "minutes-connectors.json"
    path.write_text(json.dumps({"tenants":{tenant:policy}}), encoding="utf-8")
    path.chmod(0o600)
    return path


def verify(browser, dist, port, passwords, tenant, project, token):
    expect.set_options(timeout=25000)
    base = "/api/teamops/" + tenant
    admin = helper["Client"](port, auth_timeout=120).login("organizer", passwords[0])
    attendee = helper["Client"](port, auth_timeout=120).login("alice", passwords[1])
    bridge = helper["Client"](port, "/internal/teamops/" + tenant + "/outlook", token)
    subject = "多项目联合评审" + "交付验收范围及里程碑核对" * 6
    decision = "决策：分两批发布。"
    transcript = "\n".join(["[00:00:12] 主持人：" + decision,
                            "事实：第一轮通过率 98%。", "风险：等待供应商的正式回执。",
                            "待确认：最终复核窗口。", "意见：可以优先覆盖移动端。",
                            "议题：阶段验收。", "参与人：这句原始笔记不进入邮件。"])
    draft = admin.call(base + "/meetings", dict(requestId=str(uuid4()), timeZone="Asia/Shanghai", title=subject,
                       projectId=project, unitId="", participants=["alice"], text=transcript, allowModel=False))
    target = base + "/connectors/outlook/" + draft["id"]
    assert not admin.call(target)["canSend"]
    assert not attendee.call(base + "/meetings")["items"]
    assert draft["minuteSources"]["decisions"] == [draft["segments"][0]["id"]]
    assert bridge.call("/claim", {})["job"] is None
    errors = []
    page = web["workbench"](browser, f"http://127.0.0.1:{port}", dist.resolve(), "organizer", passwords[0], 1360, errors)
    page.set_default_navigation_timeout(120000)
    page.goto("/#/team?tenant=" + tenant)
    button(page.get_by_role("navigation", name="团队工作台"), "会议").click()
    record = page.locator(".meeting-content")
    anchor = button(record, "会议决策第1项，查看原文第1段")
    expect(anchor).to_be_visible()
    expect(record.locator(".minute-list section").first).to_contain_text(decision)
    for width in (1360, 360):
        page.set_viewport_size(dict(width=width, height=820))
        fits(page)
        anchor.focus()
        expect(anchor).to_be_focused()
        anchor.press("Enter")
        expect(record.locator(".segment.highlight")).to_be_focused()
        expect(record.locator(".segment.highlight")).to_contain_text(decision)
        assert record.locator(".minute-list").evaluate("el => el.scrollWidth <= el.clientWidth + 1")
        assert anchor.evaluate("el => getComputedStyle(el).fontSize") == "14px"
        assert record.locator(".minute-list li span").first.evaluate("el => getComputedStyle(el).fontSize") == "14px"
        assert record.locator("h3").first.evaluate("el => getComputedStyle(el).fontSize") == "16px"
    print("PASS private draft, keyboard source navigation, headings and responsive transcript", flush=True)
    button(record, "确认并发布").click()
    button(page.locator(".el-message-box"), "确认发布").click()
    mail = button(record, "用 Outlook 发送")
    expect(mail).to_be_enabled()
    assert not attendee.call(target)["canSend"]
    plan = admin.call(target)
    body = plan["body"]
    assert plan["canSend"] and "这句原始笔记" not in body and "Asia/Shanghai" in body
    assert plan["recipients"] == ["alice@corp.example"]
    assert "讨论意见（非决议）" in body and body.index(decision) < body.index("【风险与阻塞】")
    assert plan["attachment"]["sha256"] == sha256(body.encode("utf-8")).hexdigest()
    assert plan["attachment"]["size"] == len(body.encode("utf-8"))
    mail.click()
    dialog = page.get_by_role("dialog", name="核对 Outlook 邮件")
    preview = dialog.get_by_role("document", name="待发送邮件正文")
    expect(preview).to_be_visible()
    for width in (360, 1360):
        page.set_viewport_size(dict(width=width,height=820))
        assert preview.text_content() == body
        assert preview.evaluate("el => el.scrollWidth <= el.clientWidth + 1")
        assert dialog.evaluate("el => el.scrollWidth <= el.clientWidth + 1")
        fits(page)
    assert bridge.call("/claim", {})["job"] is None
    button(dialog, "确认发送").click()
    expect(dialog).to_be_hidden()
    job = bridge.call("/claim", {})["job"]
    assert job["idempotencyKey"] == plan["fingerprint"] and job["version"] == plan["version"]
    payload = job["payload"]
    for key in ("recipients","subject","body","attachment"):
        assert payload[key] == plan[key], key
    assert bridge.call("/claim", {})["job"] is None
    assert not errors, errors
    print("PASS host-only approval, exact mail text, recipients, attachment, fingerprint and single lease",flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", default="java")
    parser.add_argument("--jar", type=Path, default=helper["DEFAULT_JAR"])
    parser.add_argument("--dist", type=Path, default=HERE.parent / "frontend" / "dist")
    parser.add_argument("--chromium")
    args = parser.parse_args()
    if not __debug__ or not args.jar.is_file() or not (args.dist / "index.html").is_file():
        parser.error("Build the backend and frontend and run without -O")
    passwords = [secrets.token_urlsafe(32) for _ in range(2)]
    token = secrets.token_hex(32)
    with tempfile.TemporaryDirectory(prefix="teamops-minutes-") as tmp:
        work = Path(tmp)
        with helper["backend"](args.java, args.jar.resolve(), work, passwords[0]) as port:
            tenant, project = helper["bootstrap"](port,*passwords,auth_timeout=120)
        policy = write_policy(work,tenant,token)
        with helper["backend"](args.java,args.jar.resolve(),work,passwords[0],policy) as port:
            with sync_playwright() as pw, pw.chromium.launch(executable_path=args.chromium) as browser:
                verify(browser,args.dist,port,passwords,tenant,project,token)


if __name__ == "__main__":
    main()
