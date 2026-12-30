"""Disposable end-to-end regression for scoped tools. Script model decisions and provider receipts only."""
import argparse
from concurrent.futures import ThreadPoolExecutor
from http.server import ThreadingHTTPServer
import json
from pathlib import Path
import runpy
import secrets
import tempfile
import time
from threading import Thread

from playwright.sync_api import expect, sync_playwright

HERE = Path(__file__).resolve().parent
goals = runpy.run_path(str(HERE / "verify-teamops-goals.py"))
meeting = runpy.run_path(str(HERE / "verify-teamops-meeting-actions.py"))
web, helper, button = goals["web"], goals["helper"], goals["button"]
Client = helper["Client"]


class Planner(goals["Decisions"]):
    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        server = self.server
        assert body["gateway_url"] == f"http://127.0.0.1:{server.port}"
        client = Client(server.port)
        client.headers["X-Agent-Gateway-Token"] = body["gateway_token"]
        tools = {t["id"] for t in body["capabilities"]}
        path = "/internal/assistant/runs/" + body["run_id"] + "/tools/call"

        def call(name, **args):
            assert name in tools
            res = client.call(path, dict(tool=name, arguments=args))
            assert "outside-id" not in str(res) and "secret@example.org" not in str(res)
            return res["output"]

        def take(peer, route):
            for _ in range(50):
                row = peer.call(route, {})
                if row.get("lease") or row.get("job") or row.get("leaseId"):
                    return row
                time.sleep(.1)
            raise AssertionError("No delegated request " + route)

        if "workspace.search" not in tools:
            assert "workspace.prepare" not in tools
            client.call(path, dict(tool="workspace.search", arguments=dict(source="MAIL", input="采购")), expect=403)
            return self.respond(dict(type="completed", content="未授权"), True)
        if body["observation"].get("verifiedActions"):
            verified, = body["observation"]["verifiedActions"]
            assert "SEND_MAIL" in verified and "qa@example.org" not in str(body)
            assert "尚未执行" in call("workspace.prepare", action="SEND_WELINK", text="已发出")
            return self.respond(dict(type="completed", content="已核实邮件回执，请核对消息。"), True)
        if "操作回执" in body["goal"]:
            summary = call("workspace.search", source="RECEIPTS")
            assert all(code in summary for code in ("SEND_MAIL", "SENT", "CONFLICT", "SUCCEEDED")), summary
            assert not any(word in summary for word in ("review-", "qa-team", "qa@example.org", "采购", "mail-001"))
            return self.respond(dict(type="completed", content="邮件有成功回执，另有工单版本冲突。"), True)
        if "联动" in body["goal"]:
            assert "尚未执行" in call("workspace.prepare", action="SEND_MAIL", subject="采购",
                                     text="复核", after="CONTINUE")
            return self.respond(dict(type="completed", content="先核对邮件。"), True)
        with ThreadPoolExecutor(1) as pool:
            if "新建工单" in body["goal"]:
                assert body["observation"]["myTasksOnly"]
                future = pool.submit(call, "workspace.search", source="PROJECTS", input="审计")
                job = take(server.projects, "/claim")
                assert job["employeeId"] == "E2"
                server.projects.call("/receipt", dict(leaseId=job["leaseId"], state="READY", verifiedEmployeeId="E2",
                                                     items=[dict(key="OTHER", name="审计项目")]))
                assert "审计项目" in future.result()
                assert "尚未执行" in call("workspace.prepare", input="1", action="CREATE", subject="采购跟进", text="核实进度")
                return self.respond(dict(type="completed", content="请核对项目和工单。"), True)
            result = call("workspace.search", source="TODOS", input="采购")
            assert "连接记录1" in result and "采购费用" in result, result
            assert "未取得" in call("workspace.prepare", action="PROGRESS", input="1", confirmed=True)
            assert "未取得" in call("workspace.prepare", action="BLOCK", input="1")
            assert "未取得" in call("workspace.search", source="MAIL", input="采购", actor="other")
            for provider, source in [("outlook", "MAIL"), ("wetask", "ISSUES")]:
                future = pool.submit(call, "workspace.search", source=source, input="采购")
                adapter = server.adapters[provider]
                job = take(adapter, "/claim")
                assert job["employeeId"] == "E2" and job["payload"]["keyword"] == "采购"
                row = dict(title="采购确认", excerpt="验收通过 secret@example.org", actions=[], version=0)
                if source == "ISSUES":
                    row.update(project="REMOTE", key="outside-id", actions=["PROGRESS"], version=9)
                receipt = dict(lease=job["lease"], verifiedEmployeeId="E2", state="READY", items=[row])
                adapter.call("/receipt", dict(receipt, verifiedEmployeeId="E1"), expect=403)
                adapter.call("/receipt", receipt)
                assert "采购确认" in future.result()
            future = pool.submit(call, "workspace.search", source="WELINK", input="2026-12-29")
            meeting["reply_list"](server.peer, take(server.peer, "/claim")["job"])
            assert "研发周会" in future.result()
            future = pool.submit(call, "workspace.search", source="DESKTOP_NOTES", input="研发周会")
            server.peer.headers["X-Databuddy-Minutes"] = "1"
            notes = take(server.peer, "/claim")["job"]
            assert notes["kind"] == "MINUTES" and notes["input"] == dict(keyword="研发周会")
            server.peer.call("/receipt", dict(id=notes["id"], lease=notes["lease"], outcome="SUCCESS",
                                              result=dict(text="已确认预算 secret@example.org")))
            assert "已确认预算" in future.result()
            for draft in [dict(action="PROGRESS", input="1", progress=60, text="已复核"),
                          dict(action="PROGRESS", input="2", progress=35, text="待确认"),
                          dict(action="SEND_MAIL", subject="采购进度", text="已核对"),
                          dict(action="SEND_WELINK", text="请核对")]:
                assert "尚未执行" in call("workspace.prepare", **draft)
        self.respond(dict(type="completed", content="请逐项核对。"), True)


