from types import SimpleNamespace
from unittest.mock import AsyncMock
import pytest
pytest.importorskip("browser_use")
from app.browser_agent.verification import Outcome, verify_result
from app.browser_agent.interaction import BrowserTaskFailure


@pytest.mark.asyncio
async def test_verification_uses_current_evidence_without_browser_actions():
    browser = SimpleNamespace(take_screenshot=AsyncMock(return_value=b"screenshot"))
    llm = SimpleNamespace(ainvoke=AsyncMock(return_value=SimpleNamespace(completion=Outcome(verified=True, evidence="已发送记录匹配"))))
    assert await verify_result(browser, llm, "send", {"recipient": "example"}) == "已发送记录匹配"
    assert "example" in str(llm.ainvoke.call_args)


@pytest.mark.asyncio
@pytest.mark.parametrize("result", [None, Outcome(verified=False, evidence="没有成功证据"), Outcome(verified=True, evidence="")])
async def test_unknown_result_is_not_reported_success(result):
    browser = SimpleNamespace(take_screenshot=AsyncMock(return_value=b"screenshot"))
    llm = SimpleNamespace(ainvoke=AsyncMock(return_value=SimpleNamespace(completion=result)))
    with pytest.raises(BrowserTaskFailure, match="不要重复提交"):
        await verify_result(browser, llm, "send", {})


@pytest.mark.asyncio
async def test_verification_includes_current_dom_inputs_and_real_artifact_receipts():
    browser = SimpleNamespace(take_screenshot=AsyncMock(return_value=None),
        get_browser_state_summary=AsyncMock(return_value=SimpleNamespace(dom_state=SimpleNamespace(
            llm_representation=lambda: 'Saved Operations 39 units'))))
    llm = SimpleNamespace(ainvoke=AsyncMock(return_value=SimpleNamespace(completion=Outcome(verified=True,evidence='Saved record matches'))))
    assert await verify_result(browser, llm, 'Save report for Team', {'header':'Operations'},
        outputs={'quantity':39}, artifacts=[{'name':'report.md','mimeType':'text/markdown'}]) == 'Saved record matches'
    prompt = str(llm.ainvoke.call_args)
    assert 'Operations 39' in prompt and 'report.md' in prompt and 'override' in prompt
    assert 'BUSINESS outcome' in prompt and 'already loaded and validated' in prompt


@pytest.mark.asyncio
async def test_unverified_result_explains_missing_evidence_without_retrying():
    browser = SimpleNamespace(take_screenshot=AsyncMock(return_value=b'screenshot'))
    llm = SimpleNamespace(ainvoke=AsyncMock(return_value=SimpleNamespace(completion=Outcome(verified=False,evidence='未找到匹配本次主题的已发送记录'))))
    with pytest.raises(BrowserTaskFailure,match='未找到匹配本次主题'):
        await verify_result(browser,llm,'verify',{})
    assert llm.ainvoke.await_count == 1


@pytest.mark.asyncio
@pytest.mark.parametrize('broken', ['dom', 'screenshot'])
async def test_one_evidence_channel_failure_does_not_discard_the_other(broken):
    browser = SimpleNamespace(
        get_browser_state_summary=AsyncMock(return_value=SimpleNamespace(
            dom_state=SimpleNamespace(llm_representation=lambda: 'Matching saved record'))),
        take_screenshot=AsyncMock(return_value=b'screenshot'))
    (browser.get_browser_state_summary if broken == 'dom' else browser.take_screenshot).side_effect = RuntimeError('channel unavailable')
    llm = SimpleNamespace(ainvoke=AsyncMock(return_value=SimpleNamespace(
        completion=Outcome(verified=True, evidence='匹配本轮记录'))))
    assert await verify_result(browser, llm, 'check', {}) == '匹配本轮记录'
    assert llm.ainvoke.await_count == 1


@pytest.mark.asyncio
async def test_verification_reports_provider_quota_not_missing_business_evidence():
    browser = SimpleNamespace(take_screenshot=AsyncMock(return_value=b'screenshot'))
    llm = SimpleNamespace(ainvoke=AsyncMock(side_effect=RuntimeError('Error code: 402 secret')))
    with pytest.raises(BrowserTaskFailure) as failure:
        await verify_result(browser, llm, 'check', {})
    assert failure.value.code == 'MODEL_QUOTA_EXHAUSTED'
    assert 'secret' not in str(failure.value)


@pytest.mark.asyncio
async def test_user_sees_short_summary_instead_of_internal_diagnostics():
    browser = SimpleNamespace(take_screenshot=AsyncMock(return_value=b'screenshot'))
    llm = SimpleNamespace(ainvoke=AsyncMock(return_value=SimpleNamespace(completion=Outcome(
        verified=False, evidence='sent_verify recipients null; internal diagnostic ' * 30,
        user_summary='尚未确认发送成功，且正文报价与本次查询不一致。请核对已发送记录，不要重发。'))))
    with pytest.raises(BrowserTaskFailure) as failure:
        await verify_result(browser, llm, 'send', {})
    assert '报价与本次查询不一致' in str(failure.value)
    assert 'sent_verify' not in str(failure.value)
    assert len(str(failure.value)) < 200


