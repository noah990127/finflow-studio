import copy
import json
from types import SimpleNamespace
from unittest.mock import AsyncMock

import pytest

from app.browser_agent.finalization import FinalFlow, FinalStep, assemble, evidence, finalize_procedure
from app.browser_agent.procedure import bind_procedure
from app.browser_agent.runtime import BrowserGoal
from app.browser_agent.dataflow import Values, TEXT
from test_browser_dataflow import history, step, Registry
from app.browser_agent.flow_tools import register, StructuredPage


def fixture():
    h = history()
    h['history'][4]['state']['interacted_element'][0].update(node_id=1,backend_node_id=1,
        frame_id=None,node_type=1,node_value='',node_name='TEXTAREA',bounds=None,x_path='/html/body/textarea',element_hash=1)
    h['history'][-1]['result'][0]['metadata'] = {'executedAction':{'done':{'success':True}}}
    goal = BrowserGoal(url='https://example.com/', goal='Produce a report for Team', allowed_domains=['example.com'], approval_mode='AUTO')
    entries = [FinalStep(source=f'{i}:0', tool=next(iter(s['model_output']['action'][0])),
                         arguments_json=json.dumps(next(iter(s['model_output']['action'][0].values()))))
               for i,s in enumerate(h['history'][:-1],1)]
    return h,goal,FinalFlow(summary='保留最终报告数据链，删除探索记录',steps=entries)


@pytest.mark.asyncio
async def test_finalization_retries_validation_without_browser_execution_and_replays_new_data():
    h,goal,plan=repair_fixture()
    bad=plan.model_copy(deep=True)
    args=json.loads(bad.steps[3].arguments_json);args['bindings_json']='{"who":{"source":"missing"}}'
    bad.steps[3].arguments_json=json.dumps(args)
    llm=SimpleNamespace(ainvoke=AsyncMock(side_effect=[SimpleNamespace(completion=bad),SimpleNamespace(completion=plan)]))
    bundle=await finalize_procedure(h,goal,llm)
    assert llm.ainvoke.await_count==2
    assert len(llm.ainvoke.await_args_list[1].args[0]) >= 3
    assert bundle['provenance']['method']=='automatic_finalization'
    assert bundle['validation']=={'static':'passed','firstExecution':'not_tested','replay':'not_tested','sourceExecution':'succeeded'}
    outputs=[]
    for amount,audience in [(12,'Team'),(39,'Operations')]:
        tools=Registry();files=[]
        browser=SimpleNamespace(get_browser_state_summary=AsyncMock(return_value=SimpleNamespace(dom_state=SimpleNamespace(llm_representation=lambda:'current page'))),take_screenshot=AsyncMock(return_value=None))
        model=SimpleNamespace(ainvoke=AsyncMock(return_value=SimpleNamespace(completion=StructuredPage(json_value=json.dumps({'amount':amount,'unit':'units'})))))
        register(tools,browser,model,AsyncMock(),files,'AUTO')
        for s in bind_procedure(bundle,{'audience':audience})['history']:
            name,args=next(iter(s['model_output']['action'][0].items()))
            if name!='workflow_fill':await tools.actions[name](**args)
        import base64
        outputs.append(base64.b64decode(files[0]['bytes']).decode())
    assert outputs[0].startswith('Team: 12') and outputs[1].startswith('Operations: 39')


def test_failed_exploration_and_obsolete_successful_draft_can_be_removed():
    h,goal,plan=fixture()
    failed=step('workflow_tab',{'url':'https://example.com/duplicate'})
    failed['result'][0]['error']='ambiguous tab'
    h['history'].insert(-1,failed)
    old=step('workflow_render',{'name':'old','template':'obsolete','bindings_json':'{}'})
    h['history'].insert(-1,old)
    records,writes=evidence(h)
    bundle=assemble(plan,records,writes,h,goal)
    assert len(bundle['history']['history'])==6
    assert 'obsolete' not in json.dumps(bundle)
    assert 'old' not in bundle['contracts']


