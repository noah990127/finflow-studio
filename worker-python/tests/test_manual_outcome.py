import base64
from unittest.mock import AsyncMock

import pytest

from app.browser_agent.attachment_evidence import AttachmentCheckpoint
from app.browser_agent.execution_progress import source_submission_state
from app.browser_agent.interaction import BrowserTaskFailure
from app.browser_agent.manual_outcome import needs_manual_review, reconcile_manual_outcome
from app.browser_agent.finalization import evidence


def test_only_known_navigation_can_continue_automatically():
    assert not needs_manual_review(None)
    assert not needs_manual_review({'unsupported':False,'count':2})
    assert needs_manual_review({'unsupported':True,'count':0})
    assert needs_manual_review({})


@pytest.mark.asyncio
async def test_manual_send_toast_does_not_prove_pinned_attachments():
    checkpoint=AttachmentCheckpoint({'one':'one.md','two':'two.md','three':'three.md'},{'example.org'})
    events=[]
    async def progress(e):
        events.append(e)
        if e.get('safeBoundary'):return {'unsupported':True,'count':0}
    # Even a positive independent page-verifier result cannot prove the bytes
    # of previously existing attachments after unsupported manual operation.
    verifier=AsyncMock(return_value='当前页面显示已发送；有三个同名附件')
    prior={'name':'delivery_result.md','mimeType':'text/markdown','bytes':'cHJpb3I='}
    result=await reconcile_manual_outcome(checkpoint,progress,verifier,[prior],'人工操作尚未证明')
    assert result['partial'] and result['failureCode']=='MANUAL_RESULT_UNVERIFIED'
    assert result['procedureState']=='NOT_GENERATED'
    assert not checkpoint.selected and not checkpoint.verified
    assert checkpoint.submission=='UNCERTAIN'
    assert result['files'][0]==prior
    report=base64.b64decode(result['files'][-1]['bytes']).decode()
    assert '同名文件' in report and '不要重复提交' in report
    assert sum(bool(e.get('safeBoundary')) for e in events)==1
    verifier.assert_awaited_once()
    assert events[-1]['manualOutcome']['state']=='REVIEW_REQUIRED'


@pytest.mark.asyncio
async def test_human_altered_previously_verified_draft_invalidates_receipts():
    checkpoint=AttachmentCheckpoint({'one':'one.md'},{'example.org'})
    checkpoint.selected.add('one');checkpoint.verified.add('one')
    checkpoint.submission='DISPATCHED'
    async def progress(e):return {'unsupported':True,'count':0} if e.get('safeBoundary') else None
    verifier=AsyncMock(side_effect=BrowserTaskFailure('OUTCOME_NOT_VERIFIED','页面未确认'))
    result=await reconcile_manual_outcome(checkpoint,progress,verifier,[],'人工变更')
    assert checkpoint.submission=='UNCERTAIN' and checkpoint.selected=={'one'}
    assert checkpoint.verified==set() and result['partial']
    assert verifier.await_count==2


@pytest.mark.asyncio
async def test_non_attachment_result_can_be_verified_but_not_frozen():
    checkpoint=AttachmentCheckpoint({},set())
    result=await reconcile_manual_outcome(checkpoint,AsyncMock(),AsyncMock(return_value='可确认结果'),[],'人工操作')
    assert not result['partial'] and result['procedureState']=='NEEDS_REVIEW'
    assert 'procedure' not in result


def test_manual_uncertainty_is_durable_and_blocks_compilation():
    history={'manualOutcome':'UNKNOWN','history':[]}
    assert source_submission_state(history)=='UNKNOWN'
    with pytest.raises(ValueError,match='人工操作'):
        evidence(history)


@pytest.mark.asyncio
async def test_runtime_stops_old_action_and_all_later_actions_after_unknown_handoff(monkeypatch,tmp_path):
    """Exercise the real runtime/tool boundary with a scripted SDK agent."""
    import hashlib
    import json
    from types import SimpleNamespace as NS
    import browser_use
    from app.browser_agent.runtime import BrowserUseRuntime,BrowserGoal
    from app.browser_agent.attachments import active_payloads
    from app.browser_agent import navigation, recovery, element_receipts, verification

    class Browser:
        def __init__(self,**_):pass
        async def start(self):pass
        async def kill(self):pass
        async def get_browser_state_summary(self,**_):return NS(url='https://example.org/',dom_state=NS(selector_map={}))
    sent=[]
    async def forbidden(*args,**kwargs):
        sent.append('SDK action dispatched')
        raise AssertionError('no action may dispatch after unknown handoff')
    monkeypatch.setattr(browser_use.Tools,'act',forbidden)
    class Agent:
        def __init__(self,tools,**_):
            self.tools=tools;self.state=NS(n_steps=1)
        async def run(self,**_):
            model=self.tools.registry.create_action_model()
            first=await self.tools.act(model(workflow_click={'index':1,'operation':'ambiguous_ok','effect':'read'}))
            assert first.is_done and first.success is False
            second=await self.tools.act(model(workflow_click={'index':2,'operation':'send','effect':'write'}))
            assert second.is_done and second.success is False
            return NS(is_successful=lambda:False)
        def save_history(self,path):open(path,'w').write(json.dumps({'history':[]}))
    monkeypatch.setattr(browser_use,'Browser',Browser)
    monkeypatch.setattr(browser_use,'Agent',Agent)
    monkeypatch.setattr(navigation,'navigate_entry',AsyncMock())
    monkeypatch.setattr(recovery,'login_required',lambda _:False)
    monkeypatch.setattr(element_receipts,'capture_element',AsyncMock(return_value=None))
    monkeypatch.setattr(verification,'verify_result',AsyncMock(return_value='当前显示同名附件'))
    monkeypatch.setenv('BROWSER_MODEL_API_KEY','test-synthetic-key')
    data=b'synthetic report'
    spec=BrowserGoal(url='https://example.org/',goal='核验示例',approval_mode='AUTO',
        attachment_manifest=[{'alias':'report','name':'report.md','size':len(data),'sha256':hashlib.sha256(data).hexdigest()}])
    token=active_payloads.set({'report':data})
    events=[]
    async def progress(event):
        events.append(event)
        if isinstance(event,dict) and event.get('safeBoundary'):
            return {'count':0,'unsupported':True}
    try:
        result=await BrowserUseRuntime().run(spec,tmp_path,progress,AsyncMock())
    finally:active_payloads.reset(token)
    assert not sent
    assert result['failureCode']=='MANUAL_RESULT_UNVERIFIED' and result['partial']
    assert json.loads((tmp_path/'history.json').read_text())['manualOutcome']=='UNKNOWN'
    assert any(isinstance(e,dict) and e.get('attachmentCheckpoint',{}).get('submissionState')=='UNCERTAIN' for e in events)


