"""Real goal -> tasks -> personal workbench -> review -> method -> new plan.

Build the application first. Requires Python 3.11+, Playwright and a Chromium browser.
--model-worker-port and --model-endpoint opt into real inference on synthetic inputs.
No external software connector or production data is used.
"""
import argparse
from pathlib import Path
import runpy
import secrets
import tempfile

from playwright.sync_api import expect, sync_playwright

HERE = Path(__file__).resolve().parent
checks = runpy.run_path(str(HERE / "verify-teamops-handoff.py"))
helper, button, fits = checks["helpers"], checks["button"], checks["fits"]
approved = helper["approved"]


def verify(browser, port, passwords, dist, use_model):
    tenant, project = helper["bootstrap"](port, *passwords)
    base = "/api/teamops/" + tenant
    origin, errors = f"http://127.0.0.1:{port}", []
    lead = helper["Client"](port).login("organizer", passwords[0])
    employee = helper["Client"](port).login("alice", passwords[1])
    manager = checks["workbench"](browser, origin, dist, "organizer", passwords[0], 1280, errors)
    person = checks["workbench"](browser, origin, dist, "alice", passwords[1], 360, errors)
    for page in (manager, person):
        page.set_default_timeout(350000 if use_model else 60000)
    route = "/#/team?tenant=" + tenant
    manager.goto(route)
    person.goto("/#/")
    dialog = manager.get_by_role("dialog", name="目标与执行")
    goal = "制定客户满意度问卷并交付调研分析报告" if use_model else "核对报表→验证差异→提交分析"
    button(manager, "定目标").click()
    dialog.get_by_label("希望达成什么结果？").fill(goal)
    dialog.get_by_label("关联项目").click()
    manager.get_by_role("option", name="验收项目").click()
    if use_model:
        dialog.get_by_role("checkbox").check()
    with manager.expect_response(lambda r: r.url.endswith("/execution/propose")) as preview:
        button(dialog, "生成分工").click()
    assert preview.value.ok, preview.value.text()[:256]
    plan = preview.value.json()
    count = len(plan["steps"])
    assert 2 <= count <= 8 and (plan["engine"] == "模型建议") == use_model
    assert lead.call(base + "/tasks")["total"] == 0
    if not use_model:
        assert plan["steps"][-1]["after"] == [2] and count == 3
    assert all(t["owner"] == "alice" for t in plan["steps"])
    manager.set_viewport_size({"width": 360, "height": 800})
    fits(manager)
    with manager.expect_response(lambda r: r.url.endswith("/execution/dispatch")) as dispatch:
        button(dialog, f"确认派发 {count} 项").click()
    assert dispatch.value.ok, dispatch.value.text()[:256]
    ids = dispatch.value.json()["tasks"]
    assert len(ids) == count and set(ids) == {t["id"] for t in employee.call("/api/teamops/inbox")["items"]}
    expect(dialog.locator(".work")).to_have_count(count)
    fits(manager)
    print("PASS goal reviewed and delivered once to personal inbox", count, plan["engine"], flush=True)
    button(person.locator(".project-manager-toolbar"), "团队待办").click()
    first = person.locator(".inbox-task").filter(has_text=plan["steps"][0]["title"])
    first.first.click()
    panel = person.locator(".tf-drawer:visible").filter(has=person.locator(".task-progress"))
    panel.get_by_text("核对依据与起草成果", exact=True).click()
    expect(panel).to_contain_text("本地核对")
    if use_model:
        with person.expect_response(lambda r: r.url.endswith("/execution/assist")) as assist:
            button(panel, "允许模型核对并起草").click()
        assert assist.value.ok, assist.value.text()[:256]
        advice = assist.value.json()
        assert advice["draft"] and advice["gap"] and advice["engine"] == "模型建议"
        expect(panel.get_by_label("成果初稿（仅本人当前可见）")).to_have_value(advice["draft"])
        print("PASS real inference generated private draft; no progress or status change", flush=True)
    assert lead.call(base + "/tasks/" + ids[0])["task"]["status"] == "PENDING_CLAIM"
    fits(person)

    def act(client, task, action, **fields):
        body = approved(version=task["version"], action=action, **fields)
        return client.call(base + "/tasks/" + task["id"] + "/actions", body)["task"]

    for index, task_id in enumerate(ids):
        task = employee.call(base + "/tasks/" + task_id)["task"]
        task = act(employee, task, "CLAIM")
        task = act(employee, task, "PROGRESS", progress=45, note="已完成首轮核对")
        if not index:
            expect(dialog.locator(".work").first).to_contain_text("自报 45%", timeout=30000)
        task = act(employee, task, "SUBMIT", note="隔离测试提交说明", noEvidenceReason="现场核查")
        if not index:
            task = act(lead, task, "RETURN", reason="补充差异分析")
            task = act(employee, task, "SUBMIT", note="隔离测试的二次提交", noEvidenceReason="现场重新核查")
        act(lead, task, "ACCEPT")
    expect(dialog).to_contain_text(f"已验收 {count} / {count} 项", timeout=30000)
    expect(dialog).to_contain_text("退回 1 次")
    dialog.get_by_role("link", name="复盘并保存为项目方法").click()
    publish = manager.get_by_role("dialog", name="整理为项目方法")
    expect(publish.get_by_label("操作步骤")).to_have_value("\n".join(f"{i}、{s['title']}" for i, s in enumerate(plan["steps"], 1)))
    assert "退回" in publish.get_by_label("注意事项").input_value()
    assert "隔离测试" not in publish.inner_text()
    publish.get_by_role("checkbox").check()
    with manager.expect_response(lambda r: r.url.endswith("/playbooks") and r.request.method == "POST") as method:
        button(publish, "审核并发布").click()
    assert method.value.ok and method.value.json()["state"] == "PUBLISHED"
    previous = dispatch.value.request.post_data_json["goal"]
    assert previous["projectId"] == project
    response = manager.request.post(base + "/execution/propose", data=dict(
        goal=dict(previous, methodId=method.value.json()["id"]), useModel=False))
    assert response.ok, response.text()[:256]
    suggestion = response.json()
    assert suggestion["engine"] == "项目方法" and len(suggestion["steps"]) == count
    assert not errors, errors
    print("PASS live progress, return, independent acceptance, reviewed method and reuse", flush=True)


