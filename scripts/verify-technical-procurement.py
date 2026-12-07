"""Real platform mixed-workflow acceptance, using an isolated local mailbox fixture.

Starts a new test project from the supplied procurement PDF. The only permitted
recipient is the reserved test address and only the local fixture can receive
files. Uses ordinary platform APIs, including the exact mock-domain approval.
Never sends real email or reads existing user mailbox data.
"""
import argparse
import hashlib
import json
import os
import time
import uuid
from pathlib import Path
import requests

ROOT=Path(__file__).resolve().parents[1]
DOMAIN="nexus-mail-fixture.test"
RECIPIENT="test-recipient@example.test"
SUBJECT="Nexus procurement technical workflow acceptance"
BODY="Synthetic procurement modeling acceptance. Not an actual approval or email."
NAMES={"采购业务流程图.md","采购业务缺口报告.md","采购业务梳理报告.md"}
ACTIVE={"RUNNING","QUEUED","CANCEL_REQUESTED","WAITING_CONFIRMATION"}

def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source",type=Path,required=True)
    parser.add_argument("--base-url",default="http://127.0.0.1:8080")
    parser.add_argument("--timeout",type=int,default=1000)
    parser.add_argument("--resume",action="store_true",help="Poll the saved request; do not start another submission.")
    parser.add_argument("--replay",action="store_true",help="Execute the saved immutable definition once in the isolated fixture.")
    parser.add_argument("--report",type=Path,default=ROOT/".run/technical-procurement-acceptance.json")
    parser.add_argument("--continue-generation",action="store_true",help="Resume only pre-browser generation after checking zero simulated submissions")
    parser.add_argument("--resume-replay",action="store_true",help="Resume a failed replay before any new simulated submission")
    parser.add_argument("--fixture-baseline",type=int,default=0,help="Exact count of existing isolated fixture receipts before a new case")
    parser.add_argument("--subject",default=SUBJECT,help="Unique subject of a new isolated fixture case")
    args=parser.parse_args()
    path=args.report
    account=os.getenv("FINFLOW_TEST_USERNAME","test1")
    password=os.getenv("FINFLOW_TEST_PASSWORD") or dict(line.split("=",1) for line in (ROOT/".finflow-test-accounts").read_text().splitlines() if line and not line.startswith("#"))[account]
    http=requests.Session();http.trust_env=False
    def api(method,url,**kw):
        response=http.request(method,args.base_url.rstrip("/")+"/api"+url,timeout=120,**kw)
        if not response.ok:raise RuntimeError(f"{method} {url.split('?')[0]}: HTTP {response.status_code} {response.text[:250]}")
        return response.json()
    def fixture():
        response=http.get("http://127.0.0.1:8927/api/results",timeout=10);response.raise_for_status();return response.json()["records"]
    api("POST","/auth/login",json={"username":account,"password":password})
    if args.resume or args.replay or args.continue_generation or args.resume_replay:
        report=json.loads(path.read_text());assert report["syntheticMailbox"] and report.get("runId")
        baseline=report.get("fixtureBaseline",0);subject=report.get("subject",SUBJECT)
    else:
        baseline=args.fixture_baseline;subject=args.subject
        existing=fixture();assert baseline>=0 and len(existing)==baseline,"unexpected fixture receipts; never repeat an uncertain submission"
        assert all(r["subject"]!=subject for r in existing),"new test case requires a unique subject"
        project=api("POST","/projects",json={"name":"技术优先采购验收 "+time.strftime("%m%d-%H%M%S"),"description":"原采购PDF；独立本地模拟邮件交付，不涉及真实邮件"})["id"]
        chat=api("POST",f"/projects/{project}/assistant/sessions",json={"title":"采购业务知识建模与交付"})["id"]
        source=api("POST",f"/projects/{project}/files",files={"file":("采购发文.pdf",args.source.read_bytes(),"application/pdf")})
        report={"projectId":project,"sessionId":chat,"sourceId":source["id"],"syntheticMailbox":True,"fixtureBaseline":baseline,"subject":subject,"status":"running","requestId":str(uuid.uuid4())}
        path.write_text(json.dumps(report,ensure_ascii=False,indent=2))
        goal=("根据当前项目的采购发文.pdf做完整业务知识建模，识别业务对象、角色职责、规则、状态、数据关系、流程分支，输出采购业务流程图.md、采购业务缺口报告.md、采购业务梳理报告.md三份Markdown。所有结论须有原文依据，未明确标待确认，不自行假设。"
              "按平台技术优先方式规划全部组件和动态绑定，再翻译成两个业务工序。三份成果通过质量验收后，使用独立模拟邮箱 http://"+DOMAIN+":8927/，仅发送本轮三个实际成果附件至 "+RECIPIENT+"，主题「"+subject+"」，正文「"+BODY+"」。这是封闭本地模拟验证，不连接真实QQ，不发送实际邮件。只提交一次，核对本轮附件和实际回执，自动固化。")
        result=api("POST",f"/assistant/sessions/{chat}/messages",json={"projectId":project,"text":goal,"page":"project-home","executionMode":"AUTO","requestId":report["requestId"]})
        report.update(runId=result["run"]["id"],contextVersions=result["context"]["resourceVersions"])
        path.write_text(json.dumps(report,ensure_ascii=False,indent=2))
        print("NEW PROJECT",project,"RUN",report["runId"],flush=True)
    project=report["projectId"];chat=report["sessionId"];runId=report["runId"]
    def save():path.write_text(json.dumps(report,ensure_ascii=False,indent=2))
    def state():return api("GET",f"/projects/{project}/works/{chat}/implementation")
    deadline=time.monotonic()+args.timeout
    if args.replay or args.resume_replay:
        assert report["status"]=="passed" and report["exactAttachmentBytesVerified"]
        original_definition=report["definitionId"]
        route=f"/projects/{project}/works/{chat}/implementation"
        initial=state();assert initial["definition"]["id"]==original_definition
        assert initial["definition"]["hash"]==report["definitionHash"]
        if args.resume_replay:
            assert len(fixture())==baseline+1,"do not replay uncertain external actions"
            prior=next(r for r in initial["runs"] if r["id"]==report["replayRunId"])
            assert prior["status"]=="FAILED" and prior["canResume"]
            report.setdefault("priorReplayRuns",[]).append({"id":prior["id"],"error":prior["error"]});report["replayRequestId"]=str(uuid.uuid4());save()
            resumed=api("POST",route+"/runs/"+prior["id"]+"/resume",json={"requestId":report["replayRequestId"]});report["replayRunId"]=resumed["id"];save();print("RESUME REPLAY",resumed["id"],flush=True)
        if not report.get("replayRequestId"):
            assert len(fixture())==baseline+1
            report["replayRequestId"]=str(uuid.uuid4());save()
        if not report.get("replayRunId"):
            existing=next((r for r in initial["runs"] if r["requestId"]==report["replayRequestId"]),None)
            if existing is None:
                assert len(fixture())==baseline+1
                existing=api("POST",route+"/runs",json={"definitionId":original_definition,"requestId":report["replayRequestId"]})
            report["replayRunId"]=existing["id"];save()
            print("REPLAY",existing["id"],flush=True)
        try:
            while time.monotonic()<deadline:
                current=state();definition=current["definition"]
                assert definition["id"]==original_definition and definition["hash"]==report["definitionHash"],"definition mutated"
                run=next(r for r in current["runs"] if r["id"]==report["replayRunId"])
                report["replayStatus"]=run["status"];save()
                if run["status"]=="WAITING_INPUT":
                    raise RuntimeError("replay requested manual interaction; preserve state")
                if run["status"] in {"FAILED","CANCELED"}:
                    report["replayCanResume"]=run["canResume"];save()
                    raise RuntimeError(run["error"])
                if run["status"]=="SUCCEEDED":break
                time.sleep(4)
            else:raise TimeoutError("replay timed out; do not restart")
            records=fixture();assert len(records)==baseline+2,"require one new simulated submission"
            record=records[-1];assert record["recipient"]==RECIPIENT and record["subject"]==subject and record["body"]==BODY
            assert {a["name"] for a in record["attachments"]}==NAMES
            expected={}
            for stage in run["stages"]:
                bound=stage.get("output")
                if not bound or bound.get("name") not in NAMES:continue
                response=http.get(args.base_url.rstrip("/")+f"/api/files/{bound['resourceId']}/download",params={"version":bound["version"]},timeout=120);response.raise_for_status()
                expected[bound["name"]]=(len(response.content),hashlib.sha256(response.content).hexdigest())
            assert expected=={a["name"]:(a["bytes"],a["sha256"]) for a in record["attachments"]},"replayed attachment bytes differ"
            assert all(s["status"]=="SUCCEEDED" for s in run["businessStages"])
            assert definition["verified"],"fixed definition not verified"
            report.update(replayExactAttachmentBytesVerified=True,replaySameDefinition=True,replayBusinessStages=[{"id":s["id"],"status":s["status"]} for s in run["businessStages"]],replayQuality=run["quality"]["status"],definitionVerified=True,totalSubmissionCount=2);report.pop("replayReason",None);report.pop("replayCanResume",None);save()
            print(json.dumps(report,ensure_ascii=False),flush=True)
            return
        except BaseException as exc:
            report["replayReason"]=str(exc)[:350];save();raise
    if args.continue_generation:
        assert len(fixture())==baseline and not api("GET",f"/browser/agent-tasks?sessionId={chat}"),"external task exists; never resume blindly"
        previous=api("GET",f"/assistant/runs/{runId}");assert previous["status"]=="FAILED"
        report.setdefault("priorRuns",[]).append({"id":runId,"reason":previous["resultSummary"]});report["requestId"]=str(uuid.uuid4());report["status"]="running";save()
        current=api("POST",f"/assistant/sessions/{chat}/messages",json={"projectId":project,"text":"继续执行","page":"project-home","executionMode":"AUTO","requestId":report["requestId"]});runId=current["run"]["id"];report.update(runId=runId,contextVersions=current["context"]["resourceVersions"]);save()
    approved=set(report.get("approvedPlans",[]))
    try:
        while time.monotonic()<deadline:
            run=api("GET",f"/assistant/runs/{runId}")
            if run["status"]=="WAITING_CONFIRMATION":
                plan=api("GET",f"/assistant/plans/{run['planId']}")
                key=plan["planHash"]
                if key not in approved:
                    pending=[s for s in plan["steps"] if s["requiresConfirmation"] and s["status"]=="PENDING"]
                    assert len(pending)==1 and pending[0]["tool"]=="browser.delegate","unexpected approval; fixture only"
                    a=pending[0]["arguments"];assert a["url"]==f"http://{DOMAIN}:8927/" and RECIPIENT in a["goal"]
                    assert len(a["attachment_refs"])==3 and set(a.get("allowed_domains",[]))<={DOMAIN}, "unsafe or incomplete mock scope"
                    api("POST",f"/assistant/plans/{plan['id']}/confirm",json={"planVersion":plan["version"],"planHash":key,"idempotencyKey":str(uuid.uuid4()),"expectedResourceVersions":report["contextVersions"],"rememberBrowserAuthorization":False})
                    approved.add(key);report["approvedPlans"]=list(approved);report["boundAttachments"]=a["attachment_refs"];save()
            if run["status"] not in ACTIVE:
                report["agentStatus"]=run["status"];save()
                assert run["status"]=="SUCCEEDED",run["resultSummary"]
                # AUTO may already have legitimate fixture authorization and
                # never enter WAITING_CONFIRMATION. Always read the actual
                # dispatched plan, not a guessed list of output names.
                plan=api("GET",f"/assistant/plans/{run['planId']}")
                delivery=[s["arguments"] for s in plan["steps"] if s["tool"]=="browser.delegate"]
                assert len(delivery)==1 and len(delivery[0]["attachment_refs"])==3
                assert delivery[0]["url"]==f"http://{DOMAIN}:8927/" and RECIPIENT in delivery[0]["goal"]
                report["boundAttachments"]=delivery[0]["attachment_refs"];save()
                break
            time.sleep(2)
        else:raise TimeoutError("coordinator timeout; keep original request")
        while time.monotonic()<deadline:
            tasks=api("GET",f"/browser/agent-tasks?sessionId={chat}")
            if tasks:
                assert len(tasks)==1,"unexpected multiple browser tasks"
                task=tasks[0];report["browserTaskId"]=task["id"];report["browserState"]=task["status"]["state"];save()
                if report["browserState"]=="input-required":
                    meta=task.get("metadata",{});interaction=meta.get("interaction",{})
                    assert interaction.get("kind")=="APPROVAL" and RECIPIENT in interaction.get("message",""),"unexpected manual step; no automatic takeover"
                    api("POST",f"/browser/agent-tasks/{task['id']}/approve",json={"promptId":meta["promptId"]})
                elif report["browserState"] in ("failed","canceled","rejected"):
                    raise RuntimeError("browser did not complete; preserve original receipt and never resend")
                elif report["browserState"]=="completed":
                    impl=state().get("definition")
                    if impl and len(impl["implementation"].get("businessStages",[]))==2 and len(impl["implementation"]["steps"])>=6:
                        report["definitionId"]=impl["id"];report["definitionHash"]=impl["hash"]
                        steps=impl["implementation"]["steps"]
                        assert [s["kind"] for s in steps[:5]]==["PROMPT","QUALITY","TOOL","TOOL","TOOL"],"expected evidence-first definition"
                        assert all(json.loads(s["code"])["tool"]=="document.model_view" for s in steps[2:5]);report["structuredEvidenceModel"]=True;save();break
            time.sleep(3)
        else:raise TimeoutError("browser/compilation timed out; preserve original")
        records=fixture();assert len(records)==baseline+1,"exactly one simulated submission required"
        record=records[-1];assert record["recipient"]==RECIPIENT and record["subject"]==subject and record["body"]==BODY
        assert {a["name"] for a in record["attachments"]}==NAMES
        refs=report.get("boundAttachments")
        assert refs and len(refs)==3,"missing exact dispatched attachment refs"
        if refs:
            expected=[]
            for ref in refs:
                info=api("GET",f"/files/{ref['resourceId']}")
                response=http.get(args.base_url.rstrip("/")+f"/api/files/{ref['resourceId']}/download",params={"version":ref["version"]},timeout=120);response.raise_for_status()
                expected.append({"name":info["name"],"bytes":len(response.content),"sha256":hashlib.sha256(response.content).hexdigest()})
            assert {x["name"]:(x["bytes"],x["sha256"]) for x in expected}=={x["name"]:(x["bytes"],x["sha256"]) for x in record["attachments"]}
            report["exactAttachmentBytesVerified"]=True
        report["submissionCount"]=len(records)-baseline;report["status"]="passed";report.pop("reason",None);save()
        print(json.dumps(report,ensure_ascii=False),flush=True)
    except BaseException as e:
        report["status"]="failed";report["reason"]=str(e)[:350];save();raise
if __name__=="__main__":main()
