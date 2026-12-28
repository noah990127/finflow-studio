"""Probe a real, approved loopback Worker through a temporary Java site without per-feature model configuration.

Each explicit probe may incur inference charges. Only synthetic tasks from a disposable H2 database are used.
The script neither logs response bodies nor supplies personal model credentials.
"""
import argparse
from datetime import UTC, datetime, timedelta
from http.client import HTTPConnection
import json
from pathlib import Path
import runpy
import secrets
import tempfile
import time
from uuid import uuid4

helper = runpy.run_path(str(Path(__file__).with_name("verify-teamops-enterprise.py")))
CHECKS = ("meeting", "plan", "progress", "decision", "member")


def call(port, path, client=None, data=None):
    connection = HTTPConnection("127.0.0.1", port, timeout=360)
    try:
        connection.request("GET" if data is None else "POST", path, None if data is None else json.dumps(data),
                           client.headers if client else {"Content-Type": "application/json"})
        response = connection.getresponse()
        if response.status != 200:
            raise RuntimeError(f"HTTP {response.status}")
        return json.loads(response.read())
    finally:
        connection.close()


def member_check(port, person):
    project = person.call("/api/projects", {"name":"个人验收", "description":""}, expect=201)
    session = person.call(f"/api/projects/{project['id']}/assistant/sessions", {"title":"资料核对"}, expect=201)
    role = dict(name="核对员", instructions="用一句简短的中文提示下一步应检查哪些依据。")
    member = person.call("/api/assistant/crews", dict(id="", name=role["name"], roles=[role], version=0))
    path = f"/api/assistant/sessions/{session['id']}/crew-runs"
    body = dict(members=[dict(id=member["id"], version=member["version"])],
                input="准备核对本周销售数据，应该先收集什么？", requestId=str(uuid4()))
    run = call(port, path, person, body)
    deadline = time.monotonic()+360
    while run["status"] == "RUNNING" and time.monotonic()<deadline:
        time.sleep(1)
        run = call(port, path+"/"+run["id"], person)
    return run["status"] == "SUCCEEDED" and run["completed"] == 1 and run["outputs"][0].strip()


def verify(port, passwords, checks, model):
    tenant, project = helper["bootstrap"](port,*passwords)
    root = f"/api/teamops/{tenant}"
    manager = helper["Client"](port).login("organizer",passwords[0])
    owner = helper["Client"](port).login("alice",passwords[1])
    assert manager.call(root+"/execution/config")["model"]
    assert manager.call(root+"/decision-brief-config")["enabled"]
    due = (datetime.now(UTC)+timedelta(days=3)).isoformat()
    task = manager.call(root+"/tasks",helper["approved"](title="核对销售数据",description="汇总风险",
        criteria="给出报告",priority="P2",projectId=project,owner="alice",reviewer="organizer",dueAt=due))["task"]
    intake = dict(requestId=str(uuid4()),unitId="",projectId=project,text="请陈静核对销售数据并提交核对报告。",
                  title="验收",timeZone="Asia/Shanghai",consent=True,participants=["alice"],heldAt=datetime.now(UTC).isoformat())
    local = manager.call(root+"/intake",dict(intake,allowModel=False))
    assert local["mode"] == "RULES"
    goal = dict(projectId=project,projectVersion=1,objectiveVersion=0,objectiveId="",methodId="",unitId="",
                goal="制定客户满意度问卷并交付调研分析报告",dueAt=due)
    errors = []
    for name in checks:
        try:
            if name == "meeting":
                result = call(port, root+"/intake", manager, dict(intake,requestId=str(uuid4()),allowModel=True))
                passed = result["mode"] == "MODEL" and any(row["owner"]=="alice" for row in result["items"])
            elif name == "plan":
                result = call(port, root+"/execution/propose", manager, dict(goal=goal,useModel=True))
                passed = result["engine"]=="模型建议" and len(result["steps"])>=2
            elif name == "progress":
                result = call(port, root+"/execution/assist", owner,
                              dict(taskId=task["id"],version=task["version"],stageVersion=0,useModel=True))
                passed = result["engine"]=="模型建议" and result["draft"].strip()
            elif name == "decision":
                result = call(port, root+f"/tasks/{task['id']}/decision-brief", owner,
                              dict(taskVersion=task["version"],requestId=str(uuid4()),confirmed=True,
                                   question="本期应如何分配工作安排？"))
                passed = result["model"]==model and len(result["options"])>=2 and result["recommendation"].strip()
            else:
                passed = member_check(port, owner)
            if not passed:
                errors.append(name)
            print("PASS" if passed else "FAIL",name,flush=True)
        except (AssertionError, OSError, RuntimeError, KeyError, ValueError, IndexError, TypeError) as error:
            errors.append(name)
            print("FAIL", name, str(error) if type(error) is RuntimeError else type(error).__name__,flush=True)
    assert manager.call(root+"/tasks")["total"]==1, "A draft must not dispatch tasks"
    if errors:
        raise SystemExit("Failed probes: "+", ".join(errors))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--worker-port",type=int,required=True)
    parser.add_argument("--java",default="java")
    parser.add_argument("--jar",type=Path,default=helper["DEFAULT_JAR"])
    parser.add_argument("--probe",action="store_true",help="Authorize real model calls with synthetic inputs")
    parser.add_argument("--only",choices=CHECKS,nargs="+",default=CHECKS)
    args = parser.parse_args()
    if not __debug__ or not 0<args.worker_port<65536 or not args.jar.is_file():
        parser.error("Use an existing Java JAR, a valid loopback Worker port and Python without -O")
    health = call(args.worker_port,"/health")
    assert all(health.get(flag) is True for flag in ("continuousAgent","scopedAgent","workspaceText","workspaceTextSelected"))
    profile = call(args.worker_port,"/v1/fixed-work/model-snapshot",data={})
    assert profile["executor"]=="workspace-text-v1" and profile["provider"]=="workspace" and profile["tools"]==[]
    assert profile["runtime"] == health["agentRuntimeMode"]
    print("PASS shared site configuration",flush=True)
    if not args.probe:
        return
    passwords = [secrets.token_hex(24) for _ in range(2)]
    with tempfile.TemporaryDirectory(prefix="studio-workspace-model-") as tmp:
        with helper["backend"](args.java,args.jar.resolve(),Path(tmp),passwords[0],worker_port=args.worker_port) as port:
            verify(port,passwords,args.only,profile["model"])


if __name__ == "__main__":
    main()
