import base64
import hashlib
from types import SimpleNamespace
from unittest.mock import AsyncMock
import pytest

from app.browser_agent.attachments import (
    AttachmentInfo, decode_payloads, materialize, validate_attachment_actions,
    validate_replay_manifest, upload_target, set_files)
from app.browser_agent.flow_tools import register


class Registry:
    def __init__(self):self.actions={}
    def action(self,_description):
        def register_action(fn):self.actions[fn.__name__]=fn;return fn
        return register_action


def info(alias,name,content):
    return AttachmentInfo(alias=alias,name=name,size=len(content),sha256=hashlib.sha256(content).hexdigest())


def test_attachment_manifest_is_version_content_checked_and_paths_rejected(tmp_path):
    item=info("report","报告.md",b"new report")
    payloads=decode_payloads([item],{"report":base64.b64encode(b"new report").decode()})
    files=materialize(tmp_path,[item],payloads)
    assert files["report"][1].read_bytes()==b"new report"
    assert files["report"][1].name=="报告.md"
    with pytest.raises(ValueError,match="校验"):
        decode_payloads([item],{"report":base64.b64encode(b"bad report").decode()})
    with pytest.raises(ValueError):
        info("report","../../other",b"x")
    with pytest.raises(ValueError):
        decode_payloads([item],{"other":"eA=="})
    with pytest.raises(ValueError):
        materialize(tmp_path,[item],{})
    with pytest.raises(ValueError):
        validate_replay_manifest({"attachmentAliases":["report","second"]},[item])


def record(name,args):
    return {"model_output":{"action":[{name:args}]}}


def test_fixed_attachment_alias_contract_prevents_missing_or_repeated_file():
    attach=record("workflow_attach",{"index":3,"aliases":["one","two"]})
    verify=record("workflow_verify_attachments",{})
    send=record("workflow_click",{"index":8,"operation":"send","effect":"write"})
    validate_attachment_actions({"history":[attach,verify,send]},["one","two"])
    for history,aliases in [
        ([send,attach,verify],["one","two"]),([attach,send],["one","two"]),
        ([attach,attach,verify,send],["one","two"]),([attach,verify,send],["one"]),
        ([attach,verify,send],[])]:
        with pytest.raises(ValueError):validate_attachment_actions({"history":history},aliases)


@pytest.mark.asyncio
async def test_browser_tools_upload_only_scoped_files_and_require_verified_draft(tmp_path,monkeypatch):
    from test_attachment_evidence import snapshot
    monkeypatch.setattr("app.browser_agent.attachment_evidence.POLL_DELAYS",(0,0))
    entries=[info("one","报告.md",b"one"),info("two","缺口.md",b"two")]
    paths=materialize(tmp_path,entries,{"one":b"one","two":b"two"})
    target=SimpleNamespace(backend_node_id=24,frame_id=None,attributes={"multiple":""})
    dom=SimpleNamespace(selector_map={5:target},llm_representation=lambda:"报告.md 缺口.md")
    state=SimpleNamespace(url="https://example.org/mail",dom_state=dom)
    setter=AsyncMock()
    page=SimpleNamespace(getFrameTree=AsyncMock(return_value={"frameTree":{"frame":{"id":"root","url":state.url}}}))
    layout=AsyncMock(return_value=snapshot())
    session=SimpleNamespace(session_id="test",cdp_client=SimpleNamespace(send=SimpleNamespace(Page=page,DOM=SimpleNamespace(setFileInputFiles=setter),DOMSnapshot=SimpleNamespace(captureSnapshot=layout))))
    browser=SimpleNamespace(get_browser_state_summary=AsyncMock(return_value=state),
        find_file_input_near_element=lambda node:node,is_file_input=lambda _:True,get_or_create_cdp_session=AsyncMock(return_value=session))
    tools=Registry()
    values=register(tools,browser,object(),AsyncMock(),[],"AUTO",attachments=paths,attachment_hosts={"example.org"})
    with pytest.raises(ValueError,match="附件"):values.require_attachments()
    rejected=await tools.actions["workflow_attach"](5,["unknown"])
    assert rejected.error and rejected.metadata["preflightRejected"]
    setter.assert_not_awaited()
    attached=await tools.actions["workflow_attach"](5,["one","two"])
    assert not attached.error
    setter.assert_awaited_once_with(params={"files":[str(paths["one"][1]),str(paths["two"][1])],"backendNodeId":24},session_id="test")
    with pytest.raises(ValueError):values.require_attachments()
    # The formerly lossy model representation can omit the attachments;
    # real layout evidence must still verify the current draft.
    dom.llm_representation=lambda:"Empty DOM tree"
    layout.return_value=snapshot(["报告.md","缺口.md"])
    assert not (await tools.actions["workflow_verify_attachments"]()).error
    values.require_attachments()
    assert (await tools.actions["workflow_attach"](5,["one"])).error
    assert setter.await_count==1
    state.url="https://unapproved.example/mail"
    with pytest.raises(ValueError,match="授权"):await upload_target(browser,5,{"example.org"})


