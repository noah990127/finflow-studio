"""Real Chromium, Java, TLS bridge and disposable project rows. No enterprise credentials."""
import argparse
import os
from pathlib import Path
import runpy
import secrets
import tempfile

from playwright.sync_api import expect, sync_playwright
from teamops_bridge.v1 import Adapter

HERE = Path(__file__).resolve().parent
devices = runpy.run_path(str(HERE / "verify-teamops-device.py"))
web = devices["web"]
support = web["helpers"]
button = web["button"]


def verify(args, pin, origin, tenant, project, passwords, adapter):
    errors = []
    with sync_playwright() as pw, pw.chromium.launch(executable_path=args.chromium,
            args=["--ignore-certificate-errors-spki-list=" + pin]) as browser:
        for name, width, password, heading in (("organizer", 1280, passwords[0], "团队进展"),
                                                ("alice", 360, passwords[1], "团队任务")):
            page = web["workbench"](browser, origin, args.dist.resolve(), name, password, width, errors)
            page.goto("/#/team?tenant="+tenant)
            nav = page.get_by_role("navigation", name="团队工作台")
            expect(page.locator("main h1")).to_have_text(heading)
            manager = name == "organizer"
            home = "今日" if manager else "团队任务"
            expect(nav.get_by_role("button")).to_have_count(4 if manager else 3)
            for label in (home, "项目", "会议"):
                expect(button(nav, label)).to_be_visible()
            expect(button(nav, home)).to_have_attribute("aria-current", "page")
            expect(button(nav, "团队分工")).to_have_count(1 if manager else 0)
            assert nav.evaluate("e => e.scrollWidth <= e.clientWidth+1")
            if args.screenshots:
                page.screenshot(path=args.screenshots / f"menu-{width}.png")
            expect(button(page, "查看我的任务")).to_have_count(0)
            expect(button(page, "查看团队任务")).to_have_count(0)
            if manager:
                button(nav, "团队分工").click()
                expect(page.locator("main h1")).to_have_text("团队分工")
            else:
                expect(page.get_by_test_id("team-tasks-home")).to_be_visible()
                button(page, "决策记录").click()
                expect(page.locator("main h1")).to_have_text("决策记录")
                expect(button(nav, home)).to_have_attribute("aria-current", "page")
            button(nav, "项目").focus()
            page.keyboard.press("Enter")
            button(page, "项目方法库").click()
            expect(page.locator("main h1")).to_have_text("项目方法库")
            expect(button(nav, "项目")).to_have_attribute("aria-current", "page")
            button(page, "切换组织").click()
            page.get_by_role("menuitem", name="组织与成员", exact=True).click()
            expect(page.locator("main h1")).to_have_text("组织与成员")
            button(page, "返回" + home).click()
            expect(page.locator("main h1")).to_have_text(heading)
            button(page, "决策记录").click()
            expect(page.locator("main h1")).to_have_text("决策记录")
            button(nav, home).click()
            expect(page.locator("main h1")).to_have_text(heading)
            prompt=page.get_by_label("查询团队进展", exact=True)
            prompt.focus()
            shortcut = button(page.get_by_role("group", name="常用问题"), "我的 WeTask 项目")
            expect(shortcut).to_be_visible()
            web["fits"](page)
            with page.expect_response(lambda r:r.url.endswith("/my-wetask-projects")) as query:
                if name == "organizer":
                    prompt.fill("我有哪些wetask项目")
                    prompt.press("Enter")
                else:
                    shortcut.click()
            assert query.value.ok,query.value.status
            def lookup(employee):
                assert employee == ("E1" if name=="organizer" else "E2")
                return employee, [{"key":f"WT-{i}", "name":f"{name} 专属计划 {i}"+("长标题"*20 if i==1 else "")}
                                  for i in range(8)]
            assert adapter.list_projects_once(lookup)
            local=page.get_by_role("region", name="工作台项目", exact=True)
            remote=page.get_by_role("region", name="我的 WeTask 项目", exact=True)
            expect(remote).to_contain_text(name+" 专属计划 1")
            expect(local).to_contain_text("验收项目")
            expect(page.locator(".project-answer")).not_to_contain_text("还没确定")
            button(remote,"显示更多 WeTask 项目").click()
            expect(remote).to_contain_text(name+" 专属计划 7")
            assert remote.evaluate("el => el.scrollWidth <= el.clientWidth+1")
            web["fits"](page)
            field=page.get_by_label("筛选项目名称或编号")
            field.fill("WT-7")
            expect(remote.locator(".project-row")).to_have_count(1)
            field.fill("")
            if args.screenshots:
                page.locator(".project-answer").screenshot(path=args.screenshots / f"projects-{width}.png")
            prompt.fill("那未绑定的呢")
            prompt.press("Enter")
            expect(local).to_contain_text("未绑定 WeTask 的团队项目 0 个")
            expect(remote).to_have_count(0)
            prompt.fill("已绑定的呢")
            prompt.press("Enter")
            expect(local).to_contain_text("验收项目")
            local.get_by_role("link").click()
            expect(page.locator("main h1")).to_have_text("项目")
            assert "project="+project in page.url
            expect(page.locator("main")).to_contain_text("验收项目")
            button(nav,home).click()
            prompt.fill("写一段节日寄语")
            prompt.press("Enter")
            button(page, "转到个人 Agent 处理").click()
            draft = page.get_by_role("dialog", name="转到个人 Agent 处理")
            field = draft.get_by_label("来自团队工作台的问题")
            expect(field).to_have_value("写一段节日寄语")
            assert "寄语" not in page.url
            field.fill("")
            expect(button(draft, "准备个人草稿")).to_be_disabled()
            field.fill("只读项目查询")
            button(draft, "准备个人草稿").click()
            expect(draft).not_to_be_visible(timeout=15000)
            composer = page.get_by_label("向 Agent 发送消息", exact=True)
            expect(composer).to_have_value("只读项目查询", timeout=15000)
            writes = []
            page.on("request", lambda r: writes.append(r.url) if r.method == "POST" else None)
            composer.fill("查一下 We Task 里我参与的项目")
            with page.expect_response(lambda r: r.url.endswith("/my-wetask-projects")) as personal:
                composer.press("Enter")
            if personal.value.json()["state"] == "CHECKING":
                assert adapter.list_projects_once(lookup)
            expect(page.locator(".personal-answer")).to_contain_text(name+" 专属计划 1")
            assert not any("/messages" in url or "/runs" in url for url in writes)
            expect(composer).to_have_value("")
            page.context.close()
            print("PASS",width,"role landing, contextual navigation, keyboard, WeTask, binding follow-up, link, private assistant",flush=True)
        assert not errors, errors


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--java", default="java")
    p.add_argument("--jar", type=Path, default=support["DEFAULT_JAR"])
    p.add_argument("--dist", type=Path, default=HERE.parent / "frontend" / "dist")
    p.add_argument("--chromium")
    p.add_argument("--screenshots",type=Path)
    args=p.parse_args()
    if args.screenshots:
        args.screenshots.mkdir(parents=True,exist_ok=True)
    if not __debug__:
        p.error("Run without -O")
    with tempfile.TemporaryDirectory(prefix="project-questions-") as tmp:
        folder=Path(tmp)
        passwords=[secrets.token_urlsafe(28) for _ in range(2)]
        with support["backend"](args.java,args.jar.resolve(),folder,passwords[0]) as port:
            tenant,project=support["bootstrap"](port,*passwords,auth_timeout=web["test_auth_timeout"]()/1000)
        tokens={p:secrets.token_hex(32) for p in support["PROVIDERS"]}
        policy=support["write_policy"](folder,tenant,project,tokens)
        cert,pin=devices["configure"](folder,None)
        os.environ["NODE_EXTRA_CA_CERTS"]=str(cert)
        with support["backend"](args.java,args.jar.resolve(),folder,passwords[0],policy) as port:
            origin=f"https://127.0.0.1:{port}"
            os.environ.pop("TEAMOPS_BRIDGE_TOKEN_FILE",None)
            os.environ.update(TEAMOPS_BRIDGE_URL=origin,TEAMOPS_BRIDGE_TENANT=tenant,TEAMOPS_BRIDGE_PROVIDER="wetask",
                              TEAMOPS_BRIDGE_TOKEN=tokens["wetask"],TEAMOPS_BRIDGE_CA_FILE=str(cert))
            verify(args, pin, origin, tenant, project, passwords, Adapter(tenant=tenant,provider="wetask"))


if __name__=="__main__":
    main()
