import copy
import json
from types import SimpleNamespace as NS
from unittest.mock import AsyncMock
import pytest
from app.browser_agent.live_draft import LiveDraft
from app.browser_agent.runtime import BrowserGoal
from app.browser_agent.procedure import bind_procedure
from app.browser_agent.finalization_jobs import request_finalization, jobs
from test_browser_dataflow import step, Registry
from app.browser_agent.flow_tools import register, StructuredPage


def fixture():
    goal=BrowserGoal(url='https://example.org/',goal='Read current list and export results',approval_mode='AUTO',allowed_domains=['example.org'])
    listing={'type':'array','minItems':2,'maxItems':3,'items':{'type':'object','properties':{'title':{'type':'string'}},'required':['title']}}
    steps=[step('workflow_extract',{'name':'list','instruction':'Read current list','output_schema_json':json.dumps(listing)}),
           step('workflow_collect',{'name':'results','binding_json':'{"source":"list"}','item_path':['title'],'base_url':'https://example.org/search',
               'query_key':'q','instruction':'Read the current matching item','output_schema_json':'{"type":"object","properties":{"summary":{"type":"string"}},"required":["summary"]}'}),
           step('workflow_artifact',{'name':'results','format':'json','binding_json':'{"source":"results"}'})]
    for s in steps:
        s['state']['url']='https://example.org/'
    steps[-1]['state']['url']='https://example.org/search'
    done=step('done',{'success':True});done['result'][0]['success']=True;done['state']['url']='https://example.org/search'
    return goal,{'history':steps+[done]}


@pytest.mark.asyncio
async def test_live_draft_first_run_and_changed_list_replay_without_finalizer(tmp_path):
    goal,history=fixture();draft=LiveDraft(tmp_path/'task.draft.json','alice',goal,tmp_path/'task.json')
    for i in range(1,len(history['history'])):
        draft.observe({'history':history['history'][:i]})
        saved=json.loads(draft.path.read_text())
        assert saved['completedSteps']==i and saved['validation']['sourceExecution']=='in_progress'
    with pytest.raises(ValueError,match='尚未成功'):
        draft.seal({'history':history['history'][:-1]})
    draft.observe(history)
    bundle=draft.seal(history)
    assert bundle['provenance']['method']=='live_compiled'
    assert bundle['provenance']['finalizationAttempts']==0
    assert bundle['validation']['replay']=='not_tested'
    # Simulate a restart between seal and publication: archive uses the exact draft.
    forbidden=NS(ainvoke=AsyncMock(side_effect=AssertionError('compiler should not call a model')))
    await request_finalization(tmp_path,'task','alice',goal,lambda:forbidden)
    assert json.loads((tmp_path/'task.procedure.json').read_text())['bundle']['hash']==bundle['hash']
    forbidden.ainvoke.assert_not_awaited()
    # Execute the same typed steps with current two-item and three-item lists.
    from urllib.parse import urlsplit,parse_qs
    for titles in (['Alpha','Beta'],['New & A','New B','New C']):
        tools=Registry();tools.registry=NS(create_action_model=lambda:lambda **kw:kw)
        tools.act=AsyncMock(return_value=NS(error=None))
        browser=NS(get_browser_state_summary=AsyncMock(return_value=NS(dom_state=NS(llm_representation=lambda:'current page'))),take_screenshot=AsyncMock(return_value=None))
        values=[{'title':t} for t in titles]
        replies=[NS(completion=StructuredPage(json_value=json.dumps(values)))]+[NS(completion=StructuredPage(json_value=json.dumps({'summary':t+' fresh'}))) for t in titles]
        llm=NS(ainvoke=AsyncMock(side_effect=replies));files=[]
        register(tools,browser,llm,AsyncMock(),files)
        for item in bind_procedure(bundle,{})['history']:
            name,args=next(iter(item['model_output']['action'][0].items()));result=await tools.actions[name](**args);assert not result.error
        assert [parse_qs(urlsplit(c.args[0]['navigate']['url']).query)['q'][0] for c in tools.act.await_args_list]==titles
        import base64
        report=json.loads(base64.b64decode(files[0]['bytes']));assert [x['query'] for x in report]==titles
        assert [x['value']['summary'] for x in report]==[t+' fresh' for t in titles]


def test_live_draft_cannot_publish_inflight_submission(tmp_path):
    goal,history=fixture();draft=LiveDraft(tmp_path/'task.draft.json','alice',goal,tmp_path/'task.json')
    draft.observe(history)
    index=draft.dispatch({'workflow_click':{'effect':'write','operation':'submit','index':1}})
    assert json.loads(draft.path.read_text())['dispatches'][index]['state']=='DISPATCHING'
    with pytest.raises(ValueError,match='未确认'):
        draft.seal(history)


@pytest.mark.asyncio
async def test_partial_collection_never_publishes_complete_data():
    goal,history=fixture();tools=Registry();tools.registry=NS(create_action_model=lambda:lambda **kw:kw)
    tools.act=AsyncMock(side_effect=[NS(error=None),NS(error='blocked')])
    browser=NS(get_browser_state_summary=AsyncMock(return_value=NS(dom_state=NS(llm_representation=lambda:'current page'))),take_screenshot=AsyncMock(return_value=None))
    llm=NS(ainvoke=AsyncMock(side_effect=[NS(completion=StructuredPage(json_value='[{"title":"A"},{"title":"B"}]')),
                                        NS(completion=StructuredPage(json_value='{"summary":"A"}'))]))
    values=register(tools,browser,llm,AsyncMock(),[])
    for item in history['history'][:2]:
        name,args=next(iter(item['model_output']['action'][0].items()));result=await tools.actions[name](**args)
    assert result.error and '2/2' in result.error
    assert 'results' not in values.values


