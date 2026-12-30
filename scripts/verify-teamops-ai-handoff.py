"""Exercise the owner-only team brief through a packaged application and real Chromium.

Only loopback, disposable accounts and a temporary H2 service. Does not start an AI
run, connect to an enterprise model or send a message. Requires JDK 21, built Vue,
Python 3.11+ and Playwright Chromium.
"""
import argparse
from datetime import UTC, datetime, timedelta
from pathlib import Path
import runpy
import secrets
import tempfile
from urllib.parse import urlsplit

from playwright.sync_api import expect, sync_playwright

web = runpy.run_path(str(Path(__file__).resolve().with_name("verify-teamops-handoff.py")))
helper, button = web["helpers"], web["button"]
approved = helper["approved"]


def dialog(page, name):
    return page.get_by_role("dialog", name=name, exact=True)


def check_size(page, desk, width):
    page.set_viewport_size({"width": width, "height": 840})
    web["fits"](page)
    bounds = desk.evaluate("""el => {
        const b = el.getBoundingClientRect()
        return [b.left, b.right, innerWidth, ...['.pane','.handoff','.handoff details'].map(s=>{
            const n=el.querySelector(s)
            return n.scrollWidth - n.clientWidth
        }), parseFloat(getComputedStyle(el.querySelector('.handoff summary')).fontSize)]
    }""")
    left, right, screen, pane, card, details, font = bounds
    assert left >= -1 and right <= screen + 1 and max(pane, card, details) <= 1 and font >= 14, bounds


