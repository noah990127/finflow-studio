"""Live acceptance of the Agent skill using isolated, entirely synthetic business material.

Does not seed a fixed definition, use the old ledger API, or touch existing projects.
Requires the local API, Worker and a configured Agent model.
"""
import argparse
import json
import os
from pathlib import Path
import time
import uuid

import requests

ROOT = Path(__file__).resolve().parents[1]
NAMES = {"业务流程图.md", "业务缺口报告.md", "业务梳理报告.md"}
ACTIVE = {"RUNNING", "QUEUED", "CANCEL_REQUESTED"}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", default="http://127.0.0.1:8080")
    parser.add_argument("--timeout", type=int, default=600)
    parser.add_argument("--resume", action="store_true", help="Continue validation of the saved synthetic request without submitting it again")
    args = parser.parse_args()
    session = requests.Session()
    base = args.base_url.rstrip("/") + "/api"
    session.trust_env = False

    def api(method, path, **kwargs):
        response = session.request(method, base + path, timeout=120, **kwargs)
        if not response.ok:
            raise RuntimeError(f"{method} {path.split('?')[0]}: HTTP {response.status_code}")
        return response.json() if response.content else None

    username = os.getenv("FINFLOW_TEST_USERNAME", "test1")
    password = os.getenv("FINFLOW_TEST_PASSWORD")
    if not password:
        accounts = dict(line.split("=", 1) for line in (ROOT / ".finflow-test-accounts").read_text().splitlines() if line and not line.startswith("#"))
        password = accounts[username]
    api("POST", "/auth/login", json={"username": username, "password": password})
    source = "# 模拟采购制度\n第1条：申请人填写采购申请，部门负责人审批。\n第2条：审批通过后采购员下单，拒绝后退回申请人。\n第3条：超过5000元的申请还需财务审批。\n第4条：紧急采购的审批责任人、例外流程未说明。\n"
    report_path = ROOT / ".run" / "business-knowledge-skill-acceptance.json"
    if args.resume:
        report = json.loads(report_path.read_text())
        assert report.get("syntheticData") is True and report.get("agentRunId"), "没有可安全继续的合成验收请求"
        project, chat = report["projectId"], report["sessionId"]
        resource = report.get("sourceId")
        report.pop("reason", None)
        report["status"] = "running"
    else:
        project = api("POST", "/projects", json={"name": "业务梳理技能验收 " + time.strftime("%Y%m%d-%H%M%S"), "description": "隔离合成采购审批制度，不涉及真实业务或外部操作"})["id"]
        chat = api("POST", f"/projects/{project}/assistant/sessions", json={"title": "采购审批业务梳理"})["id"]
        resource = api("POST", f"/projects/{project}/files", files={"file": ("模拟采购制度.md", source.encode(), "text/markdown")})["id"]
        report = {"projectId": project, "sessionId": chat, "sourceId": resource, "syntheticData": True, "requestId": str(uuid.uuid4()), "status": "submitted"}

    def save():
        report_path.write_text(json.dumps(report, ensure_ascii=False, indent=2))

    def state():
        return api("GET", f"/projects/{project}/works/{chat}/implementation")

    def wait(path, run_id):
        deadline = time.monotonic() + args.timeout
        while time.monotonic() < deadline:
            run = path(run_id)
            if run and run["status"] not in ACTIVE:
                if run["status"] != "SUCCEEDED":
                    raise RuntimeError("任务未完成：" + run["status"])
                return run
            time.sleep(2)
        raise TimeoutError("执行未在验收期限内完成；保留原请求，禁止盲目重提")

    def outputs(run, expected):
        found = {}
        for step in run["stages"]:
            artifact = step.get("output")
            name = next((name for name in NAMES if artifact and str(artifact.get("name", "")).endswith(name)), None)
            if not name:
                continue
            document = api("GET", f"/native-documents/files/{artifact['resourceId']}?requestedVersion={artifact['version']}")
            text = document["content"]
            assert text.strip(), "成果为空"
            if name != "业务缺口报告.md":
                assert expected in text.replace(",", "").replace("，", ""), "成果没有使用本轮材料"
            else:
                assert "紧急" in text, "缺口报告没有识别材料未说明的紧急审批责任"
            if name == "业务流程图.md":
                assert "```mermaid" in text and "flowchart" in text, "流程图没有可预览 Mermaid"
            found[name] = artifact
        assert set(found) == NAMES, "三份 Markdown 成果不完整"
        return found

    try:
        save()
        if not args.resume:
            response = api("POST", f"/assistant/sessions/{chat}/messages", json={
                "projectId": project, "text": "请根据本项目模拟采购制度.md梳理业务，输出业务流程图、业务缺口报告、业务梳理报告三个Markdown文件。将完整梳理固化成可重复执行的工序并实际执行一次。本项目仅有合成材料；不联网，不操作外部系统。",
                "page": "project-home", "executionMode": "AUTO", "requestId": report["requestId"]})
            report["agentRunId"] = response["run"]["id"]
            save()
        wait(lambda id: api("GET", f"/assistant/runs/{id}"), report["agentRunId"])
        current = state()
        definition = current["definition"]
        assert definition, "无固定实现"
        first = next(run for run in reversed(current["runs"]) if run["definitionId"] == definition["id"] and run["status"] == "SUCCEEDED")
        first_outputs = outputs(first, "5000")
        assert api("GET", f"/projects/{project}/tacit")["revision"] == 0, "新任务写入了旧台账"
        report["firstRun"] = "passed"
        report["definitionId"] = definition["id"]
        save()
        if not report.get("replayRunId"):
            assert not report.get("replayRequestId"), "上一轮重跑提交结果不明确，禁止再次提交"
            if not resource:
                resource = next(binding["resourceId"] for step in definition["implementation"]["steps"] for binding in step["inputs"] if binding.get("resourceId"))
            doc = api("GET", f"/native-documents/files/{resource}")
            assert doc["name"] == "模拟采购制度.md" and doc["content"] == source, "源文件不是本次合成验收材料，停止修改"
            report["sourceId"] = resource
            api("PUT", f"/native-documents/files/{resource}", json={"expectedVersion": doc["version"], "content": source.replace("5000", "8000")})
            report["replayRequestId"] = str(uuid.uuid4())
            save()
            replay = api("POST", f"/projects/{project}/works/{chat}/implementation/runs", json={"definitionId": definition["id"], "requestId": report["replayRequestId"]})
            report["replayRunId"] = replay["id"]
            save()
        completed = wait(lambda id: next((run for run in state()["runs"] if run["id"] == id), None), report["replayRunId"])
        outputs(completed, "8000")
        for name, artifact in first_outputs.items():
            old = api("GET", f"/native-documents/files/{artifact['resourceId']}?requestedVersion={artifact['version']}")
            if name != "业务缺口报告.md":
                assert "5000" in old["content"].replace(",", "").replace("，", ""), "历史成果被覆盖"
            else:
                assert "紧急" in old["content"], "历史缺口报告不可用"
        assert state()["definition"]["hash"] == definition["hash"], "重跑意外修改固定定义"
        report["status"] = "passed"
    except Exception as error:
        report["status"] = "failed"
        report["reason"] = str(error)[:250]
    finally:
        save()
    print(json.dumps({"status": report["status"], "report": str(report_path)}, ensure_ascii=False))
    return int(report["status"] != "passed")


if __name__ == "__main__":
    raise SystemExit(main())
