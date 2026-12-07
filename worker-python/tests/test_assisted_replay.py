import copy
from types import SimpleNamespace as NS
from app.browser_agent.assisted_replay import build_candidate,observed_control,save_assistance
from app.browser_agent.procedure import ENGINE,digest,bind_procedure


def fixture():
    action={'workflow_click':{'effect':'read','operation':'open_form','index':1}}
    body={'version':2,'engine':ENGINE,'url':'https://example.org/app','goal':'Prepare form','allowed_domains':[],'approval_mode':'AUTO',
          'history':{'history':[{'model_output':{'action':[action]},'state':{'url':'https://example.org/app','interacted_element':[{}]}}]},
          'effects':{'writeOperations':[]},'toolVersions':{'workflow_click':1},'bindings':[],'validation':{'static':'passed','replay':'passed'}}
    return {**body,'hash':digest(body),'parameters':{}}


def test_candidate_is_separate_and_not_verified(tmp_path):
    original=fixture();before=copy.deepcopy(original)
    candidate=build_candidate(original,{0:{'index':5,'element':{'node_name':'BUTTON'}}})
    assert candidate['status']=='NEEDS_REVIEW';b=candidate['bundle'];assert b['hash']!=original['hash'] and original==before
    assert b['validation']['replay']=='not_tested' and b['validation']['assistedExecution']=='succeeded'
    assert bind_procedure(b,b['parameters'])['history'][0]['model_output']['action'][0]['workflow_click']['index']==5
    save_assistance(tmp_path,original,0,'returned');save_assistance(tmp_path,original,1,'verified')
    assert 'sourceHash' in (tmp_path/'assistance.json').read_text()


def test_never_learn_unreceipted_or_sensitive_target():
    payload={'workflow_click':{'effect':'read','index':4}}
    matched=NS(model_dump=lambda **_:payload)
    assert observed_control(matched,[NS(error=None,metadata={})]) is None
    element={'node_id':1,'backend_node_id':2,'node_name':'INPUT','x_path':'/html/body/input','element_hash':3,'attributes':{'type':'password','value':'private'}}
    meta={'executedAction':payload,'elementReceipt':{'tool':'workflow_click','index':4,'element':element}}
    assert observed_control(matched,[NS(error=None,metadata=meta)]) is None
    element['attributes']['type']='text';element['node_value']='private';element['attributes']['aria-label']='private'
    result=observed_control(matched,[NS(error=None,metadata=meta)]);assert result and 'private' not in str(result)


def test_semantic_recovery_uses_exact_unique_label_and_never_submits():
    from app.browser_agent.assisted_replay import unique_semantic_control
    old=NS(node_name='BUTTON',attributes={'aria-label':'Open draft','id':'old'})
    new=NS(node_name='BUTTON',attributes={'aria-label':'Open draft','id':'new'})
    state=NS(dom_state=NS(selector_map={4:new,5:NS(node_name='BUTTON',attributes={'aria-label':'Open draft history'})}))
    assert unique_semantic_control(old,{'workflow_click':{'effect':'read'}},state)==4
    assert unique_semantic_control(old,{'workflow_click':{'effect':'write'}},state) is None
    state.dom_state.selector_map[6]=new
    assert unique_semantic_control(old,{'workflow_click':{'effect':'read'}},state) is None