def verify(browser, port, passwords, args):
    tenant, _ = helper["bootstrap"](port, *passwords, auth_timeout=120)
    admin = helper["Client"](port, auth_timeout=120).login("organizer", passwords[0])
    owner = helper["Client"](port, auth_timeout=120).login("alice", passwords[1])
    api = "/api/teamops/" + tenant
    project = admin.call(api + "/projects", approved(name="委派验收", owner="organizer", memberIds=["alice"],
        goal="按区域核实差异，并按项目统一的核算标准复核本期回款。"))["id"]
    title = "按区域核对月末报表"
    task = admin.call(api + "/tasks", approved(title=title, criteria="汇总差异清单，保留核验记录。",
        owner="alice", reviewer="organizer", projectId=project,
        dueAt=(datetime.now(UTC) + timedelta(days=2)).isoformat()))["task"]
    path = api + "/tasks/" + task["id"]
    current = owner.call(path + "/actions", approved(action="CLAIM", version=task["version"]))["task"]
    current = owner.call(path + "/actions", approved(action="PROGRESS", version=current["version"],
        progress=62, note="陈静已核对华东数据，华南差异等财务复核。" + "核对结果记录在区域台账中。" * 4))["task"]
    preview = path + "/crew-handoff?version=" + str(current["version"])
    admin.call(preview, expect=403)
    errors, reads, runs = [], [], []
    page = web["workbench"](browser, f"http://127.0.0.1:{port}", args.dist.resolve(),
                            "alice", passwords[1], 1320, errors)

    def monitor(req):
        endpoint = urlsplit(req.url).path
        if endpoint.endswith("/crew-handoff"):
            reads.append(endpoint)
        if endpoint.endswith("/crew-runs") and req.method == "POST":
            runs.append(endpoint)

    page.on("request", monitor)
    page.set_default_timeout(45000)
    page.set_default_navigation_timeout(120000)
    page.goto("/#/team?tenant=" + tenant + "&task=" + task["id"])
    detail = dialog(page, "任务详情")
    expect(detail).to_contain_text(title)
    button(detail, "委派 AI 成员").click()
    picker = dialog(page, "AI 成员")
    button(picker, "自定义成员").click()
    picker.get_by_label("成员名称", exact=True).fill("差额核对助理")
    picker.get_by_label("职责", exact=True).fill("汇总差异清单，逐一核对资金与核算口径。")
    button(picker, "保存并选中").click()
    button(picker, "使用所选成员").click()
    desk = dialog(page, "AI 成员协作")
    auto = desk.get_by_label("自动提交验收", exact=True)
    grant = desk.get_by_label("带上项目依据", exact=True)
    expect(grant).not_to_be_checked()
    expect(auto).not_to_be_checked()
    assert not reads and not runs
    auto.check()
    grant.focus()
    expect(grant).to_be_focused()
    grant.press("Space")
    card = desk.locator(".handoff")
    expect(card).to_contain_text("脱敏依据")
    expect(auto).to_have_count(0)
    grant.press("Tab")
    summary = card.locator("summary")
    expect(summary).to_be_focused()
    summary.press("Enter")
    expect(card).to_contain_text("已核对华东数据")
    expect(card).to_contain_text("按区域核实差异")
    expect(card).not_to_contain_text("陈静")
    expect(card).not_to_contain_text("alice")
    for width in (1320, 360):
        check_size(page, desk, width)
    assert len(reads) == 1 and not runs
    button(card, "重新读取依据").click()
    expect(card).to_contain_text("脱敏依据")
    assert len(reads) == 2
    grant.uncheck()
    expect(card).to_have_count(0)
    expect(auto).not_to_be_checked()
    assert not runs and not errors, (runs, errors)
    assert owner.call(path)["task"]["version"] == current["version"]
    print("PASS scoped owner, preview redaction, fresh evidence, manual review, keyboard, 360/1320 and zero model runs", flush=True)

    # A clear task must retain its existing fast path. A second, vague task can use
    # the very same saved member but must not auto-run or silently gain submission.
    ambiguous = admin.call(api + "/tasks", approved(title="这个尽快弄好，发一下", criteria="搞定就行",
        owner="alice", reviewer="organizer", projectId=project,
        dueAt=(datetime.now(UTC) + timedelta(days=2)).isoformat()))["task"]
    unclear_path = api + "/tasks/" + ambiguous["id"]
    claimed = owner.call(unclear_path + "/actions",
                         approved(action="CLAIM", version=ambiguous["version"]))["task"]
    page.goto("about:blank")
    page.goto("/#/team?tenant=" + tenant + "&task=" + ambiguous["id"])
    expect(detail).to_contain_text(ambiguous["title"])
    button(detail, "委派 AI 成员").click()
    pick = button(picker, "选择 差额核对助理")
    expect(pick).to_be_visible()
    expect(picker.get_by_text("本次直接准备成果", exact=False)).to_have_count(0)
    pick.click()
    button(picker, "使用所选成员").click()
    brief = desk.locator(".crew-brief")
    start = button(desk, "开始协作")
    expect(brief).to_have_attribute("data-state", "missing")
    expect(start).to_be_disabled()
    expect(auto).to_have_count(0)
    request = desk.get_by_label("协作任务", exact=True)
    request.focus()
    expect(request).to_be_focused()
    web["fits"](page)
    request.fill("整理本周采购差异表，列出每笔订单、负责人和缺口")
    expect(brief).to_have_attribute("data-state", "review")
    expect(start).to_be_enabled()
    expect(auto).to_have_count(0)
    web["fits"](page)
    assert owner.call(unclear_path)["task"]["version"] == claimed["version"]
    assert not runs and not errors, (runs, errors)
    print("PASS unclear delegation stopped, targeted clarification on mobile, draft-only mode and unchanged team task")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, default=helper["DEFAULT_JAR"])
    parser.add_argument("--java", default="java")
    parser.add_argument("--dist", type=Path, default=Path(__file__).resolve().parents[1] / "frontend/dist")
    parser.add_argument("--chromium")
    args = parser.parse_args()
    if not __debug__ or not args.jar.is_file() or not (args.dist / "index.html").is_file():
        parser.error("Build Java and Web first and run without -O")
    passwords = [secrets.token_urlsafe(32) for _ in range(2)]
    expect.set_options(timeout=45000)
    with tempfile.TemporaryDirectory(prefix="teamops-ai-handoff-") as root:
        with helper["backend"](args.java, args.jar.resolve(), Path(root), passwords[0]) as port, sync_playwright() as pw:
            with pw.chromium.launch(executable_path=args.chromium) as browser:
                verify(browser, port, passwords, args)


if __name__ == "__main__":
    main()
