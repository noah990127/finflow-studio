"""Verify manager and staff workflows in the production Vue app against real Java + H2.

Only disposable local users, no enterprise tools or outbound sends. Requires a Java 21
JAR, a built frontend, Python 3.11+ and Playwright Chromium. Optionally capture
the non-sensitive synthetic screens with --screenshots.
"""
import argparse
from datetime import UTC, datetime, timedelta
from pathlib import Path
import runpy
import secrets
import tempfile

from playwright.sync_api import expect, sync_playwright

web = runpy.run_path(str(Path(__file__).resolve().with_name("verify-teamops-handoff.py")))
helper, button = web["helpers"], web["button"]
approved = helper["approved"]


def close(page, dialog):
    page.keyboard.press("Escape")
    expect(dialog).not_to_be_visible()


def fit(page, panel, shots, label):
    web["fits"](page)
    bounds = panel.evaluate("""el => {
        const r = el.getBoundingClientRect();
        return [r.left, r.right, innerWidth, el.clientWidth, el.scrollWidth,
            parseFloat(getComputedStyle(el.querySelector('h2, h3')).fontSize)];
    }""")
    left, right, width, box, content, heading = bounds
    assert left >= -1 and right <= width + 1 and content <= box + 1 and heading >= 16, bounds
    if shots:
        panel.screenshot(path=shots / (label + ".png"), animations="disabled")


