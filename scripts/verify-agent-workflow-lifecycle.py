"""Live Agent authoring acceptance on an isolated synthetic project.

Never seeds/publishes a workflow definition or repairs model output. Requires running
API/Worker/Agent CLI and their model configuration. Creates only synthetic local
project artifacts; no browser actions, external writes, or existing-project edits.
"""
import argparse
import json
import os
from pathlib import Path
import time
import uuid
import requests

ACTIVE = {"QUEUED", "RUNNING", "CANCEL_REQUESTED"}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", default="http://127.0.0.1:8080")
    parser.add_argument("--timeout", type=int, default=600)
    parser.add_argument("--report", type=Path)
    args = parser.parse_args()
    report_path = args.report or Path(__file__).resolve().parents[1] / ".run" / ("agent-lifecycle-" + str(uuid.uuid4()) + ".json")
    report_path.parent.mkdir(parents=True, exist_ok=True)
    result = {"status": "running", "phases": [], "correctiveRounds": 0, "syntheticData": True}
    session = requests.Session()
    base = args.base_url.rstrip("/") + "/api"

    def save():
        report_path.write_text(json.dumps(result, ensure_ascii=False, indent=2))

    def api(method, path, **kwargs):
        response = session.request(method, base + path, timeout=100, **kwargs)
        if not response.ok:
            raise RuntimeError(f"{method} {path}: HTTP {response.status_code}")
        return response.json() if response.content else None

    def state():
        return api("GET", f"/projects/{project}/works/{chat}/implementation")

    def wait_agent(run):
        if run is None:
            raise AssertionError("Agent未启动执行（可能需要澄清或审批）；未自动代确认或修复")
        end = time.monotonic() + args.timeout
        while time.monotonic() < end:
            current = api("GET", "/assistant/runs/" + run["id"])
            if current["status"] not in ACTIVE:
                if current["status"] != "SUCCEEDED":
                    raise AssertionError("Agent执行未通过：" + current["status"])
                return
            time.sleep(1)
        raise TimeoutError("Agent执行超时，保留现场，禁止盲目重复提交")

    def ask(text, phase):
        key = str(uuid.uuid4())
        record = {"phase": phase, "requestId": key, "status": "submitted"}
        result["phases"].append(record)
        save()  # Save the request key before sending; uncertain sends are never auto-replayed.
        start = time.monotonic()
        response = api("POST", f"/assistant/sessions/{chat}/messages", json={
            "projectId": project, "text": text, "page": "project-home", "executionMode": "AUTO", "requestId": key})
        if response.get("run"):
            record["agentRunId"] = response["run"]["id"]
            save()
        wait_agent(response.get("run"))
        value = state()
        definition = value.get("definition")
        if not definition:
            raise AssertionError("Agent未固化可执行定义")
        record.update(status="passed", seconds=round(time.monotonic() - start, 2), definitionId=definition["id"])
        save()
        return value

    def verify_run(run_id, definition_id):
        end = time.monotonic() + args.timeout
        while time.monotonic() < end:
            value = state()
            run = next((r for r in value["runs"] if r["id"] == run_id), None)
            if run and run["status"] not in ACTIVE:
                assert run["status"] == "SUCCEEDED", "固定执行未通过"
                assert run["definitionId"] == definition_id, "执行版本发生变化"
                assert run.get("quality", {}).get("status") == "PASSED", "未配置或未通过成果检查"
                return run
            time.sleep(1)
        raise TimeoutError("固定执行超时，保留现场")

    try:
        # Verify service availability before creating the fixture.
        health = session.get(args.base_url.rstrip("/") + "/actuator/health", timeout=5)
        health.raise_for_status()
        username, password = os.getenv("FINFLOW_TEST_USERNAME"), os.getenv("FINFLOW_TEST_PASSWORD")
        if username and password:
            api("POST", "/auth/login", json={"username": username, "password": password})
        project = api("POST", "/projects", json={"name": "Agent自动建流验收 " + time.strftime("%Y%m%d-%H%M%S"),
                       "description": "隔离模拟数据：AI建流、修改、固化与复跑，不操作外部系统"})["id"]
        chat = api("POST", f"/projects/{project}/assistant/sessions", json={"title": "订单汇总验收"})["id"]
        source = api("POST", f"/projects/{project}/files", files={"file": ("orders.csv", b"id,amount\na,10\nb,20\n", "text/csv")})["id"]
        result.update(projectId=project, sessionId=chat, sourceId=source)
        save()
        first = ask("请仅使用本项目orders.csv（资源ID " + source + "）创建并试运行一个可重复执行的订单汇总工作流。"
                    "用固定只读SQL计算amount总和，再生成严格JSON成果，包含数值total。不要硬编码汇总结果。"
                    "本验收样例总额为30，请用implementation.checks声明JSON_EQUALS检查/total等于30，并实际执行。"
                    "保存业务阶段和主要成果。仅处理本项目模拟资料，不联网、不操作浏览器、不发送任何消息。", "author")
        result["firstAttemptSuccess"] = True
        old_id = first["definition"]["id"]
        second = ask("修改当前工作流：仍然汇总orders.csv，同时增加订单条数orderCount。"
                     "成果必须是严格JSON，total=30、orderCount=2，请为两个字段声明JSON_EQUALS检查，"
                     "发布新版本并试运行。保持相同输入资料，不允许直接写死汇总结果。仅操作本项目模拟资料。", "revise")
        definition = second["definition"]
        assert definition["id"] != old_id, "修改未产生新版本"
        assert len(definition["implementation"].get("checks", [])) >= 2, "修改遗漏成果检查"
        runs = [r for r in second["runs"] if r["definitionId"] == definition["id"]]
        assert runs, "Agent没有实际试运行新版"
        verify_run(runs[0]["id"], definition["id"])
        old_hash = definition["hash"]
        replay_key = str(uuid.uuid4())
        result["replayRequestId"] = replay_key
        save()
        replay = api("POST", f"/projects/{project}/works/{chat}/implementation/runs",
                     json={"definitionId": definition["id"], "requestId": replay_key})
        result["replayRunId"] = replay["id"]
        save()
        done = verify_run(replay["id"], definition["id"])
        assert state()["definition"]["hash"] == old_hash, "复跑改写了实现"
        output = done["stages"][-1]["output"]
        response = session.get(base + f"/files/{output['resourceId']}/download", params={"version": output["version"]}, timeout=20)
        response.raise_for_status()
        content = json.loads(response.text)
        assert content["total"] == 30 and content["orderCount"] == 2, "实际成果数值不匹配"
        result["phases"].append({"phase": "replay", "status": "passed", "runId": done["id"], "unchangedImplementation": True})
        result["status"] = "passed"
    except Exception as error:
        result["status"] = "blocked" if isinstance(error, requests.ConnectionError) else "failed"
        result["errorType"] = type(error).__name__
        # Do not serialize provider responses, credentials or generated source material.
        result["reason"] = "API不可达；需要启动后端、Worker及模型运行时" if isinstance(error, requests.ConnectionError) else str(error)[:500]
        result.setdefault("firstAttemptSuccess", False)
    finally:
        save()
    print(json.dumps({"status": result["status"], "report": str(report_path)}, ensure_ascii=False))
    return 0 if result["status"] == "passed" else 1


if __name__ == "__main__":
    raise SystemExit(main())