@pytest.mark.asyncio
async def test_durable_task_store_recovers_completed_business_and_deduplicates_request(tmp_path):
    from app.browser_agent.service import OwnerStore, owner
    from app.browser_agent.procedure import digest
    from a2a.types import Message,Part,TextPart,TaskStatus,TaskState
    from a2a.utils import new_task,new_agent_text_message
    goal,history=fixture()
    actor=owner.set('alice')
    try:
        first=OwnerStore(tmp_path/'tasks')
        task=new_task(Message(role='user',message_id='request',parts=[Part(root=TextPart(text='run'))]))
        task.status=TaskStatus(state=TaskState.working,message=new_agent_text_message('working'))
        task.metadata={'requestKey':'same-request','goalHash':digest(goal.model_dump())}
        await first.save(task)
        draft=LiveDraft(tmp_path/(task.id+'.draft.json'),'alice',goal,tmp_path/(task.id+'.json'))
        draft.observe(history);draft.seal(history)
        restarted=OwnerStore(tmp_path/'tasks')
        recovered=await restarted.lookup_request('same-request',goal)
        assert recovered.id==task.id and recovered.status.state==TaskState.completed
        assert recovered.metadata['procedureState']=='FINALIZING'
        with pytest.raises(ValueError,match='cannot change'):
            await restarted.lookup_request('same-request',goal.model_copy(update={'goal':'different request'}))
        other=owner.set('bob')
        try: assert await restarted.get(task.id) is None
        finally: owner.reset(other)
    finally: owner.reset(actor)


@pytest.mark.asyncio
async def test_interrupted_task_does_not_relaunch_after_restart(tmp_path):
    from app.browser_agent.service import OwnerStore,owner
    from app.browser_agent.procedure import digest
    from a2a.types import Message,Part,TextPart,TaskStatus,TaskState
    from a2a.utils import new_task
    goal,_=fixture();actor=owner.set('alice')
    try:
        store=OwnerStore(tmp_path/'tasks');task=new_task(Message(role='user',message_id='request',parts=[Part(root=TextPart(text='run'))]))
        task.status=TaskStatus(state=TaskState.working)
        task.metadata={'requestKey':'same-request','goalHash':digest(goal.model_dump())}
        await store.save(task)
        draft=LiveDraft(tmp_path/(task.id+'.draft.json'),'alice',goal,tmp_path/(task.id+'.json'))
        draft.dispatch({'workflow_click':{'index':1,'operation':'submit','effect':'write'}})
        recovered=await OwnerStore(tmp_path/'tasks').lookup_request('same-request',goal)
        assert recovered.id==task.id and recovered.status.state==TaskState.canceled
        assert recovered.metadata['sourceSubmissionState']=='UNKNOWN'
    finally:owner.reset(actor)


def test_live_compile_replaces_copied_editable_input_in_body_not_only_review(tmp_path):
    goal,history=fixture();goal.goal='Generate report for Team'
    h=[step('workflow_input',{'name':'header','value':'Team'}),
       step('workflow_render',{'name':'report','template':'Team report','bindings_json':'{}'}),
       step('workflow_render',{'name':'preview','template':'${header}: ${body}','bindings_json':'{"header":{"source":"header"},"body":{"source":"report"}}'}),
       step('workflow_review',{'binding_json':'{"source":"preview"}'}),
       step('workflow_artifact',{'name':'report','format':'txt','binding_json':'{"source":"report"}'})]
    for s in h:s['state']['url']=goal.url
    done=step('done',{'success':True});done['result'][0]['success']=True;h.append(done)
    draft=LiveDraft(tmp_path/'task.draft.json','alice',goal,tmp_path/'task.json');draft.observe({'history':h});bundle=draft.seal({'history':h})
    render=next(s['model_output']['action'][0]['workflow_render'] for s in bundle['history']['history'] if 'workflow_render' in s['model_output']['action'][0])
    assert 'Team' not in render['template'];assert json.loads(render['bindings_json'])=={'platform_input_header':{'source':'header'}}
    from app.browser_agent.dataflow import Values,TEXT,document
    values=Values();values.put('header',TEXT,'Operations')
    assert values.render(render['template'],document(render['bindings_json']))=='Operations report'


@pytest.mark.asyncio
async def test_business_stage_markers_are_preserved_and_replay_order_checked(tmp_path):
    from app.browser_agent.runtime import BrowserBusinessStage
    goal,history=fixture();goal.business_stages=[BrowserBusinessStage(id='read',title='读取列表'),BrowserBusinessStage(id='collect',title='逐项查询'),BrowserBusinessStage(id='report',title='生成结果')]
    original=history['history'][:-1];expanded=[]
    for stage,item in zip(goal.business_stages,original):
        marker=step('workflow_stage',{'stage_id':stage.id});marker['state']['url']=item['state']['url'];expanded.extend([marker,item])
    expanded.append(history['history'][-1]);history={'history':expanded}
    draft=LiveDraft(tmp_path/'task.draft.json','alice',goal,tmp_path/'task.json');draft.observe(history);bundle=draft.seal(history)
    assert [s['id'] for s in bundle['business_stages']]==['read','collect','report']
    assert draft.summary()['activeStageId']=='report'
    tools=Registry();register(tools,object(),object(),AsyncMock(),[],business_stages=goal.business_stages)
    assert (await tools.actions['workflow_stage']('report')).error
    for stage in goal.business_stages:assert not (await tools.actions['workflow_stage'](stage.id)).error