def verify_routes(port, passwords, pw):
    """Check the pinned model with a temporary tenant. Never give it a write capability."""
    tenant, _ = helper["bootstrap"](port, *passwords)
    api = pw.request.new_context(base_url=f"http://127.0.0.1:{port}", timeout=350000)
    try:
        assert api.post("/api/auth/login", data=dict(username="alice", password=passwords[1])).ok
        path = f"/api/teamops/{tenant}/brief"
        for question, expected in [
            ("我的行程表上有什么安排", "MEETINGS"),
            ("有哪些事情已经超过了约定的时间还没做完", "OVERDUE"),
            ("帮我发一封邮件", "GUIDE"),
        ]:
            request = dict(q=question, mine=True)
            initial = api.post(path, data=request)
            assert initial.ok and initial.json()["filter"] == "ASK_AI", "Expected explicit model opt-in"
            reply = api.post(path, data=dict(request, useModel=True))
            assert reply.ok, (expected, reply.status)
            actual = reply.json()["filter"]
            assert actual == expected, (expected, actual)
            print("PASS assistant route", actual)
    finally:
        api.dispose()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, default=helper["DEFAULT_JAR"])
    parser.add_argument("--java", default="java")
    parser.add_argument("--dist", type=Path, default=HERE.parent / "frontend" / "dist")
    parser.add_argument("--chromium")
    parser.add_argument("--model-worker-port", type=int)
    parser.add_argument("--model-endpoint")
    parser.add_argument("--model-routes-only", action="store_true",
                        help="Run only the read-only assistant classification checks against the approved model")
    args = parser.parse_args()
    if args.model_routes_only and not args.model_endpoint:
        parser.error("Routing checks require both model options")
    if not __debug__ or not args.jar.is_file() or not (args.dist / "index.html").is_file():
        parser.error("Build the JAR and frontend first and run without -O")
    if bool(args.model_endpoint) != bool(args.model_worker_port):
        parser.error("Specify both model options to enable inference")
    passwords = [secrets.token_urlsafe(32) for _ in range(2)]
    with tempfile.TemporaryDirectory(prefix="teamops-execution-") as tmp:
        with helper["backend"](args.java, args.jar.resolve(), Path(tmp), passwords[0],
                               worker_port=args.model_worker_port or 1,
                               execution_endpoint=args.model_endpoint) as port, sync_playwright() as pw:
            if args.model_routes_only:
                return verify_routes(port, passwords, pw)
            browser = pw.chromium.launch(executable_path=args.chromium)
            try:
                verify(browser, port, passwords, args.dist.resolve(), bool(args.model_endpoint))
            finally:
                browser.close()


if __name__ == "__main__":
    main()