@pytest.mark.asyncio
async def test_attachment_completion_rejects_premature_done_and_retries_read_only_verification(monkeypatch,tmp_path):
    """Scripted SDK loop: no external network or native submission."""
    import hashlib
    import json
    from types import SimpleNamespace as NS
    import browser_use
    from browser_use.agent.views import ActionResult
    from app.browser_agent.runtime import BrowserUseRuntime,BrowserGoal
    from app.browser_agent.attachments import active_payloads
    from app.browser_agent import navigation,recovery,element_receipts,verification,flow_tools
    from app.browser_agent.live_draft import LiveDraft,active_draft

    class Browser:
        def __init__(self,**_):pass
        async def start(self):pass
        async def kill(self):pass
        async def get_browser_state_summary(self,**_):return NS(url='https://example.org/',dom_state=NS(selector_map={}))
    captured={};native_calls=[]
    real_register=flow_tools.register
    def register(*a,**kw):
        values=real_register(*a,**kw);captured['values']=values;return values
    monkeypatch.setattr(flow_tools,'register',register)
    async def native(self,action,*a,**kw):
        native_calls.append(action.model_dump(exclude_unset=True))
        return ActionResult(is_done=True,success=True,extracted_content='model guessed result')
    monkeypatch.setattr(browser_use.Tools,'act',native)
    class Agent:
        def __init__(self,tools,**_):self.tools=tools;self.state=NS(n_steps=1)
        async def run(self,**_):
            model=self.tools.registry.create_action_model()
            done=model(done={'text':'拟完成','success':True})
            early=await self.tools.act(done)
            assert early.error and '派发凭据' in early.error
            assert not native_calls
            cp=captured['values'].attachment_checkpoint
            cp.selected.add('report');cp.verified.add('report');cp.submission='DISPATCHED'
            first=await self.tools.act(done)
            assert first.error and '只读' in first.error and not native_calls
            assert cp.submission=='DISPATCHED'
            second=await self.tools.act(done)
            assert second.success and cp.submission=='BUSINESS_VERIFIED'
            assert len(native_calls)==1
            return NS(is_successful=lambda:True,final_result=lambda:'model guessed result')
        def save_history(self,path):open(path,'w').write(json.dumps({'history':[]}))
    monkeypatch.setattr(browser_use,'Browser',Browser)
    monkeypatch.setattr(browser_use,'Agent',Agent)
    monkeypatch.setattr(navigation,'navigate_entry',AsyncMock())
    monkeypatch.setattr(recovery,'login_required',lambda _:False)
    monkeypatch.setattr(element_receipts,'capture_element',AsyncMock(return_value=None))
    verifier=AsyncMock(side_effect=[BrowserTaskFailure('OUTCOME_NOT_VERIFIED','未找到确切回执'),'独立核验已完成'])
    monkeypatch.setattr(verification,'verify_result',verifier)
    monkeypatch.setenv('BROWSER_MODEL_API_KEY','test-synthetic-key')
    data=b'synthetic report'
    spec=BrowserGoal(url='https://example.org/',goal='示例业务结果核验',approval_mode='AUTO',
        attachment_manifest=[{'alias':'report','name':'report.md','size':len(data),'sha256':hashlib.sha256(data).hexdigest()}])
    token=active_payloads.set({'report':data})
    draft=LiveDraft(tmp_path/'draft.json','fixture',spec,tmp_path/'history.json')
    dt=active_draft.set(draft)
    try:
        result=await BrowserUseRuntime().run(spec,tmp_path,AsyncMock(return_value=None),AsyncMock())
    finally:
        active_payloads.reset(token);active_draft.reset(dt)
    assert result['text']=='独立核验已完成'
    assert verifier.await_count==2
