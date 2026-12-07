import pytest
from app.browser_agent.execution_progress import ExecutionProgress, present, historical_progress


def bundle(conditional=False):
    actions = [{'workflow_extract': {'name': 'quote'}}, {'workflow_fill': {'index': 3}},
               {'workflow_review': {}}, {'workflow_click': {'effect': 'write', 'operation': 'send'}},
               {'workflow_click': {'effect': 'read', 'operation': 'verify'}}]
    if conditional:
        actions[3]['workflow_click']['when_visible'] = '提交'
    return {'history': {'history': [{'model_output': {'action': [a]}} for a in actions]}}


def phase(snapshot, name):
    return next(p for p in snapshot['phases'] if p['id'] == name)


def test_canceled_after_send_preserves_completed_phases_without_claiming_delivery():
    tracker = ExecutionProgress(bundle())
    for _ in range(4):
        tracker.event('started'); tracker.event('dispatching'); tracker.event('completed')
    tracker.event('started')
    waiting = present(tracker.snapshot(), 'input-required')
    assert phase(waiting, 'verify')['status'] == 'WAITING_INPUT'
    stopped = present(waiting, 'canceled')
    assert stopped['completedActions'] == 4
    assert stopped['submissionState'] == 'DISPATCHED'
    assert stopped['verificationState'] == 'PENDING'
    assert phase(stopped, 'read')['status'] == 'SUCCEEDED'
    assert phase(stopped, 'submit')['status'] == 'SUCCEEDED'
    assert phase(stopped, 'verify')['status'] == 'CANCELED'
    assert '结果待核验' in stopped['summary'] and '已停止' in stopped['summary']


def test_approval_is_waiting_and_cannot_claim_submit():
    tracker = ExecutionProgress(bundle())
    for _ in range(2): tracker.event('completed')
    tracker.event('started')
    waiting = present(tracker.snapshot(), 'input-required', 'APPROVAL')
    assert phase(waiting, 'review')['status'] == 'WAITING_INPUT'
    assert phase(waiting, 'submit')['status'] == 'PENDING'
    assert waiting['submissionState'] == 'NOT_STARTED'
    assert phase(present(waiting, 'working'), 'review')['status'] == 'RUNNING'


def test_dispatched_write_is_uncertain_until_action_receipt_and_verification():
    tracker = ExecutionProgress(bundle())
    for _ in range(3): tracker.event('completed')
    tracker.event('dispatching')
    assert present(tracker.snapshot(), 'canceled')['submissionState'] == 'UNCERTAIN'
    tracker.event('uncertain')
    assert phase(present(tracker.snapshot(), 'failed'), 'submit')['status'] == 'FAILED'


def test_all_actions_completed_is_still_not_verified_until_verifier_finishes():
    tracker = ExecutionProgress(bundle())
    for _ in range(5): tracker.event('completed')
    snapshot = present(tracker.snapshot(), 'working')
    assert phase(snapshot, 'verify')['status'] == 'RUNNING'
    assert snapshot['verificationState'] == 'PENDING'
    complete = present(snapshot, 'completed')
    assert complete['verificationState'] == 'VERIFIED'
    assert phase(complete, 'verify')['status'] == 'SUCCEEDED'


def test_skipped_write_never_counts_as_submitted():
    tracker = ExecutionProgress(bundle(True))
    for _ in range(3): tracker.event('completed')
    tracker.event('skipped')
    assert tracker.snapshot()['submissionState'] == 'NOT_STARTED'
    assert phase(tracker.snapshot(), 'submit')['status'] == 'SKIPPED'


@pytest.mark.parametrize('count', [-1, 6, None, True])
def test_invalid_historical_count_never_fabricates_progress(count):
    assert historical_progress(bundle(), {'completedActions': count}, 'failed') == {}


def test_historical_checkpoint_restores_send_but_not_delivery_and_refuses_ambiguous_skips():
    checkpoint = {'completedActions': 4, 'status': 'completed'}
    restored = historical_progress(bundle(), checkpoint, 'canceled')
    assert restored['historical'] is True
    assert restored['submissionState'] == 'DISPATCHED'
    assert restored['verificationState'] == 'PENDING'
    assert phase(restored, 'verify')['status'] == 'CANCELED'
    assert historical_progress(bundle(True), checkpoint, 'canceled') == {}

@pytest.mark.asyncio
async def test_service_persists_stopped_progress_and_owner_scopes_read_endpoint(monkeypatch, tmp_path):
    import json
    import httpx
    from a2a.types import TaskState
    from app.browser_agent.service import BrowserExecutor, OwnerStore, owner, app
    from test_browser_agent import FakeBrowser, start, wait_state, request, Queue
    monkeypatch.setenv('BROWSER_AGENT_DATA_DIR', str(tmp_path))
    monkeypatch.setenv('BROWSER_AGENT_TOKEN', 'x' * 40)
    monkeypatch.setenv('BROWSER_MODEL_API_KEY', 'test-key')
    token = owner.set('alice')
    try:
        store, runtime = OwnerStore(), FakeBrowser()
        executor = BrowserExecutor(store, runtime)
        async def run(spec, workspace, progress, human):
            tracker = ExecutionProgress(bundle())
            for _ in range(4): tracker.event('completed')
            tracker.event('started')
            await progress({'executionProgress': tracker.snapshot()})
            await human('结果页面需要处理')
        runtime.run = run
        task = await start(executor)
        task = await wait_state(store, task.id, TaskState.input_required)
        await executor.cancel(request(task), Queue())
        stopped = await wait_state(store, task.id, TaskState.canceled)
        snapshot = stopped.metadata['executionProgress']
        assert snapshot['submissionState'] == 'DISPATCHED'
        assert snapshot['verificationState'] == 'PENDING'
        assert phase(snapshot, 'verify')['status'] == 'CANCELED'
        assert json.loads((tmp_path / (task.id + '.progress.json')).read_text())['progress'] == snapshot
        async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url='http://test') as client:
            headers = {'Authorization': 'Bearer ' + 'x'*40, 'X-Finflow-Owner': 'alice'}
            response = await client.post('/procedures/progress', headers=headers, json={'taskId': task.id})
            assert response.json() == snapshot
            headers['X-Finflow-Owner'] = 'bob'
            response = await client.post('/procedures/progress', headers=headers, json={'taskId': task.id})
            assert response.status_code == 404
            response = await client.post('/procedures/progress', headers=headers, json={'taskId': '../escape'})
            assert response.status_code == 400
    finally:
        owner.reset(token)


