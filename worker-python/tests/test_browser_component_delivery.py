import base64
import json
import uuid
from datetime import datetime, timezone

import pytest
pytest.importorskip('a2a')
from a2a.types import Task, TaskState, TaskStatus
from app.browser_agent.component_delivery import build_delivery, attach_delivery, NAME
from app.browser_agent.finalization_jobs import persist
from app.browser_agent.procedure import digest
from app.browser_agent.service import OwnerStore, owner


def evidence(tmp_path, task_id):
    action={'workflow_click':{'effect':'write','private':'secret-field-value'}}
    history={'history':[{'model_output':{'action':[action,{'workflow_fill':{'value':'secret-unexecuted'}}]},
                         'result':[{'error':'private page text'}]}], 'humanTeaching':[{'secret':'private input'}]}
    draft={'owner':'alice','state':'VALIDATED_DRAFT','validation':{'static':'passed'},'bundle':{'parameters':{'secret':'secret-value'}},
           'dispatches':[{'id':1,'tool':'workflow_click','effect':'write','state':'UNCERTAIN','argumentHash':digest(action)}],
           'candidate':{'steps':[{'source':'1:0','tool':'workflow_click','arguments_json':'secret-value'}]}}
    persist(tmp_path/(task_id+'.json'),history);persist(tmp_path/(task_id+'.draft.json'),draft)
    return history


def test_failed_business_still_returns_immutable_nonexecutable_handoff(tmp_path):
    task_id=str(uuid.uuid4());history=evidence(tmp_path,task_id)
    meta={'sourceSubmissionState':'DISPATCHED','failureCode':'OUTCOME_NOT_VERIFIED','partialResults':True,'procedureState':'NOT_GENERATED'}
    task=Task(id=task_id,context_id='context',status=TaskStatus(state=TaskState.failed),metadata=meta)
    attach_delivery(task,tmp_path,'alice')
    file=task.artifacts[-1].parts[0].root.file
    assert file.name==NAME
    data=base64.b64decode(file.bytes.get_secret_value() if hasattr(file.bytes,'get_secret_value') else file.bytes)
    receipt=json.loads(data)
    assert receipt['execution']['state']=='failed'
    assert receipt['trace']['historyHash']==digest(history)
    assert [s['state'] for s in receipt['trace']['steps']]==['FAILED','UNCONFIRMED']
    assert receipt['trace']['dispatches'][0]['state']=='UNCERTAIN'
    assert receipt['script']['state']=='VALIDATED_DRAFT' and receipt['script']['executable'] is False
    assert receipt['candidate']['steps']==[{'source':'1:0','tool':'workflow_click'}]
    assert receipt['recovery']=={'automaticResubmit':False,'requiresResultCheck':True}
    assert b'secret' not in data and b'private' not in data
    assert build_delivery(tmp_path,task_id,'alice','failed',{})==receipt
    with pytest.raises(ValueError,match='Task not found'):build_delivery(tmp_path,task_id,'bob','failed',meta)
    with pytest.raises(ValueError,match='state changed'):build_delivery(tmp_path,task_id,'alice','completed',meta)


def test_success_handoff_references_worker_script_but_not_replay_proof(tmp_path):
    task_id=str(uuid.uuid4())
    result=build_delivery(tmp_path,task_id,'alice','completed',{'procedure':{'hash':'worker-script-hash'},'sourceSubmissionState':'VERIFIED','procedureState':'READY'})
    assert result['script']=={'state':'READY','executable':True,'artifact':'browser-procedure.json','hash':'worker-script-hash','workerState':'READY'}
    assert result['recovery']['automaticResubmit'] is False


@pytest.mark.asyncio
async def test_restart_exports_existing_trace_without_running_browser(tmp_path):
    task_id=str(uuid.uuid4());evidence(tmp_path,task_id);token=owner.set('alice')
    try:
        store=OwnerStore(tmp_path/'tasks')
        task=Task(id=task_id,context_id='context',status=TaskStatus(state=TaskState.working,timestamp=datetime.now(timezone.utc).isoformat()),metadata={'sourceSubmissionState':'DISPATCHED'})
        await store.save(task)
        restarted=OwnerStore(tmp_path/'tasks');restored=await restarted.get(task_id)
        assert restored.status.state==TaskState.canceled
        assert restored.metadata['componentDelivery']['recordedActions']==2
        assert restored.artifacts[-1].name==NAME
        assert (await restarted.get(task_id)).metadata['componentDelivery']==restored.metadata['componentDelivery']
    finally:owner.reset(token)


@pytest.mark.asyncio
async def test_same_a2a_task_returns_later_compiled_script_without_changing_receipt(tmp_path):
    from test_browser_live_draft import fixture
    from app.browser_agent.live_draft import LiveDraft
    goal, history=fixture();task_id=str(uuid.uuid4());token=owner.set('alice')
    try:
        draft=LiveDraft(tmp_path/(task_id+'.draft.json'),'alice',goal,tmp_path/(task_id+'.json'))
        draft.observe(history)
        store=OwnerStore(tmp_path/'tasks')
        task=Task(id=task_id,context_id='context',status=TaskStatus(state=TaskState.completed),metadata={'procedureState':'FINALIZING'})
        attach_delivery(task,tmp_path,'alice');await store.save(task)
        receipt=task.metadata['componentDelivery'].copy()
        bundle=draft.seal(history)
        persist(tmp_path/(task_id+'.procedure.json'),{'owner':'alice','bundle':bundle})
        # Same owner/task via A2A store, no runtime or browser instance.
        after=await OwnerStore(tmp_path/'tasks').get(task_id)
        assert after.metadata['componentDelivery']==receipt
        assert after.metadata['procedure']['hash']==bundle['hash']
        assert after.metadata['procedureState']=='READY'
        assert [a.name for a in after.artifacts].count('browser-procedure.json')==1
        file=next(a for a in after.artifacts if a.name=='browser-procedure.json').parts[0].root.file
        assert json.loads(base64.b64decode(file.bytes))['hash']==bundle['hash']
        assert len((await OwnerStore(tmp_path/'tasks').get(task_id)).artifacts)==2
    finally:owner.reset(token)
