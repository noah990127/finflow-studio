"""Explicit rejection, correction, one new dispatch; unknown stays locked."""
from types import SimpleNamespace
from unittest.mock import AsyncMock
import pytest
from app.browser_agent.submission_evidence import ValidationSurface, BusinessFeedback, definite_rejection
from app.browser_agent.flow_tools import register
from test_browser_dataflow import Registry


@pytest.mark.asyncio
@pytest.mark.parametrize('notices,document,accepted', [
    (('The recipient address(es) are invalid. OK',), 1, True),
    (('Invalid field value',), 1, True),
    (('Network timeout',), 1, False),
    (('收件人地址无效',), 2, False),
    (('提交成功','收件人地址无效'), 1, False),
])
async def test_only_new_blocking_validation_same_document_unlocks(monkeypatch,notices,document,accepted):
    before=ValidationSurface('tab','https://fixture.test/form',1,())
    after=ValidationSurface('tab','https://fixture.test/form',document,notices)
    monkeypatch.setattr('app.browser_agent.submission_evidence.validation_surface',AsyncMock(return_value=after))
    monkeypatch.setattr('app.browser_agent.submission_evidence.asyncio.sleep',AsyncMock())
    decision=BusinessFeedback(outcome='REJECTED' if accepted else 'UNKNOWN',evidence_ref='F1',explicit_precommit_rejection=accepted)
    llm=SimpleNamespace(ainvoke=AsyncMock(return_value=SimpleNamespace(completion=decision)))
    assert bool(await definite_rejection(object(),before,llm)) is accepted


@pytest.mark.asyncio
async def test_stale_dialog_never_proves_rejection(monkeypatch):
    old=ValidationSurface('tab','https://fixture.test/form',1,('收件人地址无效',))
    monkeypatch.setattr('app.browser_agent.submission_evidence.validation_surface',AsyncMock(return_value=old))
    monkeypatch.setattr('app.browser_agent.submission_evidence.asyncio.sleep',AsyncMock())
    assert await definite_rejection(object(),old) is None


@pytest.mark.asyncio
@pytest.mark.parametrize('second_rejected',[False,True])
async def test_rejected_submission_requires_correction_and_bounded_retry(monkeypatch,second_rejected):
    tools=Registry()
    tools.registry=SimpleNamespace(create_action_model=lambda:lambda **kwargs:kwargs)
    def result():return SimpleNamespace(error=None,metadata={},long_term_memory=None)
    tools.act=AsyncMock(side_effect=[result(),result(),result()])
    browser=SimpleNamespace(get_browser_state_summary=AsyncMock(return_value=SimpleNamespace(dom_state=SimpleNamespace(selector_map={}))))
    attachments={'report':(SimpleNamespace(name='report.md'),None)}
    values=register(tools,browser,None,None,[],'AUTO',attachments=attachments)
    cp=values.attachment_checkpoint
    cp.selected.add('report');cp.verified.add('report')
    monkeypatch.setattr(cp,'verify',AsyncMock())
    monkeypatch.setattr('app.browser_agent.submission_evidence.validation_surface',AsyncMock(return_value=None))
    rejection={'state':'rejected','verified':True,'evidence':'Invalid field value','evidenceRef':'F1'}
    monkeypatch.setattr('app.browser_agent.submission_evidence.definite_rejection',AsyncMock(side_effect=[rejection,rejection if second_rejected else None]))
    monkeypatch.setattr('app.browser_agent.input_compat.bound_field_receipt',AsyncMock(return_value=object()))
    monkeypatch.setattr('app.browser_agent.input_compat.verify_bound_field',AsyncMock(return_value=True))
    monkeypatch.setattr('app.browser_agent.input_compat.verify_final_bound_field',AsyncMock(return_value=True))
    await tools.actions['workflow_input']('target','bound input')
    # Simulate the previously verified initial fill, then reject.
    values.put('prepared',{'type':'string'},'bound input')
    # Declared input is consumed only by a real bound fill.
    tools.act.side_effect=[result(),result(),result(),result()]
    await tools.actions['workflow_fill'](1,'{"source":"target","path":[]}')
    send=tools.actions['workflow_click']
    rejected=await send(2,'submit','write')
    assert rejected.error and cp.submission=='REJECTED'
    assert (await send(2,'submit','write')).error
    assert (await tools.actions['workflow_fill'](1,'{"source":"target","path":[]}')).error is None
    assert (await send(2,'different','write')).error
    final=await send(2,'submit','write')
    assert cp.submission==('REJECTED' if second_rejected else 'DISPATCHED')
    assert bool(final.error)==second_rejected
    assert (await send(2,'submit','write')).error
    assert tools.act.await_count==4