@pytest.mark.parametrize('mutation',['omit','duplicate','new_target','downgrade'])
def test_external_effects_cannot_be_deleted_duplicated_or_retargeted(mutation):
    h,goal,plan=fixture()
    action=step('workflow_click',{'index':2,'operation':'submit','effect':'write'})
    h['history'].insert(-1,action)
    item=FinalStep(source='7:0',tool='workflow_click',arguments_json=json.dumps(action['model_output']['action'][0]['workflow_click']))
    if mutation!='omit':plan.steps.append(item)
    if mutation=='duplicate':plan.steps.append(item)
    if mutation in {'new_target','downgrade'}:
        args=json.loads(item.arguments_json);args['index' if mutation=='new_target' else 'effect']=99 if mutation=='new_target' else 'read';item.arguments_json=json.dumps(args)
    records,writes=evidence(h)
    with pytest.raises(ValueError):assemble(plan,records,writes,h,goal)


def test_uncertain_write_is_never_sent_to_finalization_model():
    h,_,_=fixture();action=step('workflow_click',{'index':2,'operation':'submit','effect':'write'})
    action['result'][0]['error']='timeout after dispatch';h['history'].insert(-1,action)
    with pytest.raises(ValueError,match='结果不明'):evidence(h)


def test_planned_but_undispatched_action_is_not_evidence():
    h,goal,plan=fixture();h['history'][0]['model_output']['action'].append({'workflow_click':{'index':99,'operation':'unexecuted','effect':'write'}})
    records,writes=evidence(h)
    assert '1:1' not in records and not writes
    plan.steps.append(FinalStep(source='1:1',tool='workflow_click',arguments_json='{}'))
    with pytest.raises(ValueError,match='成功凭据'):assemble(plan,records,writes,h,goal)


def test_old_date_must_be_bound_and_unknown_input_rejected():
    h,goal,plan=fixture();records,writes=evidence(h)
    args=json.loads(plan.steps[3].arguments_json);args['template']='2026-11-26 '+args['template'];plan.steps[3].arguments_json=json.dumps(args)
    with pytest.raises(ValueError,match='旧日期'):assemble(plan,records,writes,h,goal)


def test_nullable_schema_and_invalid_source_return_validation_errors_not_type_errors():
    values=Values();values.declare('data',{'type':'object','properties':{'when':{'type':['string','null']}},'required':['when']})
    with pytest.raises(ValueError,match='标量'):values.check_template('${t}',{'t':{'source':'data','path':['when']}})
    with pytest.raises(ValueError,match='前序输出'):values.reference_schema({'source':[]})


@pytest.mark.asyncio
async def test_review_binding_failure_is_preflight_and_never_requests_approval():
    tools=Registry();human=AsyncMock();register(tools,object(),object(),human,[],'CONFIRM')
    result=await tools.actions['workflow_review']('{"preview":{"source":"missing"}}')
    assert result.metadata['preflightRejected'] is True
    human.assert_not_awaited()


@pytest.mark.asyncio
async def test_archived_finalization_is_deduplicated_owner_scoped_and_nonblocking(tmp_path):
    import asyncio
    from app.browser_agent.finalization_jobs import request_finalization,jobs
    h,goal,plan=repair_fixture();task='task';(tmp_path/'task.json').write_text(json.dumps(h));(tmp_path/'task.candidate.json').write_text(json.dumps({'owner':'alice'}))
    gate=asyncio.Event()
    async def invoke(*args,**kwargs):
        await gate.wait();return SimpleNamespace(completion=plan)
    model=SimpleNamespace(ainvoke=AsyncMock(side_effect=invoke));factory=lambda:model
    assert (await request_finalization(tmp_path,task,'alice',goal,factory))['status']=='finalizing'
    assert (await request_finalization(tmp_path,task,'alice',goal,factory))['status']=='finalizing'
    assert len(jobs)==1
    with pytest.raises(ValueError,match='Task not found'):await request_finalization(tmp_path,task,'bob',goal,factory)
    gate.set();await asyncio.gather(*list(jobs.values()))
    assert model.ainvoke.await_count==1
    bundle=json.loads((tmp_path/'task.procedure.json').read_text())
    assert bundle['owner']=='alice' and bundle['bundle']['compilerRevision']=='final-flow-v5'
    assert json.loads((tmp_path/'task.finalization.json').read_text())['state']=='completed'


