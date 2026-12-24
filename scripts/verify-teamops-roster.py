"""Exercise spreadsheet enrollment using real accounts, the built UI, H2 and Chromium.

Run with Python 3.11+, Playwright, Java 21 and packaged backend/frontend artifacts.
"""
import argparse
from pathlib import Path
import runpy
import secrets
import tempfile

from playwright.sync_api import expect, sync_playwright

HERE = Path(__file__).resolve().parent
web = runpy.run_path(str(HERE / "verify-teamops-handoff.py"))
helper, button = web["helpers"], web["button"]


def verify(browser, port, password, dist):
    admin = helper["Client"](port).login("organizer", password)
    tenant = admin.call("/api/teamops/tenants", helper["approved"](name="新团队"))["id"]
    base = "/api/teamops/" + tenant
    users = {user: secrets.token_urlsafe(32) for user in ("alice", "bob")}
    for user, secret in users.items():
        invite = admin.call("/api/auth/invitations", dict(username=user, reset=False))
        helper["Client"](port).call("/api/auth/accept-invite", dict(token=invite["token"], password=secret))
    origin, errors = f"http://127.0.0.1:{port}", []
    page = web["workbench"](browser, origin, dist, "organizer", password, 1280, errors)
    page.goto("/#/team?tenant=" + tenant)
    button(page.get_by_role("navigation", name="团队工作台"), "更多").click()
    button(page.get_by_role("navigation", name="团队工作台"), "组织").click()
    button(page.locator(".people"), "添加成员").click()
    button(page.get_by_role("dialog", name="添加成员", exact=True), "批量添加").click()
    dialog = page.get_by_role("dialog", name="批量添加成员", exact=True)
    field = dialog.get_by_label("成员名单")
    sent = []
    page.on("request", lambda r: sent.append(r.url) if "/members/batch/" in r.url else None)
    field.fill("账号\t密码\nalice\tinvalid")
    button(dialog, "核对名单").click()
    expect(dialog.get_by_role("alert")).to_contain_text("移除密码")
    assert not sent
    field.fill("姓名\t账号\n陈静\talice\n\n未注册\tmissing-user")
    button(dialog, "核对名单").click()
    button(dialog, "定位第 4 行").click()
    expect(field).to_be_focused()
    assert field.evaluate("el => el.value.slice(el.selectionStart, el.selectionEnd)") == "未注册\tmissing-user"
    assert len(admin.call(base + "/directory")["members"]) == 1
    web["fits"](page)
    print("PASS blocked sensitive header locally, located missing account on original line, no writes", flush=True)

    page.set_viewport_size({"width": 360, "height": 840})
    rows = "姓名\t账号\t上级账号\t岗位\n陈静\talice\tbob\t项目经理\n李工\tbob\n已有\torganizer\n李工\tbob"
    field.fill(rows)
    details = dialog.locator("details").filter(has_text="从表格复制")
    details.locator("summary").click()
    expect(details).to_contain_text("同名部门")
    for locator in (field, details.locator("summary"), button(dialog, "核对名单")):
        assert locator.evaluate("el => getComputedStyle(el).fontSize") == "14px"
    expect(dialog).to_contain_text("已跳过 2 行")
    web["fits"](page)
    button(dialog, "核对名单").click()
    expect(dialog).to_contain_text("汇报给 bob")
    expect(dialog).to_contain_text("普通成员")
    assert len(admin.call(base + "/directory")["members"]) == 1
    button(dialog, "返回修改").click()
    expect(field).to_have_value(rows)
    web["fits"](page)
    button(dialog, "核对名单").click()
    confirm = button(dialog, "确认添加 2 人")
    expect(confirm).to_be_visible()
    web["fits"](page)
    with page.expect_response(lambda r: r.url.endswith("/members/batch/confirm")) as saved:
        confirm.click()
    assert saved.value.ok and saved.value.json()["count"] == 2
    expect(dialog).not_to_be_visible()
    expect(page.locator(".people")).to_contain_text("陈静")
    members = {m["username"]: m for m in admin.call(base + "/directory")["members"]}
    assert set(members) == {"organizer", "alice", "bob"}
    assert members["organizer"]["role"] == "ADMIN" and members["organizer"]["displayName"] == "organizer"
    assert all(members[name]["role"] == "MEMBER" for name in users)
    assert members["alice"]["manager"] == "bob"
    assert sum(url.endswith("/confirm") for url in sent) == 1
    assert not errors, errors
    print("PASS mobile preview, return to edit, skip duplicate and existing member, one atomic ordinary-member enrollment", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", default="java")
    parser.add_argument("--jar", type=Path, default=helper["DEFAULT_JAR"])
    parser.add_argument("--dist", type=Path, default=HERE.parent / "frontend" / "dist")
    parser.add_argument("--chromium")
    args = parser.parse_args()
    if not __debug__ or not args.jar.is_file() or not (args.dist / "index.html").is_file():
        parser.error("Build the backend JAR and frontend first, then run without -O")
    password = secrets.token_urlsafe(32)
    with tempfile.TemporaryDirectory(prefix="teamops-roster-") as tmp:
        with helper["backend"](args.java, args.jar.resolve(), Path(tmp), password) as port, sync_playwright() as pw:
            with pw.chromium.launch(executable_path=args.chromium) as browser:
                verify(browser, port, password, args.dist.resolve())


if __name__ == "__main__":
    main()