@pytest.mark.asyncio
async def test_native_timeout_never_reopens_preparation(monkeypatch):
    tools=Registry()
    tools.registry=SimpleNamespace(create_action_model=lambda:lambda **kwargs:kwargs)
    tools.act=AsyncMock(return_value=SimpleNamespace(error='timeout',metadata={},long_term_memory=None))
    browser=SimpleNamespace(get_browser_state_summary=AsyncMock(return_value=SimpleNamespace(dom_state=SimpleNamespace(selector_map={}))))
    values=register(tools,browser,None,None,[],'AUTO',attachments={'report':(SimpleNamespace(name='report.md'),None)})
    cp=values.attachment_checkpoint
    cp.selected.add('report');cp.verified.add('report')
    monkeypatch.setattr(cp,'verify',AsyncMock())
    monkeypatch.setattr('app.browser_agent.submission_evidence.validation_surface',AsyncMock(return_value=None))
    classifier=AsyncMock(return_value='fake rejection')
    monkeypatch.setattr('app.browser_agent.submission_evidence.definite_rejection',classifier)
    first=await tools.actions['workflow_click'](2,'submit','write')
    assert first.error and cp.submission=='UNCERTAIN'
    assert (await tools.actions['workflow_click'](2,'submit','write')).error
    assert (await tools.actions['workflow_fill'](1,'{"source":"missing","path":[]}')).error
    classifier.assert_not_awaited()
    tools.act.assert_awaited_once()

@pytest.mark.asyncio
@pytest.mark.parametrize("ref,affirmed",[("F9",True),("F1",False)])
async def test_semantic_model_cannot_unlock_using_invented_or_ambiguous_evidence(monkeypatch,ref,affirmed):
    before=ValidationSurface("tab","https://fixture.test/form",1,())
    after=ValidationSurface("tab","https://fixture.test/form",1,("A required item is not accepted. OK",))
    monkeypatch.setattr("app.browser_agent.submission_evidence.validation_surface",AsyncMock(return_value=after))
    monkeypatch.setattr("app.browser_agent.submission_evidence.asyncio.sleep",AsyncMock())
    result=BusinessFeedback(outcome="REJECTED",evidence_ref=ref,explicit_precommit_rejection=affirmed)
    llm=SimpleNamespace(ainvoke=AsyncMock(return_value=SimpleNamespace(completion=result)))
    assert await definite_rejection(object(),before,llm) is None


@pytest.mark.asyncio
async def test_final_field_guard_blocks_dispatch_if_earlier_bound_input_changed(monkeypatch):
    tools=Registry()
    tools.registry=SimpleNamespace(create_action_model=lambda:lambda **kwargs:kwargs)
    def result():return SimpleNamespace(error=None,metadata={},long_term_memory=None)
    tools.act=AsyncMock(side_effect=[result(),result(),result()])
    browser=SimpleNamespace()
    values=register(tools,browser,None,None,[],"AUTO",attachments={"report":(SimpleNamespace(name="report.md"),None)})
    cp=values.attachment_checkpoint
    cp.selected.add("report");cp.verified.add("report")
    monkeypatch.setattr(cp,"verify",AsyncMock())
    receipts=[SimpleNamespace(identity=("tab",1),label="Recipient"),SimpleNamespace(identity=("tab",2),label="Subject")]
    monkeypatch.setattr("app.browser_agent.input_compat.bound_field_receipt",AsyncMock(side_effect=receipts))
    monkeypatch.setattr("app.browser_agent.input_compat.verify_bound_field",AsyncMock(return_value=True))
    final=AsyncMock(side_effect=[False,True,True])
    monkeypatch.setattr("app.browser_agent.input_compat.verify_final_bound_field",final)
    await tools.actions["workflow_input"]("recipient","a@example.test")
    await tools.actions["workflow_input"]("subject","title")
    await tools.actions["workflow_fill"](1,'{"source":"recipient","path":[]}')
    await tools.actions["workflow_fill"](2,'{"source":"subject","path":[]}')
    blocked=await tools.actions["workflow_click"](3,"submit","write")
    assert "Recipient" in blocked.error and blocked.metadata["preflightRejected"]
    assert tools.act.await_count==2 and cp.submission=="NOT_DISPATCHED"
    assert not (await tools.actions["workflow_click"](3,"submit","write")).error
    assert tools.act.await_count==3 and cp.submission=="DISPATCHED"