def test_attachment_procedure_freezes_only_aliases_and_not_file_bytes():
    import copy
    from app.browser_agent.runtime import BrowserGoal
    from app.browser_agent.procedure_v2 import compile_flow
    from app.browser_agent.procedure import bind_procedure
    goal=BrowserGoal(url="https://example.org/",goal="upload synthetic reports",approval_mode="AUTO",
                     attachment_manifest=[info("report","报告.md",b"private synthetic content")])
    def step(name,args):
        action={name:args}
        return {"model_output":{"action":[action]},"state":{"url":"https://example.org/","interacted_element":[{"attributes":{"type":"file"}} if "index" in args else None]},
                "result":[{"metadata":{"executedAction":copy.deepcopy(action)}}]}
    history={"history":[step("workflow_attach",{"index":1,"aliases":["report"]}),step("workflow_verify_attachments",{}),
                        step("workflow_click",{"index":2,"operation":"send","effect":"write"})]}
    bundle=compile_flow(history,goal)
    assert bundle["attachmentAliases"]==["report"]
    assert "attachment:report" in bundle["effects"]["writeOperations"]
    assert b"private synthetic content" not in __import__("json").dumps(bundle).encode()
    assert goal.attachment_manifest[0].sha256 not in __import__("json").dumps(bundle)
    assert bind_procedure(bundle,{})


def test_finalizer_keeps_successful_attachment_receipts_in_original_order():
    import copy,json
    from app.browser_agent.runtime import BrowserGoal
    from app.browser_agent.finalization import FinalFlow,FinalStep,evidence,assemble
    goal=BrowserGoal(url="https://example.org/",goal="upload synthetic report",approval_mode="AUTO",
                     attachment_manifest=[info("report","报告.md",b"fixture")])
    def step(name,args):
        action={name:args}
        element={"node_id":1,"backend_node_id":1,"frame_id":None,"node_type":1,"node_value":"","node_name":"INPUT",
                 "bounds":None,"x_path":"/html/body/input","element_hash":1,"attributes":{"type":"file"}} if "index" in args else None
        return {"model_output":{"action":[action]},"state":{"url":"https://example.org/","interacted_element":[element]},
                "result":[{"metadata":{"executedAction":copy.deepcopy(action)}}]}
    h={"history":[step("workflow_attach",{"index":1,"aliases":["report"]}),step("workflow_verify_attachments",{}),
                  step("workflow_click",{"index":2,"operation":"send","effect":"write"}),step("done",{"success":True})]}
    h["history"][-1]["result"][0]["success"]=True
    records,writes=evidence(h)
    assert writes==["1:0","3:0"]
    plan=FinalFlow(summary="fixture",steps=[FinalStep(source=source,tool=record["tool"],arguments_json=json.dumps(record["args"])) for source,record in records.items()])
    bundle=assemble(plan,records,writes,h,goal)
    assert bundle["attachmentAliases"]==["report"]


