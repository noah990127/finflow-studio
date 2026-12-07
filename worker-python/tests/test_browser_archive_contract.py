import json
import pytest

from app.browser_agent.finalization import closed_readonly_tab_excursions, evidence
from app.browser_agent.finalization_jobs import archived_goal
from app.browser_agent.runtime import BrowserGoal
from test_browser_dataflow import step


def test_export_uses_actual_dispatch_scope_not_platform_planner_fields(tmp_path):
    spec = BrowserGoal(url='https://example.com', goal='交付报告', approval_mode='AUTO',
                       business_stages=[{'id':'mail','title':'交付'}])
    (tmp_path/'task.draft.json').write_text(json.dumps({'owner':'alice','goal':spec.model_dump()}))
    planner = {'url':spec.url,'goal':spec.goal,'attachment_refs':[{'resourceId':'r'}], 'stage_ids':['mail']}
    assert archived_goal(tmp_path,'task','alice',planner,BrowserGoal) == spec
    with pytest.raises(ValueError,match='Task not found'):
        archived_goal(tmp_path,'task','bob',planner,BrowserGoal)
    with pytest.raises(ValueError,match='目标已变化'):
        archived_goal(tmp_path,'task','alice',{**planner,'goal':'不同的报告'},BrowserGoal)


def preview_history():
    original = {'target_id':'original','url':'https://example.com/compose'}
    preview = {'target_id':'preview','url':'https://example.com/preview'}
    a = step('workflow_click',{'index':2,'operation':'preview','effect':'read'})
    a['model_output']['action'][0]['workflow_click']['unless_visible']=None  # defaults omitted from native receipt
    b = step('workflow_tab',{'url':preview['url']})
    b['result'][0]['error']='ambiguous'
    c = step('close',{'tab_id':'preview'})
    d = step('done',{'success':True});d['result'][0]['success']=True
    for s,tabs in [(a,[original]),(b,[original,preview]),(c,[original,preview]),(d,[original])]:
        s['state']['tabs']=tabs
        s['state']['url']=original['url']
    return {'history':[a,b,c,d]}


def test_proven_temporary_preview_roundtrip_does_not_pollute_replay():
    h=preview_history()
    assert closed_readonly_tab_excursions(h)=={1,2,3}
    assert evidence(h)==({},[])
    assert len(h['history'])==4  # retain audit record


@pytest.mark.parametrize('change',['original_closed','write','successful_read','teaching','changed_url'])
def test_unproven_or_material_excursion_is_not_removed(change):
    h=preview_history();a,b,c,d=h['history']
    if change=='original_closed':
        c['model_output']['action'][0]['close']['tab_id']='original'
        c['result'][0]['metadata']['executedAction']['close']['tab_id']='original'
    elif change=='write':
        a['model_output']['action'][0]['workflow_click']['effect']='write'
        a['result'][0]['metadata']['executedAction']['workflow_click']['effect']='write'
    elif change=='successful_read':
        b['result'][0].pop('error')
    elif change=='teaching':
        h['humanTeaching']=[{'afterStep':2}]
    else:
        import copy
        d['state']['tabs']=copy.deepcopy(d['state']['tabs']);d['state']['tabs'][0]['url']='https://example.com/other'
    assert closed_readonly_tab_excursions(h)==set()


def inspection_route_history():
    inbox='https://example.com/app?session=private#/inbox'
    history='https://example.com/app?session=private#/history'
    steps=[step('workflow_stage',{'stage_id':'delivery'}),
           step('workflow_click',{'index':2,'operation':'open_records','effect':'read'}),
           step('workflow_click',{'index':3,'operation':'inspect_prior','effect':'read'}),
           step('workflow_compare_prior_attachments',{}),step('go_back',{}),
           step('workflow_click',{'index':4,'operation':'new_transaction','effect':'read'}),
           step('workflow_fill',{'index':5}),step('done',{'success':True})]
    for s,url in zip(steps,[inbox,inbox,history,history,history,inbox,inbox,inbox]):
        s['state'].update(url=url,tabs=[{'target_id':'same','url':url}])
    steps[-1]['result'][0]['success']=True
    return {'history':steps}


def test_read_only_inspection_loop_removed_but_current_preparation_preserved():
    from app.browser_agent.finalization import closed_observation_routes
    h=inspection_route_history()
    assert closed_observation_routes(h)=={2,3,4,5}
    records,writes=evidence(h)
    assert list(records)==['1:0','6:0','7:0']
    assert len(h['history'])==8


@pytest.mark.parametrize('change',['write','input','different_tab','teaching','no_comparison'])
def test_do_not_remove_material_or_unproven_route_loop(change):
    from app.browser_agent.finalization import closed_observation_routes
    h=inspection_route_history();s=h['history'][2]
    if change=='write':
        s['model_output']['action'][0]['workflow_click']['effect']='write';s['result'][0]['metadata']['executedAction']['workflow_click']['effect']='write'
    elif change=='input':h['history'][2]=step('workflow_extract',{'name':'current_data'})
    elif change=='different_tab':s['state']['tabs'][0]['target_id']='other'
    elif change=='teaching':h['humanTeaching']=[{'afterStep':3}]
    else:
        s=h['history'][3];s['model_output']['action']=[{'wait':{}}];s['result'][0]['metadata']['executedAction']={'wait':{}}
    assert closed_observation_routes(h)==set()
