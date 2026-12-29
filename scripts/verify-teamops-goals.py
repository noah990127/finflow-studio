"""Exercise real Java, task storage, tool callbacks and Vue. Only model decisions are scripted."""
import argparse
from datetime import UTC, datetime, timedelta
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import runpy
import secrets
import tempfile
from threading import Thread

from playwright.sync_api import expect, sync_playwright

HERE = Path(__file__).resolve().parent
web = runpy.run_path(str(HERE / "verify-teamops-handoff.py"))
helper = web["helpers"]
button = web["button"]


class Decisions(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def respond(self, body, stream=False):
        data = json.dumps(body, ensure_ascii=False).encode() + b"\n"
        self.send_response(200)
        self.send_header("Content-Type", "application/x-ndjson" if stream else "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        self.respond(dict(status="online", agentEnabled=True, continuousAgent=True,
                          agentRuntimeMode="opencode", scopedAgent=True))

    def do_POST(self):
        assert self.path == "/v1/agent/runs/stream", self.path
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        assert body["gateway_url"] == f"http://127.0.0.1:{self.server.port}"
        client = helper["Client"](self.server.port)
        client.headers["X-Agent-Gateway-Token"] = body["gateway_token"]
        tools = {t["id"] for t in body["capabilities"]}

        def call(tool, **fields):
            assert tool in tools, tool
            result = client.call("/internal/assistant/runs/" + body["run_id"] + "/tools/call",
                                 dict(tool=tool, arguments=fields))
            assert self.server.task_id not in str(result)
        if body["recent_messages"]:
            call("task.recall", input="1")
        elif not body["observation"]["results"]:
            call("task.search", filter="OPEN")
        if "认领" in body["goal"]:
            call("task.prepare_action", input="1", action="CLAIM")
        else:
            call("task.prepare_action", input="1", action="PROGRESS", progress=60, note="校验完成")
        self.respond(dict(type="completed", content="请核对下方的操作。"), True)


def verify(port, browser, args, passwords, server):
    tenant, project = helper["bootstrap"](port, *passwords)
    base = "/api/teamops/" + tenant
    user = helper["Client"](port).login("organizer", passwords[0])
    alice = helper["Client"](port).login("alice", passwords[1])
    item = user.call(base + "/tasks", helper["approved"](
        title="核对销售数据", description="汇总风险", criteria="给出报告", priority="P2",
        projectId=project, owner="alice", reviewer="organizer",
        dueAt=(datetime.now(UTC) + timedelta(days=2)).isoformat()))["task"]
    server.task_id = item["id"]
    path = base + "/tasks/" + item["id"]

    def task():
        return alice.call(path)["task"]

    errors, posts, writes = [], [], []
    page = web["workbench"](browser, f"http://127.0.0.1:{port}", args.dist.resolve(),
                            "alice", passwords[1], 1280, errors)

    def record(r):
        if r.method == "POST" and r.url.endswith(base + "/assistant"):
            posts.append(r.post_data_json)
        if r.method == "POST" and r.url.endswith(path + "/actions"):
            writes.append(r.post_data_json)
    page.on("request", record)
    page.goto("/#/team?tenant=" + tenant)
    area = page.get_by_role("region", name="团队 Agent 对话")
    prompt = page.get_by_label("查询团队进展", exact=True)

    def ask(text, first=False):
        prompt.fill(text)
        prompt.press("Enter")
        if first:
            button(area, "允许并继续").click()
        expect(area.locator(".proposal")).to_be_visible()
        expect(area.locator(".proposal")).to_contain_text("核对销售数据")
        expect(prompt).to_have_value("")

    ask("请帮我认领核对销售数据这项任务", True)
    assert not writes and task()["version"] == item["version"]
    button(area, "确认认领任务").click()
    expect(area.locator(".proposal")).to_contain_text("已提交")
    assert task()["status"] == "IN_PROGRESS"
    ask("把第一项进度改成 60%，完成校验")
    assert posts[-1]["continuation"] and len(writes) == 1
    for width in (1280, 360):
        page.set_viewport_size(dict(width=width, height=840))
        web["fits"](page)
        assert area.locator(".proposal").evaluate("e=>e.scrollWidth<=e.clientWidth+1")
    area.get_by_role("spinbutton").fill("65")
    button(area, "确认更新进展").click()
    expect(area.locator(".proposal")).to_contain_text("已提交")
    assert task()["progress"] == 65 and len(writes) == 2
    print("PASS team consent, claim, reference, editable progress, 360/1280", flush=True)
    page.set_viewport_size(dict(width=1280, height=840))
    page.goto("/#/")
    start = page.locator(".project-manager-panel")
    goal = start.get_by_label("个人工作目标", exact=True)
    goal.fill("帮我更新我的任务进度，核对销售数据已完成60%")
    button(start, "交给工作台 Agent").click()
    button(area, "允许并继续").click()
    expect(area.locator(".proposal")).to_be_visible()
    expect(goal).to_have_value("")
    assert posts[-1]["mine"] and not posts[-1]["history"]
    goal.fill("只处理陈静负责的那一项")
    button(start, "继续对话").click()
    expect(area.locator("article")).to_have_count(2)
    assert posts[-1]["continuation"] and posts[-1]["mine"] and len(writes) == 2
    assert page.request.get("/api/projects").json() == []
    button(page.locator(".personal-answer"), "关闭").click()
    print("PASS first-login goal and free-form follow-up without creating a project", flush=True)
    goal.fill("整理我的调研结论")
    button(start, "准备草稿").click()
    prompt = page.get_by_label("向 Agent 发送消息", exact=True)
    expect(prompt).to_have_value("整理我的调研结论")
    session = page.get_by_label("历史对话", exact=True).input_value()
    ask("帮我更新我的任务进度，核对销售数据已完成60%", True)
    assert posts[-1]["mine"] and not posts[-1]["history"]
    button(area, "跳过").click()
    expect(area.locator(".proposal")).to_contain_text("已跳过")
    ask("把第一项进度改成 60%")
    assert posts[-1]["mine"] and posts[-1]["continuation"] and len(writes) == 2
    alice.call(path + "/actions", helper["approved"](action="PROGRESS", version=task()["version"],
                                                   note="新进展", progress=70))
    button(area, "确认更新进展").click()
    expect(area.locator(".proposal")).to_contain_text("任务或权限已变化")
    assert len(writes) == 2 and task()["progress"] == 70
    assert page.request.get("/api/assistant/sessions/" + session + "/messages").json() == []
    assert not errors, errors
    print("PASS personal scope, follow-up, skip, stale rejection and isolated project history")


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
    with ThreadingHTTPServer(("127.0.0.1", 0), Decisions) as server:
        Thread(target=server.serve_forever, daemon=True).start()
        try:
            with tempfile.TemporaryDirectory() as tmp, helper["backend"](
                    args.java, args.jar.resolve(), Path(tmp), passwords[0],
                    worker_port=server.server_port, agent_gateway=True) as port:
                server.port = port
                with sync_playwright() as pw, pw.chromium.launch(executable_path=args.chromium) as browser:
                    verify(port, browser, args, passwords, server)
        finally:
            server.shutdown()


if __name__ == "__main__":
    main()