@pytest.mark.asyncio
async def test_failed_finalization_repairs_automatically_without_replaying_business(tmp_path, monkeypatch):
    import asyncio
    from app.browser_agent.finalization_jobs import request_finalization,jobs
    h,goal,plan=repair_fixture();(tmp_path/'task.json').write_text(json.dumps(h))
    bad=SimpleNamespace(ainvoke=AsyncMock(side_effect=RuntimeError('model unavailable')))
    await request_finalization(tmp_path,'task','alice',goal,lambda:bad)
    await asyncio.gather(*list(jobs.values()))
    assert (await request_finalization(tmp_path,'task','alice',goal,lambda:bad))['status']=='finalizing'
    assert bad.ainvoke.await_count == 1
    monkeypatch.setattr('app.browser_agent.finalization_jobs.time.time', lambda: 9999999999)
    good=SimpleNamespace(ainvoke=AsyncMock(return_value=SimpleNamespace(completion=plan)))
    await request_finalization(tmp_path,'task','alice',goal,lambda:good)
    await asyncio.gather(*list(jobs.values()))
    assert json.loads((tmp_path/'task.finalization.json').read_text())['state']=='completed'
    assert good.ainvoke.await_count==1


def test_explicit_user_confirmation_is_preserved_even_under_auto_execution_setting():
    h,goal,plan=fixture();plan.require_confirmation=True
    records,writes=evidence(h)
    assert assemble(plan,records,writes,h,goal)['approval_mode']=='CONFIRM'
    assert goal.approval_mode=='AUTO'


def confirmation_fixture():
    h, goal, plan = fixture()
    goal.approval_mode = 'CONFIRM'
    # Two observed writes separated by a newly generated draft. No review in the
    # model proposal: compilation must add current-data reviews deterministically.
    first = step('workflow_click', {'index': 2, 'operation': 'confirm_recipient', 'effect': 'write'})
    first['result'][0]['metadata']['submissionOutcome'] = {'state':'succeeded','verified':True,'evidence':'fixture backend receipt'}
    first['state']['interacted_element'] = copy.deepcopy(h['history'][4]['state']['interacted_element'])
    changed = step('workflow_render', {'name': 'updated', 'template': 'Updated ${body}',
                                     'bindings_json': '{"body":{"source":"report"}}'})
    fill = step('workflow_fill', {'index': 1, 'binding_json': '{"source":"updated"}', 'clear': True})
    fill['state']['interacted_element'] = copy.deepcopy(h['history'][4]['state']['interacted_element'])
    second = copy.deepcopy(first)
    second['model_output']['action'][0]['workflow_click']['operation'] = 'send_final'
    second['result'][0]['metadata']['executedAction'] = copy.deepcopy(second['model_output']['action'][0])
    for added in [first, changed, fill, second]:
        index = len(h['history'])
        h['history'].insert(-1, added)
        tool, args = next(iter(added['model_output']['action'][0].items()))
        plan.steps.append(FinalStep(source=f'{index}:0', tool=tool, arguments_json=json.dumps(args)))
    return h, goal, plan