@pytest.mark.asyncio
async def test_two_independent_feedback_opinions_must_agree(monkeypatch):
    before=ValidationSurface('tab','https://fixture.test/form',1,())
    after=ValidationSurface('tab','https://fixture.test/form',1,('A required input is invalid. OK',))
    monkeypatch.setattr('app.browser_agent.submission_evidence.validation_surface',AsyncMock(return_value=after))
    monkeypatch.setattr('app.browser_agent.submission_evidence.asyncio.sleep',AsyncMock())
    first=BusinessFeedback(outcome='REJECTED',evidence_ref='F1',explicit_precommit_rejection=True)
    second=BusinessFeedback(outcome='UNKNOWN')
    llm=SimpleNamespace(ainvoke=AsyncMock(side_effect=[SimpleNamespace(completion=first),SimpleNamespace(completion=second)]))
    assert await definite_rejection(object(),before,llm) is None
    assert llm.ainvoke.await_count==2


@pytest.mark.asyncio
async def test_cannot_overwrite_one_actual_field_with_a_different_binding(monkeypatch):
    tools=Registry()
    tools.registry=SimpleNamespace(create_action_model=lambda:lambda **kwargs:kwargs)
    tools.act=AsyncMock(return_value=SimpleNamespace(error=None,metadata={},long_term_memory=None))
    values=register(tools,object(),None,None,[],'AUTO',attachments={'report':(SimpleNamespace(name='report.md'),None)})
    handle=SimpleNamespace(identity=('tab',1),label='Recipient')
    monkeypatch.setattr('app.browser_agent.input_compat.bound_field_receipt',AsyncMock(return_value=handle))
    monkeypatch.setattr('app.browser_agent.input_compat.verify_bound_field',AsyncMock(return_value=True))
    await tools.actions['workflow_input']('recipient','a@example.test')
    await tools.actions['workflow_input']('subject','title')
    assert not (await tools.actions['workflow_fill'](1,'{"source":"recipient","path":[]}')).error
    result=await tools.actions['workflow_fill'](1,'{"source":"subject","path":[]}')
    assert result.error and result.metadata['preflightRejected']
    tools.act.assert_awaited_once()


@pytest.mark.asyncio
async def test_contact_search_is_not_a_final_business_slot_and_recreated_to_is_rebound(monkeypatch):
    tools=Registry();tools.registry=SimpleNamespace(create_action_model=lambda:lambda **kwargs:kwargs)
    tools.act=AsyncMock(side_effect=lambda *a,**kw:SimpleNamespace(error=None,metadata={},long_term_memory=None))
    values=register(tools,object(),None,None,[],'AUTO',attachments={'report':(SimpleNamespace(name='report.md'),None)})
    cp=values.attachment_checkpoint;cp.selected.add('report');cp.verified.add('report')
    monkeypatch.setattr(cp,'verify',AsyncMock())
    handles=[SimpleNamespace(identity=('tab',1),label='To'),SimpleNamespace(identity=('tab',2),label='',lookup=True),SimpleNamespace(identity=('tab',3),label='To')]
    monkeypatch.setattr('app.browser_agent.input_compat.bound_field_receipt',AsyncMock(side_effect=handles))
    monkeypatch.setattr('app.browser_agent.input_compat.verify_bound_field',AsyncMock(return_value=True))
    check=AsyncMock(side_effect=lambda receipt,value:receipt is handles[2])
    monkeypatch.setattr('app.browser_agent.input_compat.verify_final_bound_field',check)
    await tools.actions['workflow_input']('recipient','test@example.test')
    await tools.actions['workflow_input']('recipient_full','test@example.test')
    for i,source in [(1,'recipient'),(2,'recipient'),(3,'recipient_full')]:
        assert not (await tools.actions['workflow_fill'](i,'{"source":"'+source+'","path":[]}')).error
    await tools.actions['workflow_input']('unused_alias','test@example.test')
    assert not (await tools.actions['workflow_click'](4,'submit','write')).error
    assert check.await_count==1 and check.await_args.args[0] is handles[2]
    assert cp.submission=='DISPATCHED' and tools.act.await_count==4
