"""Verify a private workflow, project review, controlled reuse and forks with two real Studio accounts.

Uses a disposable H2 service and the built Vue app. No enterprise network, model or external write.
"""
import argparse
from pathlib import Path
import runpy
import secrets
import tempfile

from playwright.sync_api import expect, sync_playwright

HERE = Path(__file__).resolve().parent
web = runpy.run_path(str(HERE / "verify-teamops-handoff.py"))
helper = web["helpers"]
button, fits = web["button"], web["fits"]


def verify(browser, dist, port, tenant, project, passwords):
    origin, errors = f"http://127.0.0.1:{port}", []
    lead = web["workbench"](browser, origin, dist, "organizer", passwords[0], 1280, errors)
    member = web["workbench"](browser, origin, dist, "alice", passwords[1], 360, errors)
    content = "按【填写：月份】核实投入。提示差异、逐项列出待确认事项。"
    title = "项目投入差异比对" * 10
    member.goto("/")
    target = member.get_by_label("个人工作目标", exact=True)
    target.fill(content)
    button(member, "常用流程").click()
    mine = member.locator(".tf-drawer:visible .flow")
    button(mine, "保存当前目标").click()
    expect(mine.get_by_label("流程内容", exact=True)).to_have_value(content)
    mine.get_by_label("名称", exact=True).fill(title)
    fits(member)
    button(mine, "保存到我的流程").click()
    expect(mine.locator("h3")).to_have_text(title)
    expect(mine.locator("h3")).to_have_css("font-size", "16px")
    expect(mine.locator("summary")).to_have_css("font-size", "14px")
    expect(button(mine, "提交共享")).to_have_css("font-size", "14px")
    mine.locator("summary").focus()
    member.keyboard.press("Enter")
    expect(mine.locator(".preview")).to_have_text(content)
    assert mine.evaluate("""node => [node, ...node.querySelectorAll('article, h3, .preview, summary, button')]
        .every(el => el.scrollWidth <= el.clientWidth + 1)""")
    button(mine, "提交共享").click()
    expect(mine).to_contain_text("验收项目")
    assert mine.get_by_label("接收项目").input_value() == project
    fits(member)
    button(mine, "确认提交审核").click()
    expect(mine.locator("article")).to_contain_text("待审核")
    mine.get_by_label("查看").select_option("LIBRARY")
    expect(mine).to_contain_text("暂无项目标准")
    print("PASS private save, 360px typography and layout, scoped submission with review required", flush=True)

    lead.goto("/#/team?tenant=" + tenant)
    button(lead, "通知").click()
    lead.locator("button.notice").filter(has_text="流程待审核").click()
    team = lead.locator(".tf-drawer:visible .flow")
    expect(team.locator("article")).to_have_count(1)
    expect(button(team, "查看全部待我审核")).to_be_visible()
    button(team, "审核发布").click()
    expect(team.locator(".preview")).to_have_text(content)
    fits(lead)
    button(team, "确认审核发布").click()
    expect(team).to_contain_text("已发布为项目标准")
    lead.keyboard.press("Escape")
    expect(team).not_to_be_visible()
    button(lead.get_by_role("navigation", name="团队工作台"), "项目").click()
    button(lead, "项目方法库").click()
    button(lead, "项目标准流程").click()
    expect(team.locator("article")).to_contain_text("第 1 版")
    button(team, "存为个人副本").click()
    expect(team).to_contain_text("基于项目标准第 1 版")
    button(team, "编辑").click()
    team.get_by_label("流程内容", exact=True).fill("负责人私有修改")
    button(team, "保存到我的流程").click()
    expect(team).to_contain_text("已保存到我的流程")
    print("PASS manager approval, versioned project standard and editable private fork at 1280px", flush=True)

    member.reload()
    target.fill("")
    button(member, "常用流程").click()
    mine.get_by_label("查看").select_option("LIBRARY")
    button(mine, "用作草稿").click()
    expect(mine.locator(".preview")).to_have_text(content)
    month = mine.get_by_label("月份", exact=True)
    expect(button(mine, "确认用作草稿")).to_be_disabled()
    month.fill("九月")
    fits(member)
    button(mine, "确认用作草稿").click()
    expect(target).to_have_value(content.replace("【填写：月份】", "九月"))
    team.get_by_label("查看").select_option("LIBRARY")
    team.locator("summary").click()
    expect(team).to_contain_text("用作草稿 1 次")
    expect(team).to_contain_text("保存副本 1 次")
    assert "九月" not in team.inner_text()
    member.goto("/#/team?tenant=" + tenant)
    button(member, "通知").click()
    member.locator("button.notice").filter(has_text="流程已发布").click()
    expect(mine.locator("article")).to_contain_text("第 1 版")
    expect(button(mine, "查看全部版本记录")).to_be_visible()
    fits(member)
    assert not errors, errors
    print("PASS scoped in-app notification to reviewer and author without sending content externally", flush=True)
    print("PASS private slot substitution, unmodified edition, use and fork counters, no automatic execution", flush=True)
    button(mine, "用作草稿").click()
    month.fill("十二月")
    button(team, "撤回").click()
    button(team, "确认撤回").click()
    expect(team).to_contain_text("已撤回该版本")
    button(mine, "确认用作草稿").click()
    expect(mine.get_by_role("alert")).to_be_visible()
    team.get_by_label("查看").select_option("MINE")
    expect(team).to_contain_text("暂无我的流程")
    assert not errors, errors
    print("PASS withdrawn version blocked from old tab and restricted derivative no longer available", flush=True)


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
    with tempfile.TemporaryDirectory(prefix="teamops-flows-") as tmp:
        with helper["backend"](args.java, args.jar.resolve(), Path(tmp), passwords[0]) as port:
            tenant, project = helper["bootstrap"](port, *passwords)
            with sync_playwright() as pw:
                browser = pw.chromium.launch(executable_path=args.chromium)
                try:
                    verify(browser, args.dist.resolve(), port, tenant, project, passwords)
                finally:
                    browser.close()


if __name__ == "__main__":
    main()
