"""Check configured account links in the built personal and team UIs.

Java 21, an application JAR, a production frontend build and Playwright Chromium
are required. The server and database are disposable. External requests are blocked.
"""
import argparse
import json
from pathlib import Path
import runpy
import secrets
import tempfile
from urllib.parse import urlsplit

from playwright.sync_api import expect, sync_playwright

HERE = Path(__file__).resolve().parent
web = runpy.run_path(str(HERE / "verify-teamops-handoff.py"))
helper = web["helpers"]
ROUTE = "/api/auth/company-portals"
PORTALS = (
    ("wetask", "管理 WeTask 授权", "https://tasks.enterprise.example:8443/user/permissions"),
    ("outlook", "管理 Outlook 授权", "https://mail.enterprise.example/settings"),
    ("welinkHelp", "WeLink 本机助手帮助", "https://very-long-company-documentation-host-name.enterprise.example/web/guide"),
)
LINKS = {key: url for key, _, url in PORTALS}


def examine(page, team, width, tenant, screenshots):
    label = ("team" if team else "personal") + "-" + str(width)
    page.goto("/#/team?tenant=" + tenant if team else "/")
    if team:
        account = web["button"](page, "账号与隐私")
    else:
        sidebar = page.locator(".project-shell")
        expect(sidebar).to_be_visible()
        expect(page.get_by_label("个人工作目标", exact=True)).to_be_visible()
        expect(page.locator(".project-manager-panel")).to_have_count(0)
        account = sidebar.locator('button[title="账号与隐私"]:visible, button[aria-label="账号与隐私"]:visible')
        if width == 360 and not account.count():
            web["button"](page, "项目导航").click()
    expect(account).to_be_visible()
    with page.expect_response(lambda response: urlsplit(response.url).path == ROUTE) as info:
        account.click()
    response = info.value
    assert response.status == 200 and response.json() == LINKS
    assert "no-store" in response.headers.get("cache-control", "")
    dialog = page.get_by_role("dialog", name="账号与隐私", exact=True)
    portals = dialog.get_by_role("region", name="企业服务", exact=True)
    expect(portals).to_be_visible()
    expect(portals.get_by_role("link")).to_have_count(len(PORTALS))
    expect(portals).to_contain_text("授权状态请在对应服务中核实")
    prior = web["button"](dialog, "更新密码")
    expect(prior).to_be_enabled()
    prior.focus()
    for _, title, url in PORTALS:
        page.keyboard.press("Tab")
        link = portals.get_by_role("link", name=title + " " + urlsplit(url).netloc, exact=True)
        expect(link).to_be_visible()
        expect(link).to_be_focused()
        expect(link).to_be_in_viewport()
        expect(link).to_have_attribute("href", url)
        expect(link).to_have_attribute("target", "_blank")
        expect(link).to_have_attribute("referrerpolicy", "no-referrer")
        assert set(link.get_attribute("rel").split()) == {"noopener", "noreferrer"}
        assert link.evaluate("""el => {
            const b = el.getBoundingClientRect()
            return el.matches(':focus-visible') && parseFloat(getComputedStyle(el).fontSize) >= 14 &&
              b.height >= 36 && b.left >= 0 && b.right <= innerWidth + 1
        }"""), label
    assert dialog.evaluate("""el => [document.documentElement, el, ...el.querySelectorAll('.portals, .portals a')]
        .every(node => node.scrollWidth <= node.clientWidth + 1)"""), label + " horizontal overflow"
    if screenshots:
        page.screenshot(path=screenshots / (label + ".png"))
    page.keyboard.press("Escape")
    expect(dialog).not_to_be_visible()
    print("PASS", label, "authenticated portals, Tab order, link policy and layout", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, default=helper["DEFAULT_JAR"])
    parser.add_argument("--java", default="java")
    parser.add_argument("--dist", type=Path, default=HERE.parent / "frontend" / "dist")
    parser.add_argument("--chromium")
    parser.add_argument("--screenshots", type=Path)
    args = parser.parse_args()
    if not __debug__ or not args.jar.is_file() or not (args.dist / "index.html").is_file():
        parser.error("Build Java and the frontend first. Run without -O.")
    if args.screenshots:
        args.screenshots.mkdir(parents=True, exist_ok=True)
    expect.set_options(timeout=10000)
    with tempfile.TemporaryDirectory(prefix="company-portals-") as directory:
        work = Path(directory).resolve()
        portals = work / "portals.json"
        portals.write_text(json.dumps(dict(version=1, links=LINKS)), encoding="utf-8")
        (work / "application.properties").write_text(
            "FINFLOW_COMPANY_PORTALS_FILE=" + portals.as_posix() + "\n", encoding="utf-8")
        passwords = [secrets.token_urlsafe(32) for _ in range(2)]
        with helper["backend"](args.java, args.jar.resolve(), work, passwords[0]) as port, sync_playwright() as pw:
            helper["Client"](port).call(ROUTE, expect=401)
            tenant, _ = helper["bootstrap"](port, *passwords)
            print("PASS signed-out portal request denied", flush=True)
            origin = f"http://127.0.0.1:{port}"
            errors = []
            with pw.chromium.launch(executable_path=args.chromium) as browser:
                for width in (1280, 360):
                    page = web["workbench"](browser, origin, args.dist.resolve(), "alice", passwords[1], width, errors)
                    external = []
                    page.context.on("request", lambda req: external.append(True) if req.url.startswith("https:") else None)
                    try:
                        for team in (True, False):
                            examine(page, team, width, tenant, args.screenshots)
                            assert len(page.context.pages) == 1 and not external and not errors, errors
                    except Exception:
                        if args.screenshots:
                            page.screenshot(path=args.screenshots / f"failure-{width}.png")
                        raise
                    finally:
                        page.context.close()


if __name__ == "__main__":
    main()