def verify(browser, port, passwords, args):
    tenant, project = helper["bootstrap"](port, *passwords, auth_timeout=120)
    admin = helper["Client"](port, auth_timeout=120).login("organizer", passwords[0])
    member = helper["Client"](port, auth_timeout=120).login("alice", passwords[1])
    api, origin = "/api/teamops/" + tenant, f"http://127.0.0.1:{port}"
    team = "/#/team?tenant=" + tenant
    title = "数据交付评审 · 按区域核对回款差异和异常名单"
    created = admin.call(api + "/tasks", approved(title=title, unitId="", projectId=project, owner="alice",
        reviewer="organizer", dueAt=(datetime.now(UTC) + timedelta(days=1)).isoformat(), criteria="回款明细已复核"))["task"]
    path = api + "/tasks/" + created["id"]
    claimed = member.call(path + "/actions", approved(action="CLAIM", version=created["version"]))["task"]
    work = member.call(path + "/actions", approved(action="PROGRESS", version=claimed["version"],
        note="已完成三地核验，华南数据待确认", progress=68))["task"]
    member.call(api + "/workload", expect=403)
    assert admin.call(api + "/workload")["summary"]["open"] == 1
    errors = []
    lead, staff = [web["workbench"](browser, origin, args.dist.resolve(), name, secret, width, errors)
                   for name, secret, width in zip(("organizer","alice"), passwords, (1340,360))]
    for view in (lead, staff):
        view.set_default_timeout(40000)
        view.set_default_navigation_timeout(120000)
    lead.goto(team)
    panel = lead.locator("section.workload")
    expect(panel).to_contain_text(title)
    expect(panel).to_contain_text("68%")
    expect(panel).to_contain_text("未见在手任务")
    scope = panel.get_by_label("分工统计范围")
    scope.focus()
    expect(scope).to_be_focused()
    lead.keyboard.press("Tab")
    expect(button(panel,"团队周报")).to_be_focused()
    fit(lead,panel,args.screenshots,"manager")
    scope.select_option("p:"+project)
    person = panel.locator("button.person").filter(has_text="陈静")
    person.click()
    expect(person).to_have_attribute("aria-pressed","true")
    expect(button(panel,"安排新任务")).to_be_visible()
    lead.set_viewport_size({"width":360,"height":840})
    fit(lead,panel,args.screenshots,"manager-mobile")
    button(panel,"安排新任务").click()
    form = lead.get_by_role("dialog",name="安排任务",exact=True)
    expect(form).to_contain_text("陈静")
    expect(form).to_contain_text("验收项目")
    close(lead,form)
    lead.set_viewport_size({"width":1340,"height":930})
    prompt = lead.get_by_label("查询团队进展",exact=True)
    prompt.fill("谁有空接手？")
    prompt.press("Enter")
    expect(panel.get_by_label("成员排序")).to_have_value("less")
    expect(panel.locator("button.person").first).to_contain_text("未见在手任务")
    print("PASS management scope, private staff boundary, roster, named assignment, mobile and chat",flush=True)

    person.click()
    expect(person).to_have_attribute("aria-pressed","true")
    button(panel,"催办").click()
    detail = lead.get_by_role("dialog",name="任务详情",exact=True)
    ask = detail.get_by_label("催办说明",exact=True)
    expect(ask).to_be_visible()
    assert admin.call(path)["task"]["version"] == work["version"]
    ask.fill("请反馈华南数据差异，需要协调哪些资源？")
    button(detail,"确认催办").click()
    expect(detail).to_contain_text("已提醒负责人跟进")
    after = admin.call(path)
    assert after["task"]["progress"] == 68 and after["task"]["updatedAt"] == work["updatedAt"]
    assert sum(a["action"]=="REMIND" for a in after["history"]) == 1
    close(lead,detail)
    staff.goto(team)
    expect(staff.locator("section.workload")).to_have_count(0)
    button(staff,"反馈困难 · "+title).click()
    editor = staff.get_by_role("dialog",name="任务详情",exact=True)
    expect(editor).to_contain_text("确认后任务将标为阻塞")
    editor.get_by_label("遇到什么困难，需要谁协助？").fill("华南分区缺少财务复核人，请协调同事")
    button(editor,"确认上报阻塞").click()
    expect(editor).to_contain_text("已阻塞 · 已保存")
    close(staff,editor)
    expect(panel).to_contain_text("华南分区缺少财务复核人")
    button(panel,"回复求助").click()
    detail.get_by_label("协调意见",exact=True).fill("已协调财务同事，下午三点共同核对原表。")
    button(detail,"确认协调意见").click()
    expect(detail).to_contain_text("协调意见已通知负责人")
    close(lead,detail)
    assert admin.call(api + "/workload")["summary"]["feedback"] == 0
    latest = member.call(path)
    assert latest["task"]["status"] == "BLOCKED"
    assert any(h["action"]=="GUIDANCE" and "共同核对" in h["note"] for h in latest["history"])
    member.call(path + "/actions", approved(action="RESUME",version=latest["task"]["version"]))
    expect(panel.locator(".metrics [data-kind=NEEDS_HELP] strong")).to_have_text("0")
    expect(panel).to_contain_text("已解除阻塞，继续执行。")
    expect(panel).not_to_contain_text("华南分区缺少财务复核人")
    print("PASS manual reminder confirmation, staff issue, live update, guidance and owner-only recovery",flush=True)
    prompt.fill("生成周报")
    prompt.press("Enter")
    report = lead.locator(".work-report")
    expect(report).to_contain_text("周报")
    expect(report).to_contain_text(title)
    expect(report).to_contain_text("已解除阻塞，继续执行。")
    expect(report).not_to_contain_text("华南分区缺少财务复核人")
    fit(lead,report,args.screenshots,"weekly")
    lead.set_viewport_size({"width":360,"height":840})
    fit(lead,report,args.screenshots,"weekly-mobile")
    with lead.expect_download() as download:
        button(report,"下载简报").click()
    html = download.value.path().read_text(encoding="utf-8")
    assert title in html and created["id"] in html and "<script" not in html.lower()
    assert "华南分区缺少财务复核人" not in html and "已解除阻塞，继续执行。" in html
    report.get_by_title("核对原任务 · "+title,exact=True).first.click()
    expect(detail).to_contain_text(title)
    web["fits"](lead)
    assert not errors,errors
    print("PASS weekly report in chat, source navigation, printable HTML and 360px layout",flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar",type=Path,default=helper["DEFAULT_JAR"])
    parser.add_argument("--java",default="java")
    parser.add_argument("--dist",type=Path,default=Path(__file__).resolve().parents[1]/"frontend/dist")
    parser.add_argument("--chromium")
    parser.add_argument("--screenshots",type=Path)
    args = parser.parse_args()
    if not __debug__ or not args.jar.is_file() or not (args.dist / "index.html").is_file():
        parser.error("Build the backend and web client and run without -O")
    if args.screenshots:
        args.screenshots.mkdir(parents=True,exist_ok=True)
    passwords = [secrets.token_urlsafe(32) for _ in range(2)]
    expect.set_options(timeout=40000)
    with tempfile.TemporaryDirectory(prefix="teamops-load-") as root:
        with helper["backend"](args.java,args.jar.resolve(),Path(root),passwords[0]) as port,sync_playwright() as pw:
            with pw.chromium.launch(executable_path=args.chromium) as browser:
                verify(browser,port,passwords,args)


if __name__ == "__main__":
    main()