@pytest.mark.asyncio
async def test_missing_and_invalidated_reviews_are_completed_and_use_fresh_values_on_replay():
    h, goal, plan = confirmation_fixture()
    llm = SimpleNamespace(ainvoke=AsyncMock(return_value=SimpleNamespace(completion=plan)))
    bundle = await finalize_procedure(h, goal, llm)
    llm.ainvoke.assert_not_awaited()  # complete reviews without model reconstruction
    assert len(bundle['provenance']['completedReviews']) == 2
    assert bundle['validation']['replay'] == 'not_tested'
    for audience, amount in [('Team', 12), ('Operations', 39)]:
        tools = Registry()
        tools.registry = SimpleNamespace(create_action_model=lambda: lambda **kwargs: kwargs)
        tools.act = AsyncMock(return_value=SimpleNamespace(error=None))
        human = AsyncMock(return_value={'decision': 'approved'})
        browser = SimpleNamespace(get_browser_state_summary=AsyncMock(return_value=SimpleNamespace(
            dom_state=SimpleNamespace(llm_representation=lambda: 'local fixture'))), take_screenshot=AsyncMock(return_value=None))
        model = SimpleNamespace(ainvoke=AsyncMock(return_value=SimpleNamespace(
            completion=StructuredPage(json_value=json.dumps({'amount': amount, 'unit': 'units'})))))
        register(tools, browser, model, human, [], 'CONFIRM')
        for entry in bind_procedure(bundle, {'audience': audience})['history']:
            name, args = next(iter(entry['model_output']['action'][0].items()))
            outcome = await tools.actions[name](**args)
            assert not outcome.error
        assert human.await_count == 2
        first, second = [call.args[0] for call in human.await_args_list]
        assert f'{audience}: {amount} units' in first
        assert f'Updated {audience}: {amount} units' in second
        assert tools.act.await_count == 4  # two field fills and two observed writes, once each
        if audience == 'Operations':
            assert 'Team' not in first + second and '12 units' not in first + second


@pytest.mark.asyncio
async def test_generated_review_still_requires_approval_before_any_submission():
    h, goal, plan = confirmation_fixture()
    bundle = assemble(plan, *evidence(h), h, goal)
    tools = Registry()
    tools.registry = SimpleNamespace(create_action_model=lambda: lambda **kwargs: kwargs)
    tools.act = AsyncMock(return_value=SimpleNamespace(error=None))
    human = AsyncMock(return_value={'decision': 'rejected'})
    browser = SimpleNamespace(get_browser_state_summary=AsyncMock(return_value=SimpleNamespace(
        dom_state=SimpleNamespace(llm_representation=lambda: 'local fixture'))), take_screenshot=AsyncMock(return_value=None))
    model = SimpleNamespace(ainvoke=AsyncMock(return_value=SimpleNamespace(
        completion=StructuredPage(json_value='{"amount":12,"unit":"units"}'))))
    register(tools, browser, model, human, [], 'CONFIRM')
    with pytest.raises(ValueError, match='尚未获得'):
        for entry in bind_procedure(bundle, bundle['parameters'])['history']:
            name, args = next(iter(entry['model_output']['action'][0].items()))
            await tools.actions[name](**args)
    assert tools.act.await_count == 1  # only field fill, zero writes
    assert '确认' in (await tools.actions['workflow_click'](2, 'send_final', 'write')).error
    assert tools.act.await_count == 1


def test_confirmation_does_not_hide_invalid_binding_or_invent_unknown_content():
    h, goal, plan = confirmation_fixture()
    args = json.loads(plan.steps[4].arguments_json)
    args['binding_json'] = '{"source":"missing"}'
    plan.steps[4].arguments_json = json.dumps(args)
    with pytest.raises(ValueError, match='前序输出'):
        assemble(plan, *evidence(h), h, goal)
    h, goal, plan = confirmation_fixture()
    plan.steps = [s for s in plan.steps if s.tool not in {'workflow_fill', 'workflow_review'}]
    with pytest.raises(ValueError, match='缺少已填写内容'):
        assemble(plan, *evidence(h), h, goal)


def test_confirmation_uses_complete_labeled_preview_without_duplicate_values():
    from app.browser_agent.finalization import complete_reviews
    steps = [step('workflow_input', {'name':'recipient','value':'test@example.com'}),
             step('workflow_render', {'name':'preview','template':'收件人：${who}',
                  'bindings_json':'{"who":{"source":"recipient","path":[]}}'}),
             step('workflow_review', {'binding_json':'{"source":"preview"}'})]
    result, added = complete_reviews(steps)
    render = result[-2]['model_output']['action'][0]['workflow_render']
    assert render['template'] == '${value1}'
    assert json.loads(render['bindings_json']) == {'value1':{'source':'preview'}}