@pytest.mark.asyncio
async def test_read_only_report_uses_multiple_actual_extraction_receipts():
    import base64
    browser=SimpleNamespace(take_screenshot=AsyncMock(return_value=None))
    llm=SimpleNamespace(ainvoke=AsyncMock(return_value=SimpleNamespace(completion=Outcome(verified=True,evidence='两个已获取条目与本轮报告一致'))))
    result=await verify_result(browser,llm,'summarize two current items',{},read_only=True,read_evidence=[{'output':'first','status':'succeeded'},{'output':'second','status':'succeeded'}],outputs={'first':'Alpha','second':'Beta'},artifacts=[{'name':'report.md','mimeType':'text/markdown','bytes':base64.b64encode(b'Alpha and Beta').decode()}])
    assert result=='两个已获取条目与本轮报告一致'
    prompt=str(llm.ainvoke.call_args);assert 'Current extraction receipts' in prompt and 'Alpha and Beta' in prompt


def test_original_attempt_receipt_rejects_old_same_name_record_and_unseen_quote():
    from datetime import timezone
    from app.browser_agent.verification import bound_recovery_receipt
    context={"original_attempt_started_at":"2026-12-03T09:51:00Z","original_attempt_ended_at":"2026-12-03T09:54:00Z"}
    page="Delivered report.md at 2026-12-03 09:52 UTC"
    outcome=Outcome(verified=True,evidence="matching",record_time_ref="RT001")
    assert bound_recovery_receipt(outcome,context,page,browser_zone=timezone.utc)
    assert not bound_recovery_receipt(outcome,context,page.replace("09:52","02:06"),browser_zone=timezone.utc)
    assert not bound_recovery_receipt(outcome.model_copy(update={"record_time_ref":"RT999"}),context,page,browser_zone=timezone.utc)
    assert not bound_recovery_receipt(outcome,context,"Delivered report.md at 09:52",browser_zone=timezone.utc)

@pytest.mark.asyncio
async def test_original_verified_upload_receipt_is_available_to_current_record_verifier():
    page='Delivered report.md 2026-12-04 07:29 UTC'
    browser=SimpleNamespace(take_screenshot=AsyncMock(return_value=None),get_browser_state_summary=AsyncMock(return_value=SimpleNamespace(dom_state=SimpleNamespace(llm_representation=lambda:page))))
    record=Outcome(verified=True,evidence='匹配本次记录',receipt_kind='record',record_time_ref='RT001')
    llm=SimpleNamespace(ainvoke=AsyncMock(return_value=SimpleNamespace(completion=record)))
    parameters={'original_attempt_started_at':'2026-12-04T07:29:14Z','original_attempt_ended_at':'2026-12-04T07:30:44Z','original_upload_receipt':'verified bound file bytes'}
    assert await verify_result(browser,llm,'verify current delivery',parameters)=='匹配本次记录'
    prompt=str(llm.ainvoke.call_args);assert 'do not block solely' in prompt and 'verified bound file bytes' in prompt

@pytest.mark.asyncio
async def test_current_attempt_verifier_rejects_historical_identical_subject():
    page='Delivered procurement.md 2026-12-04 07:29 UTC'
    browser=SimpleNamespace(take_screenshot=AsyncMock(return_value=None),get_browser_state_summary=AsyncMock(return_value=SimpleNamespace(dom_state=SimpleNamespace(llm_representation=lambda:page))))
    record=Outcome(verified=True,evidence='matching',receipt_kind='record',record_time_ref='RT001',record_timestamp_utc='2026-12-04T08:05:30Z')
    llm=SimpleNamespace(ainvoke=AsyncMock(return_value=SimpleNamespace(completion=record)))
    with pytest.raises(BrowserTaskFailure,match='不属于本轮'):
        await verify_result(browser,llm,'deliver',{'current_attempt_started_at':'2026-12-04T08:05:00Z'})
    page='Delivered procurement.md 2026-12-04 08:05 UTC'
    assert await verify_result(browser,llm,'deliver',{'current_attempt_started_at':'2026-12-04T08:05:00Z'})=='matching'

@pytest.mark.asyncio
async def test_untagged_browser_local_time_and_invalid_locator_recover_without_new_browser_action(monkeypatch):
    from datetime import timezone
    from app.browser_agent import verification
    monkeypatch.setattr(verification,'browser_clock_zone',lambda:timezone.utc)
    # Reproduce the observed delivery shape, using synthetic names and content.
    page='Subject Example acceptance\nRecipient test@example.test\nDate Dec 5, 2026 11:47\nSend Status: Delivered\nreport.md 33K'
    browser=SimpleNamespace(take_screenshot=AsyncMock(return_value=None),get_browser_state_summary=AsyncMock(return_value=SimpleNamespace(dom_state=SimpleNamespace(llm_representation=lambda:page))))
    bad=Outcome(verified=True,evidence='current delivery matches',receipt_kind='record',record_timestamp_utc='2026-12-05T03:47:00Z',record_quote='generated summary')
    good=bad.model_copy(update={'record_time_ref':'RT001'})
    llm=SimpleNamespace(ainvoke=AsyncMock(side_effect=[SimpleNamespace(completion=bad),SimpleNamespace(completion=good)]))
    assert await verify_result(browser,llm,'verify sent record',{'current_attempt_started_at':'2026-12-05T11:45:33Z'})=='current delivery matches'
    assert browser.get_browser_state_summary.await_count==1 and llm.ainvoke.await_count==2
    assert '2026-12-05T11:47:00+00:00' in str(llm.ainvoke.call_args)
