from app.browser_agent.post_submit_verification import split_receipt_navigation

def item(*actions):
    return {"model_output":{"action":list(actions)},"state":{"interacted_element":[None]*len(actions)}}

def test_old_result_row_is_not_replayed_after_final_write():
    h={"history":[item({"workflow_fill":{}}),item({"workflow_click":{"effect":"write"}},{"wait":{}}),
                  item({"workflow_click":{"effect":"read","operation":"old_record_row"}})]}
    new,count=split_receipt_navigation(h)
    assert count==2
    assert len(new["history"])==2
    assert new["history"][-1]["model_output"]["action"]==[{"workflow_click":{"effect":"write"}}]
    assert len(h["history"])==3

def test_meaningful_post_submission_outputs_are_not_silently_removed():
    for action in ({"workflow_extract":{"name":"receipt"}},{"workflow_artifact":{"name":"result"}},{"workflow_keys":{"effect":"write"}}):
        h={"history":[item({"workflow_click":{"effect":"write"}}),item(action)]}
        assert split_receipt_navigation(h)==(h,0)

def test_read_only_workflow_is_unchanged():
    h={"history":[item({"workflow_click":{"effect":"read"}})]}
    assert split_receipt_navigation(h)==(h,0)

import pytest
from unittest.mock import AsyncMock
from app.browser_agent.interaction import BrowserTaskFailure
from app.browser_agent.post_submit_verification import verify_with_inspection

@pytest.mark.asyncio
async def test_current_receipt_recovery_checks_once_more_without_repeat_submission():
    verify=AsyncMock(side_effect=[BrowserTaskFailure('OUTCOME_NOT_VERIFIED','old row'), 'new receipt'])
    read=AsyncMock()
    assert await verify_with_inspection(verify,read)=='new receipt'
    assert verify.await_count==2 and read.await_count==1

@pytest.mark.asyncio
async def test_missing_record_stays_unknown_after_bounded_inspection():
    verify=AsyncMock(side_effect=BrowserTaskFailure('OUTCOME_NOT_VERIFIED','missing receipt'))
    read=AsyncMock()
    with pytest.raises(BrowserTaskFailure):
        await verify_with_inspection(verify,read)
    assert verify.await_count==2 and read.await_count==1

@pytest.mark.asyncio
async def test_provider_error_is_not_misrepresented_as_missing_receipt():
    verify=AsyncMock(side_effect=BrowserTaskFailure('MODEL_QUOTA_EXHAUSTED','provider'))
    read=AsyncMock()
    with pytest.raises(BrowserTaskFailure):
        await verify_with_inspection(verify,read)
    assert verify.await_count==1 and read.await_count==0