@pytest.mark.asyncio
async def test_selected_tool_schema_and_actionable_validation_feedback():
    h, goal, plan = repair_fixture()
    bad = plan.model_copy(deep=True)
    fill = next(s for s in bad.steps if s.tool == 'workflow_fill')
    args = json.loads(fill.arguments_json)
    args['binding_json'] = {'source': 'report'}
    fill.arguments_json = json.dumps(args)
    llm = SimpleNamespace(ainvoke=AsyncMock(side_effect=[SimpleNamespace(completion=bad), SimpleNamespace(completion=plan)]))
    await finalize_procedure(h, goal, llm)
    messages = llm.ainvoke.await_args_list[-1].args[0]
    assert 'binding_json' in messages[0].content and 'string' in messages[0].content
    assert 'workflow_fill' in messages[-1].content and 'binding_json' in messages[-1].content
    assert 'DoneActionModel' not in messages[-1].content


@pytest.mark.asyncio
async def test_automatic_finalization_retry_budget_survives_polling(tmp_path, monkeypatch):
    import asyncio
    from app.browser_agent.finalization_jobs import request_finalization, jobs
    h, goal, _ = repair_fixture()
    (tmp_path / 'task.json').write_text(json.dumps(h))
    bad = SimpleNamespace(ainvoke=AsyncMock(side_effect=RuntimeError('unavailable')))
    for now in (100, 131):
        monkeypatch.setattr('app.browser_agent.finalization_jobs.time.time', lambda: now)
        await request_finalization(tmp_path, 'task', 'alice', goal, lambda: bad)
        await asyncio.gather(*list(jobs.values()))
    for _ in range(3):
        with pytest.raises(ValueError, match='自动整理服务'):
            await request_finalization(tmp_path, 'task', 'alice', goal, lambda: bad)
    assert bad.ainvoke.await_count == 2
    assert json.loads((tmp_path / 'task.finalization.json').read_text())['attempts'] == 2


def repair_fixture():
    h, goal, plan = fixture()
    h['history'].insert(-1, step('request_human', {'kind':'LOGIN', 'message':'Login required'}))
    return h, goal, plan


@pytest.mark.asyncio
async def test_recorded_sequence_compiles_without_constructing_model_and_preserves_bindings():
    from unittest.mock import Mock
    from app.browser_agent.procedure import digest
    h, goal, plan = fixture()
    h['history'].insert(-1, step('workflow_outputs', {}))
    before = copy.deepcopy(h)
    factory = Mock(side_effect=RuntimeError('model unavailable'))
    bundle = await finalize_procedure(h, goal, model_factory=factory)
    factory.assert_not_called()
    assert h == before
    assert bundle['provenance']['method'] == 'recorded_sequence'
    assert bundle['provenance']['retainedActions'] == [s.source for s in plan.steps]
    assert bundle['validation']['replay'] == 'not_tested'
    assert bundle['hash'] == digest({k:v for k,v in bundle.items() if k not in {'hash','parameters'}})
    replay = bind_procedure(bundle, {'audience':'Another team'})
    assert replay['history'][0]['model_output']['action'][0]['workflow_input']['value'] == 'Another team'


@pytest.mark.asyncio
async def test_direct_compilation_rejects_failed_execution_before_model_creation():
    from unittest.mock import Mock
    h, goal, _ = fixture()
    h['history'][-1]['result'][0]['success'] = False
    factory = Mock()
    with pytest.raises(ValueError, match='尚未成功'):
        await finalize_procedure(h, goal, model_factory=factory)
    factory.assert_not_called()


@pytest.mark.asyncio
async def test_auto_writes_keep_semantic_confirmation_review():
    h, goal, plan = confirmation_fixture()
    goal.approval_mode = 'AUTO'
    plan.require_confirmation = True
    model = SimpleNamespace(ainvoke=AsyncMock(return_value=SimpleNamespace(completion=plan)))
    bundle = await finalize_procedure(h, goal, model)
    model.ainvoke.assert_awaited_once()
    assert bundle['approval_mode'] == 'CONFIRM'
    assert len(bundle['provenance']['completedReviews']) == 2