def test_exploration_submission_state_uses_receipts_and_fails_closed():
    from app.browser_agent.execution_progress import source_submission_state
    def step(tool, args, **extra):
        action = {tool: args}
        return {'model_output': {'action': [action]}, 'result': [{'metadata': {'executedAction': action}, **extra}]}
    read = step('workflow_click', {'index': 1, 'effect': 'read'})
    extract = step('workflow_extract', {'name': 'article'})
    failed_model = {'model_output': None, 'result': [{'error': 'format error'}]}
    end = step('done', {'success': False})
    def classify(*steps):
        return source_submission_state({'history': list(steps)})
    assert classify(read, failed_model, extract, end) == 'NOT_STARTED'
    assert classify(read, step('workflow_click', {'index': 2, 'effect': 'write'}), end) == 'DISPATCHED'
    assert classify(read, step('workflow_keys', {'keys': 'Enter', 'effect': 'write'}, error='lost connection')) == 'UNCERTAIN'
    assert classify(read, step('click', {'index': 2})) == 'UNKNOWN'
    assert classify(read, {'model_output': {'action': [{'navigate': {'url': 'https://example.org'}}]}, 'result': [{}]}) == 'UNKNOWN'
    assert classify(read, step('request_human', {'kind': 'INPUT'})) == 'UNKNOWN'


def test_truncated_exploration_batch_only_allows_read_only_tail():
    from app.browser_agent.execution_progress import source_submission_state
    read = {'navigate': {'url': 'https://example.com'}}
    end = {'done': {'success': False}}
    def classify(tail):
        return source_submission_state({'history': [
            {'model_output': {'action': [read, tail]}, 'result': [{'metadata': {'executedAction': read}}]},
            {'model_output': {'action': [end]}, 'result': [{'metadata': {'executedAction': end}}]}]})
    assert classify({'find_elements': {}}) == 'NOT_STARTED'
    assert classify({'workflow_click': {'effect': 'write'}}) == 'UNKNOWN'

def test_uploads_are_preparation_not_final_business_submission():
    tracker=ExecutionProgress({'history':{'history':[
        {'model_output':{'action':[{'workflow_attach':{'aliases':['report']}}]}},
        {'model_output':{'action':[{'workflow_verify_attachments':{}}]}},
        {'model_output':{'action':[{'workflow_click':{'effect':'write'}}]}}
    ]}})
    tracker.event('completed');tracker.event('completed')
    assert tracker.snapshot()['submissionState']=='NOT_STARTED'
    assert phase(tracker.snapshot(),'prepare')['status']=='SUCCEEDED'
    assert phase(tracker.snapshot(),'submit')['status']=='PENDING'


def test_replan_only_for_observation_prefix_and_pre_dispatch_failure():
 from app.browser_agent.execution_progress import ExecutionProgress
 def make(prior):return ExecutionProgress({'history':[{'model_output':{'action':[prior,{'workflow_click':{'effect':'write'}}]}}]})
 for action in [{'workflow_click':{'effect':'read'}},{'go_back':{}}]:
  t=make(action);t.event('completed');t.event('failed');assert t.may_replan_preparation()
  assert t.snapshot()['submissionState']=='NOT_STARTED'
 for action in [{'workflow_fill':{}},{'workflow_attach':{}},{'workflow_review':{}},{'workflow_click':{'effect':'write'}}]:
  t=make(action);t.event('completed');t.event('failed');assert not t.may_replan_preparation()
 t=make({'go_back':{}});t.event('completed');t.event('dispatching');assert not t.may_replan_preparation()
 t.event('uncertain');assert not t.may_replan_preparation()


def test_supervised_preparation_only_before_upload_and_with_fresh_review():
 from app.browser_agent.execution_progress import ExecutionProgress
 read={'workflow_click':{'effect':'read'}};fill={'workflow_fill':{}};review={'workflow_review':{}};write={'workflow_click':{'effect':'write'}}
 def make(actions):return ExecutionProgress({'history':[{'model_output':{'action':actions}}]})
 t=make([read,fill,review,write]);t.event('completed');t.event('started');assert t.may_assist_preparation()
 t.event('completed');assert not t.may_assist_preparation();assert t.may_assist_preparation(bound_form=True)
 t.event('completed');assert not t.may_assist_preparation(bound_form=True)  # review is stale after handoff
 t=make([{'workflow_attach':{}},review,write]);t.event('completed');assert not t.may_assist_preparation(bound_form=True)
 t=make([read,write]);t.event('completed');assert not t.may_assist_preparation()
 t=make([read,review,write]);t.event('dispatching');assert not t.may_assist_preparation()