def verify(server, browser, args, passwords, tenant, tokens):
    base = "/api/teamops/" + tenant
    port = server.port
    admin = Client(port).login("organizer", passwords[0])
    user = Client(port).login("alice", passwords[1])
    devices = base + "/devices"
    code = user.call(devices + "/pairing", dict(confirmed=True, meetingSource="CLI"))
    secret = secrets.token_urlsafe(32)
    grant = Client(port).call("/device/teamops/pair", dict(
        code=code["code"], name="验收电脑", secret=secret, capabilities=["LIST", "IMPORT", "SEND"],
        targets=["qa-team"], meetingSource="CLI", unified=True))
    user.call(devices + "/" + grant["deviceId"] + "/approve", dict(confirmed=True, fingerprint=grant["fingerprint"],
              grants=dict(meetings=True, browser=False, send=True, version=0)))
    server.peer = Client(port, "/device/teamops", grant["deviceId"] + "." + secret)
    assert not server.peer.call("/claim", {}).get("job")
    server.adapters = {k: Client(port, f"/internal/teamops/{tenant}/{k}/agent", tokens[k]) for k in ("wetask", "outlook")}
    server.projects = Client(port, f"/internal/teamops/{tenant}/wetask/projects", tokens["wetask"])
    todo = Client(port, f"/internal/teamops/{tenant}/wetask/todos", tokens["wetask"])
    user.call("/api/teamops/my-wetask-inbox", {})
    read = todo.call("/claim", {})
    row = dict(employeeId="E2", projectKey="OTHER", projectName="其他项目", externalId="WT-A",
               title="采购费用", status="待办理", description="核对", actions=["PROGRESS"], version=1)
    todo.call("/receipt", dict(leaseId=read["leaseId"], page=1, state="READY", verifiedEmployeeId="E2", items=[row]))
    errors, writes = [], []
    page = web["workbench"](browser, f"http://127.0.0.1:{port}", args.dist.resolve(), "alice", passwords[1], 1280, errors)
    page.on("request", lambda r: writes.append(r.url.split("/api/")[-1]) if r.url.endswith("/confirm") else None)
    page.goto("/#/team?tenant=" + tenant)
    prompt = page.get_by_label("查询团队进展", exact=True)
    chat = page.get_by_role("region", name="团队 Agent 对话")
    ask = "结合我的 WeTask 工单、WeLink 会议和邮件，更新采购进度并通知相关人员"
    path = base + "/assistant/connections/permissions"
    initial = user.call(path)

    def denied_turn(**kwargs):
        result = page.request.post(base + "/assistant", headers={"Accept": "application/x-ndjson, application/json"},
                                   data=dict(question=ask, history=[], consent=True, **kwargs))
        assert result.status == 403, result.status

    denied_turn()
    denied_turn(permissionRevision=initial["revision"])
    prompt.fill(ask)
    prompt.press("Enter")
    expect(chat.get_by_label("记住我的选择")).to_be_checked()
    chat.get_by_label("记住我的选择").uncheck()
    with page.expect_response(lambda r: r.url.endswith(path) and r.request.method == "POST") as approval:
        button(chat, "允许并继续").click()
    once = approval.value.json()["revision"]
    expect(chat.locator(".reply")).to_contain_text("未授权")
    assert not user.call(path)["remembered"]
    denied_turn(permissionRevision=once, connections=["wetask"])
    with page.expect_response(lambda r: r.url.endswith(path + "/release")) as released:
        button(chat, "新对话").click()
    assert released.value.ok
    denied_turn(permissionRevision=once)
    prompt.fill(ask)
    prompt.press("Enter")
    for option in ["WeTask 项目与工单", "Outlook 邮件摘要", "WeLink · 验收电脑"]:
        chat.get_by_label(option, exact=True).check()
    button(chat, "允许并继续").click()
    cards = chat.locator(".external")
    expect(cards).to_have_count(4, timeout=30000)
    assert not writes
    assert not todo.call("/actions/claim", {}) and not server.peer.call("/claim", {}).get("job")
    for peer in server.adapters.values():
        assert not peer.call("/claim", {})
    assert user.call(base + "/tasks")["total"] == 0
    print("PASS consent, unlinked inbox, delegated cross-project and mail queries, private desktop LIST, no prior writes", flush=True)
    page.set_viewport_size(dict(width=360, height=840))
    web["fits"](page)
    assert cards.evaluate_all("els=>els.every(e=>e.scrollWidth<=e.clientWidth+1)")
    cards.nth(0).get_by_role("spinbutton").fill("65")
    button(cards.nth(0), "确认WeTask · 更新进展").click()
    expect(cards.nth(0).get_by_role("status")).to_contain_text("已提交")
    confirmation_path = "/api/" + writes[0]
    change = dict(confirmed=True, progress=65, text="已复核")
    admin.call(confirmation_path, change, expect=403)
    user.call(confirmation_path, dict(change, confirmed=False), expect=403)
    assert user.call(confirmation_path, change)["state"] == "QUEUED"
    job = todo.call("/actions/claim", {})
    assert job["expectedVersion"] == 1 and job["progress"] == 65 and not todo.call("/actions/claim", {})
    todo.call("/actions/receipt", dict(leaseId=job["leaseId"], outcome="SENT", verifiedEmployeeId="E2",
                                       projectKey="OTHER", externalId="WT-A", remoteVersion=2))
    expect(cards.nth(0)).to_contain_text("成功回执")
    button(cards.nth(1), "确认WeTask · 更新进展").click()
    expect(cards.nth(1)).to_contain_text("已提交")
    remote = server.adapters["wetask"]
    job = remote.call("/claim", {})
    assert job["payload"]["version"] == 9 and job["payload"]["key"] == "outside-id"
    remote.call("/receipt", dict(lease=job["lease"], state="CONFLICT", verifiedEmployeeId="E2"))
    expect(cards.nth(1)).to_contain_text("记录已变更")
    cards.nth(2).get_by_label("收件邮箱").fill("qa@example.org")
    button(cards.nth(2), "确认发送邮件").click()
    expect(cards.nth(2)).to_contain_text("已提交")
    mail = server.adapters["outlook"]
    job = mail.call("/claim", {})
    assert job["payload"]["recipient"] == "qa@example.org" and not mail.call("/claim", {})
    mail.call("/receipt", dict(lease=job["lease"], state="SENT", verifiedEmployeeId="E2", externalId="mail-001"))
    expect(cards.nth(2)).to_contain_text("成功回执")
    button(cards.nth(3), "确认发送 WeLink 消息").click()
    expect(cards.nth(3)).to_contain_text("已提交")
    job = server.peer.call("/claim", {})["job"]
    assert job["input"] == dict(target="qa-team", text="请核对")
    server.peer.call("/receipt", dict(id=job["id"], lease=job["lease"], outcome="SUCCESS", result=dict(receipt="msg-001")))
    expect(cards.nth(3)).to_contain_text("成功回执")
    assert not errors, errors
    print("PASS review isolation, one conditional WeTask write, conflict, email and local WeLink receipts")

    ledger = "/api/teamops/my-agent-receipts"
    entries = user.call(ledger)["items"]
    assert len(entries) == 4 and {r["state"] for r in entries} == {"SENT", "SUCCEEDED", "CONFLICT"}
    assert all(s not in str(entries) for s in ("qa@example.org", "outside-id", "采购", "mail-001", "qa-team"))
    assert not admin.call(ledger)["items"]
    page.set_viewport_size(dict(width=1280, height=840))
    button(page, "操作回执").click()
    receipts = page.get_by_role("dialog", name="我的操作回执")
    expect(receipts.locator("article")).to_have_count(4)
    expect(receipts).to_contain_text("65%")
    expect(receipts).to_contain_text("记录已变更")
    web["fits"](page)
    page.keyboard.press("Escape")
    expect(receipts).not_to_be_visible()
    button(chat, "新对话").click()
    prompt.fill("核对我的操作回执，哪些操作有问题")
    prompt.press("Enter")
    expect(chat.locator(".reply")).to_contain_text("版本冲突", timeout=10000)
    assert not mail.call("/claim", {}) and not remote.call("/claim", {})
    print("PASS Agent receipt lookup is read-only and excludes addresses, content and external identifiers", flush=True)
    button(chat, "新对话").click()
    prompt.fill("帮我联动两个系统，先发邮件，成功后再通知 WeLink 群")
    prompt.press("Enter")
    saved = user.call(path)
    assert saved["remembered"] and len(saved["active"]) == 3 and not admin.call(path)["remembered"]
    expect(cards).to_have_count(1)
    cards.get_by_label("收件邮箱").fill("qa@example.org")
    button(cards, "确认发送邮件").click()
    expect(cards).to_contain_text("已提交")
    job = mail.call("/claim", {})
    assert not server.peer.call("/claim", {}).get("job")
    mail.call("/receipt", dict(lease=job["lease"], state="SENT", verifiedEmployeeId="E2", externalId="mail-002"))
    expect(cards).to_have_count(2, timeout=12000)
    expect(chat.locator(".reply").last).to_contain_text("已核实邮件回执")
    button(cards.last, "跳过").click()
    assert not server.peer.call("/claim", {}).get("job")
    assert not errors, errors
    print("PASS auto continuation only on verified receipt, next write requires a new confirmation", flush=True)

    page.goto("/#/")
    start = page.locator(".project-shell.is-landing")
    start.get_by_label("个人工作目标", exact=True).fill("在 WeTask 的审计项目里新建工单，跟进采购")
    button(start, "交给工作台 Agent").click()
    expect(cards).to_have_count(1, timeout=20000)
    expect(cards).to_contain_text("审计项目")
    assert not remote.call("/claim", {})
    button(cards, "确认新建 WeTask 工单").click()
    expect(cards).to_contain_text("已提交")
    job = remote.call("/claim", {})
    assert job["operation"] == "CREATE" and job["payload"]["project"] == "OTHER"
    assert job["payload"]["subject"] == "采购跟进"
    remote.call("/receipt", dict(lease=job["lease"], state="SENT", verifiedEmployeeId="E2", externalId="new-001"))
    expect(cards).to_contain_text("成功回执")
    assert not user.call("/api/projects") and not errors
    print("PASS personal and team reuse across new conversations, delegated project lookup and WeTask creation")
    other = page.context.new_page()
    other.on("pageerror", lambda error: errors.append(str(error)))
    other.goto("/#/team?tenant=" + tenant)
    other_prompt = other.get_by_label("查询团队进展", exact=True)
    other_prompt.fill("帮我联动两个系统，先发邮件，成功后再通知 WeLink 群")
    other_prompt.press("Enter")
    old_chat = other.get_by_role("region", name="团队 Agent 对话")
    expect(old_chat.locator(".external")).to_have_count(1, timeout=15000)
    # Replanning the same send in another tab must not create another job.
    old_chat.get_by_label("收件邮箱").fill("qa@example.org")
    button(old_chat, "确认发送邮件").click()
    expect(old_chat).to_contain_text("未重复提交")
    assert not mail.call("/claim", {})
    old_chat.get_by_label("收件邮箱").fill("other@example.org")
    button(old_chat, "确认发送邮件").click()
    expect(old_chat).to_contain_text("已提交")
    pending = user.call(ledger)["items"][0]
    assert pending["cancellable"]
    admin.call(ledger + "/" + pending["id"] + "/cancel", dict(confirmed=True), expect=403)
    page.bring_to_front()
    page.set_viewport_size(dict(width=360, height=840))
    button(start, "操作回执").click()
    expect(receipts.locator("article")).to_have_count(7)
    web["fits"](page)
    button(receipts, "取消排队").click()
    button(receipts, "确认取消").click()
    expect(receipts).to_contain_text("已取消")
    assert not mail.call("/claim", {})
    page.keyboard.press("Escape")
    expect(receipts).not_to_be_visible()
    button(old_chat, "新对话").click()
    other_prompt.fill("帮我联动两个系统，先发邮件，成功后再通知 WeLink 群")
    other_prompt.press("Enter")
    expect(old_chat.locator(".external")).to_have_count(1)
    print("PASS private 24h receipts, duplicate prevention, 360/1280, cross-tab cancellation before claim", flush=True)
    button(chat, "管理授权").click()
    web["fits"](page)
    expect(chat.get_by_label("Outlook 邮件摘要", exact=True)).to_be_checked()
    chat.get_by_label("Outlook 邮件摘要", exact=True).uncheck()
    button(chat, "保存授权").click()
    expect(chat).to_contain_text("授权已保存")
    expect(cards).to_have_count(0)
    expect(old_chat).to_contain_text("授权已在其他位置更改")
    expect(old_chat.locator(".external")).to_have_count(0)
    assert not mail.call("/claim", {})
    other.close()
    limited = user.call(path)
    assert "outlook" not in limited["active"] and len(limited["active"]) == 2
    page.set_viewport_size(dict(width=1280, height=840))
    page.goto("/#/team?tenant=" + tenant)
    page.reload()
    button(page, "桌面助手").first.click()
    drawer = page.get_by_role("dialog", name="桌面助手")
    button(drawer, "管理 Agent 授权").click()
    expect(drawer.get_by_label("Outlook 邮件摘要", exact=True)).not_to_be_checked()
    expect(drawer.get_by_label("WeTask 项目与工单", exact=True)).to_be_checked()
    button(drawer, "撤销全部授权").click()
    expect(drawer).to_contain_text("已撤销全部")
    revoked = user.call(path)
    assert not revoked["remembered"] and not revoked["active"]
    user.call(path, dict(confirmed=True, revision=saved["revision"], mode="REMEMBER",
                         selected=saved["active"], catalog=saved["catalog"]), expect=403)
    page.reload()
    button(page, "操作回执").click()
    expect(receipts.locator("article")).to_have_count(7)
    expect(receipts).to_contain_text("已取消")
    page.keyboard.press("Escape")
    expect(receipts).not_to_be_visible()
    prompt.fill(ask)
    prompt.press("Enter")
    expect(button(chat, "允许并继续")).to_be_visible()
    expect(chat.get_by_label("WeTask 项目与工单", exact=True)).not_to_be_checked()
    assert not errors, errors
    print("PASS per-connection removal, mobile management, cross-tab invalidation, reload, revocation outside chat and stale-tab rejection")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java", default="java")
    parser.add_argument("--jar", type=Path, default=helper["DEFAULT_JAR"])
    parser.add_argument("--dist", type=Path, default=HERE.parent / "frontend" / "dist")
    parser.add_argument("--chromium")
    args = parser.parse_args()
    if not __debug__:
        parser.error("Run without -O")
    passwords = [secrets.token_urlsafe(28) for _ in range(2)]
    with tempfile.TemporaryDirectory() as tmp, ThreadingHTTPServer(("127.0.0.1", 0), Planner) as server:
        folder = Path(tmp)
        params = (args.java, args.jar.resolve(), folder, passwords[0])
        with helper["backend"](*params) as port:
            tenant, project = helper["bootstrap"](port, *passwords)
        tokens = {k: secrets.token_hex(32) for k in helper["PROVIDERS"]}
        policy = helper["write_policy"](folder, tenant, project, tokens)
        config = json.loads(policy.read_text())
        config["tenants"][tenant].update(wetaskWorkspace=True)
        policy.write_text(json.dumps(config))
        Thread(target=server.serve_forever, daemon=True).start()
        try:
            with helper["backend"](*params, policy, worker_port=server.server_port, agent_gateway=True) as port:
                server.port = port
                with sync_playwright() as pw, pw.chromium.launch(executable_path=args.chromium) as browser:
                    verify(server, browser, args, passwords, tenant, tokens)
        finally:
            server.shutdown()


if __name__ == "__main__":
    main()