@pytest.mark.asyncio
async def test_background_direct_compilation_works_with_unavailable_model(tmp_path):
    import asyncio
    from unittest.mock import Mock
    from app.browser_agent.finalization_jobs import request_finalization, jobs
    h, goal, _ = fixture()
    (tmp_path / 'task.json').write_text(json.dumps(h))
    factory = Mock(side_effect=RuntimeError('model unavailable'))
    await request_finalization(tmp_path, 'task', 'alice', goal, factory)
    await asyncio.gather(*list(jobs.values()))
    factory.assert_not_called()
    assert json.loads((tmp_path / 'task.finalization.json').read_text())['state'] == 'completed'
    bundle = json.loads((tmp_path / 'task.procedure.json').read_text())['bundle']
    assert bundle['provenance']['method'] == 'recorded_sequence'


def test_public_search_navigation_can_bind_current_input_without_retaining_literal():
    from app.browser_agent.execution_progress import source_submission_state
    from app.browser_agent.query_binding import query_url
    h, goal, _ = fixture()
    h['history'] = [step('workflow_input', {'name':'term','value':'old term'}),
                    step('navigate', {'url':'https://example.com/search?q=old+term','new_tab':False}),
                    step('workflow_artifact', {'name':'term','format':'txt','binding_json':'{"source":"term"}'}),
                    h['history'][-1]]
    goal.goal = 'Search for old term'
    records, writes = evidence(h)
    entries = [FinalStep(source=f'{i}:0',tool=next(iter(s['model_output']['action'][0])),
                         arguments_json=json.dumps(next(iter(s['model_output']['action'][0].values()))))
               for i,s in enumerate(h['history'][:-1],1)]
    plan=FinalFlow(summary='bind search',steps=entries)
    with pytest.raises(ValueError,match='动态公开搜索网址'):
        assemble(plan,records,writes,h,goal)
    args={'base_url':'https://example.com/search','query_key':'q','binding_json':'{"source":"term"}','new_tab':False}
    plan.steps[1]=FinalStep(source='2:0',tool='workflow_query',arguments_json=json.dumps(args))
    bundle=assemble(plan,records,writes,h,goal)
    bound=bind_procedure(bundle,{'term':'new & value'})
    assert bound['history'][1]['model_output']['action'][0]['workflow_query']==args
    assert 'old+term' not in json.dumps(bundle['history'])
    assert query_url(args['base_url'],args['query_key'],'new & value')=='https://example.com/search?q=new+%26+value'
    args['base_url']='https://other.example/search'
    plan.steps[1].arguments_json=json.dumps(args)
    with pytest.raises(ValueError,match='不能改变原记录'):
        assemble(plan,records,writes,h,goal)
    records['2:0']['args']['url']='https://example.com/search?q=old+term&session=secret'
    args['base_url']='https://example.com/search'
    plan.steps[1].arguments_json=json.dumps(args)
    with pytest.raises(ValueError,match='不能改变原记录'):
        assemble(plan,records,writes,h,goal)


@pytest.mark.asyncio
async def test_finalization_retains_validation_when_next_model_call_times_out(tmp_path):
    import asyncio
    from app.browser_agent.finalization_jobs import request_finalization,jobs
    h,goal,plan=repair_fixture()
    bad=plan.model_copy(deep=True)
    bad.steps[3].arguments_json=json.dumps({'name':'report','template':'${x}','bindings_json':'{"x":{"source":"missing"}}'})
    llm=SimpleNamespace(ainvoke=AsyncMock(side_effect=[SimpleNamespace(completion=bad),TimeoutError()]))
    (tmp_path/'task.json').write_text(json.dumps(h))
    await request_finalization(tmp_path,'task','alice',goal,lambda:llm)
    await asyncio.gather(*list(jobs.values()))
    failure=json.loads((tmp_path/'task.finalization.json').read_text())
    assert '超时' in failure['error'] and '最近一次校验' in failure['error']
    assert '前序输出' in failure['error']
    assert not (tmp_path/'task.procedure.json').exists()