def test_auto_attachment_draft_requires_independent_business_verification(tmp_path):
    import copy
    from app.browser_agent.live_draft import LiveDraft
    from app.browser_agent.runtime import BrowserGoal
    goal=BrowserGoal(url="https://example.org/",goal="upload synthetic report",approval_mode="AUTO",
                     attachment_manifest=[info("report","报告.md",b"fixture")])
    def step(name,args):
        action={name:args}
        element={"node_id":1,"backend_node_id":1,"frame_id":None,"node_type":1,"node_value":"","node_name":"INPUT",
                 "bounds":None,"x_path":"/html/body/input","element_hash":1,"attributes":{"type":"file"}} if "index" in args else None
        return {"model_output":{"action":[action]},"state":{"url":"https://example.org/","interacted_element":[element]},
                "result":[{"metadata":{"executedAction":copy.deepcopy(action)}}]}
    history={"history":[step("workflow_attach",{"index":1,"aliases":["report"]}),step("workflow_verify_attachments",{}),
                        step("workflow_click",{"index":2,"operation":"send","effect":"write"}),step("done",{"success":True})]}
    history["history"][-1]["result"][0]["success"]=True
    draft=LiveDraft(tmp_path/"demo.draft.json","fixture",goal,tmp_path/"history.json")
    state=draft.observe(history)
    assert state["state"]=="VALIDATED_DRAFT"
    with pytest.raises(ValueError,match="独立业务结果核验"):draft.seal(history)
    draft.state["businessVerification"]="independent_verifier_passed"
    bundle=draft.seal(history)
    assert bundle["approval_mode"]=="AUTO"
    assert bundle["validation"]["businessOutcome"]=="independent_verifier_passed"


@pytest.mark.asyncio
async def test_supervised_attachment_preparation_requires_approval_and_cannot_resubmit(tmp_path,monkeypatch):
    from test_attachment_evidence import snapshot
    monkeypatch.setattr("app.browser_agent.attachment_evidence.POLL_DELAYS",(0,0))
    entry=info("one","报告.md",b"fixture")
    paths=materialize(tmp_path,[entry],{"one":b"fixture"})
    target=SimpleNamespace(backend_node_id=24,frame_id=None,attributes={"multiple":""})
    dom=SimpleNamespace(selector_map={5:target},llm_representation=lambda:"报告.md")
    state=SimpleNamespace(url="https://example.org/mail",dom_state=dom)
    setter=AsyncMock()
    page=SimpleNamespace(getFrameTree=AsyncMock(return_value={"frameTree":{"frame":{"id":"root","url":state.url}}}))
    layout=AsyncMock(return_value=snapshot())
    session=SimpleNamespace(session_id="test",cdp_client=SimpleNamespace(send=SimpleNamespace(Page=page,DOM=SimpleNamespace(setFileInputFiles=setter),DOMSnapshot=SimpleNamespace(captureSnapshot=layout))))
    browser=SimpleNamespace(get_browser_state_summary=AsyncMock(return_value=state),
        find_file_input_near_element=lambda node:node,is_file_input=lambda _:True,get_or_create_cdp_session=AsyncMock(return_value=session))
    tools=Registry();approval=AsyncMock(return_value={'decision':'approved'})
    values=register(tools,browser,object(),approval,[],"AUTO",attachments=paths,attachment_hosts={"example.org"})
    values.require_supervision()
    assert not (await tools.actions["workflow_attach"](5,["one"])).error
    approval.assert_awaited_once();assert approval.call_args.args[1]=='APPROVAL'
    layout.return_value=snapshot(["报告.md"])
    assert not (await tools.actions["workflow_verify_attachments"]()).error
    blocked=await tools.actions["workflow_click"](5,"send","write")
    assert blocked.error and "确认" in blocked.error
    values.attachment_checkpoint.submission='DISPATCHED'
    repeated=await tools.actions["workflow_click"](5,"different_operation","write")
    assert repeated.error and ("提交" in repeated.error or "只读" in repeated.error)
    assert (await tools.actions["workflow_attach"](5,["one"])).error
    assert setter.await_count==1