@pytest.mark.asyncio
async def test_checkpoint_data_receipt_and_json_format_are_repaired_without_model():
    from unittest.mock import Mock
    from app.browser_agent.finalization import normalize_proposal
    h, goal, plan = repair_fixture()
    # The model mistakenly attaches the render receipt to the new review, just
    # as it may attach an upstream transform receipt. No page action is added.
    plan.steps.insert(4, FinalStep(source='4:0',tool='workflow_review',arguments_json=json.dumps({'binding_json':{'source':'report'}})))
    records,writes=evidence(h)
    with pytest.raises(ValueError,match='成功凭据'):
        assemble(plan,records,writes,h,goal)
    normalized,repairs=normalize_proposal(plan,records)
    assert normalized.steps[4].source=='' and len(repairs)==2
    assert plan.steps[4].source=='4:0'
    factory=Mock(side_effect=RuntimeError('model unavailable'))
    bundle=await finalize_procedure(h,goal,previous={'proposal':plan.model_dump(),'error':'错误的来源'},model_factory=factory)
    factory.assert_not_called()
    assert bundle['provenance']['resumedCheckpoint'] is True
    assert bundle['validation']['replay']=='not_tested'
    assert any('workflow_review' in s['model_output']['action'][0] for s in bind_procedure(bundle,bundle['parameters'])['history'])


def test_normalization_does_not_invent_page_or_extraction_receipt():
    from app.browser_agent.finalization import normalize_proposal
    h,goal,plan=fixture();records,writes=evidence(h)
    for tool in ('workflow_click','workflow_extract'):
        invalid=plan.model_copy(deep=True)
        invalid.steps.append(FinalStep(source='4:0',tool=tool,arguments_json='{}'))
        normalized,_=normalize_proposal(invalid,records)
        assert normalized.steps[-1].source=='4:0'
        with pytest.raises(ValueError,match='成功凭据'):
            assemble(normalized,records,writes,h,goal)


def test_receipt_fallback_prefers_dispatch_element_without_reconstructing():
    h,goal,plan=fixture();fill=h['history'][4];actual=copy.deepcopy(fill['state']['interacted_element'][0]);actual['attributes']['value']='sensitive input'
    fill['state']['interacted_element']=[None]
    fill['result'][0]['metadata']['elementReceipt']={'index':1,'tool':'workflow_fill','element':actual}
    records,writes=evidence(h)
    assert records['5:0']['state']['interacted_element'][0]['node_id']==actual['node_id']
    assert 'value' not in records['5:0']['state']['interacted_element'][0]['attributes']
    assemble(plan,records,writes,h,goal)
    fill['result'][0]['metadata']['elementReceipt']['index']=99
    records,writes=evidence(h)
    with pytest.raises(ValueError,match='缺少原生元素匹配信息'):assemble(plan,records,writes,h,goal)


def test_indexed_data_contract_normalization_tightens_without_inventing_values():
    from app.browser_agent.finalization import normalize_proposal
    from app.browser_agent.dataflow import Values
    contract={'type':'object','properties':{'items':{'type':'array','items':{'type':'string'}}},'required':['items']}
    plan=FinalFlow(summary='structured array',steps=[FinalStep(source='1:0',tool='workflow_extract',arguments_json=json.dumps({'name':'headlines','instruction':'Read fresh headlines','output_schema_json':json.dumps(contract)})),FinalStep(source='',tool='workflow_artifact',arguments_json=json.dumps({'name':'result','format':'txt','binding_json':{'source':'headlines','path':['items',{'index':2}]}}))])
    normalized,repairs=normalize_proposal(plan,{})
    out=json.loads(json.loads(normalized.steps[0].arguments_json)['output_schema_json']);ref=json.loads(json.loads(normalized.steps[1].arguments_json)['binding_json'])
    assert out['properties']['items']['minItems']==3 and ref['path']==['items',2]
    values=Values()
    with pytest.raises(ValueError):values.put('headlines',out,{'items':['only one']})
    values.put('headlines',out,{'items':['a','b','new']});assert values.resolve(ref)=='new'
