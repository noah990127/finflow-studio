import copy,json
from types import SimpleNamespace
from unittest.mock import AsyncMock
import pytest
from app.browser_agent.page_dependencies import validate_pages,PageDependencyError
from app.browser_agent.finalization import FinalFlow,FinalStep,assemble,evidence,finalize_procedure
from app.browser_agent.page_repair import repair_pages
from app.browser_agent.procedure import bind_procedure,digest
from test_browser_finalization import fixture
from test_browser_dataflow import step

def page_fixture():
 h,g,_=fixture()
 first=step('navigate',{'url':'https://example.com/wrong','new_tab':True})
 second=step('navigate',{'url':'https://example.com/rates','new_tab':False});second['state']['url']='https://example.com/wrong'
 h['history'][2:2]=[first,second]
 for item in h['history'][4:-1]:item['state']['url']='https://example.com/rates'
 plan=FinalFlow(summary='page steps',steps=[FinalStep(source=f'{i}:0',tool=next(iter(s['model_output']['action'][0])),arguments_json=json.dumps(next(iter(s['model_output']['action'][0].values())))) for i,s in enumerate(h['history'][:-1],1)])
 return h,g,plan

def broken_archive():
 h,g,p=page_fixture();b=assemble(p,*evidence(h),h,g)
 b['history']['history'].pop(3);b['provenance']['retainedActions'].pop(3);b['provenance'].pop('stepSources',None)
 for binding in b['bindings']:
  if binding['step']>3:binding['step']-=1
 b.pop('pageValidation',None);b['compilerRevision']='final-flow-v4'
 b['hash']=digest({k:v for k,v in b.items() if k not in {'hash','parameters'}})
 return h,b

def test_missing_navigation_restored_before_publication():
 h,g,p=page_fixture();p.steps.pop(3)
 bundle=assemble(p,*evidence(h),h,g)
 assert bundle['provenance']['restoredNavigationSources']==['4:0']
 bind_procedure(bundle,bundle['parameters'])

def test_old_archive_cannot_bypass_by_claiming_validation_passed():
 _,b=broken_archive();b['pageValidation']={'status':'passed','revision':'page-sequence-v1'}
 b['hash']=digest({k:v for k,v in b.items() if k not in {'hash','parameters'}})
 with pytest.raises(PageDependencyError):bind_procedure(b,b['parameters'])

def test_repair_restores_only_receipted_navigation_preserving_all_actions():
 h,b=broken_archive();before=copy.deepcopy(b);fixed=repair_pages(b,h)
 assert fixed['hash']!=b['hash'] and b==before
 assert fixed['parameters']==b['parameters']
 assert fixed['validation']['replay']=='not_tested' and fixed['validation']['firstExecution']=='not_tested'
 assert fixed['provenance']['restoredNavigationSources']==['4:0']
 actions=lambda x:[a for s in x['history']['history'] for a in s['model_output']['action']]
 restored=actions(fixed);restored.pop(3);assert restored==actions(b)
 bind_procedure(fixed,fixed['parameters'])

def test_no_success_receipt_means_no_automatic_repair():
 h,b=broken_archive();h['history'][3]['result'][0]['error']='failed'
 b['provenance']['sourceHistoryHash']=digest(h);b['hash']=digest({k:v for k,v in b.items() if k not in {'hash','parameters'}})
 with pytest.raises(ValueError,match='没有唯一、完整'):repair_pages(b,h)

@pytest.mark.asyncio
async def test_direct_compiler_preserves_navigation_without_model_reconstruction():
 h,g,p=page_fixture();bad=p.model_copy(deep=True);bad.steps.pop(3)
 llm=SimpleNamespace(ainvoke=AsyncMock(side_effect=[SimpleNamespace(completion=bad),SimpleNamespace(completion=p)]))
 b=await finalize_procedure(h,g,llm)
 llm.ainvoke.assert_not_awaited()
 assert '4:0' in b['provenance']['retainedActions']
 assert b['validation']['replay']=='not_tested'

def action(name,args,url):return {'state':{'url':url},'model_output':{'action':[{name:args}]}}

def test_replaced_and_duplicate_tabs_are_not_unique_sources():
 a='https://example.com/start';b='https://example.com/other'
 with pytest.raises(PageDependencyError):validate_pages({'history':[action('navigate',{'url':b},a),action('workflow_extract',{},a)]},a)
 with pytest.raises(PageDependencyError):validate_pages({'history':[action('navigate',{'url':b,'new_tab':True},a),action('navigate',{'url':b,'new_tab':True},b),action('navigate',{'url':a,'new_tab':True},b),action('workflow_extract',{},b)]},a)

def test_click_needs_post_action_evidence_for_page_transition():
 a='https://example.com/start';b='https://example.com/other';steps=[action('workflow_click',{'effect':'read'},a),action('workflow_extract',{},b)]
 with pytest.raises(PageDependencyError):validate_pages({'history':steps},a)
 steps[0]['pageContext']={'afterUrl':b,'newTab':False};validate_pages({'history':steps},a)

def test_errors_omit_url_credentials():
 with pytest.raises(PageDependencyError) as failure:validate_pages({'history':[action('workflow_extract',{},'https://example.com/rates?token=secret')]},'https://example.com/')
 assert 'secret' not in str(failure.value)

@pytest.mark.asyncio
async def test_validation_api_rejects_invalid_archive_and_checks_auth(monkeypatch):
 import httpx
 from app.browser_agent.service import app
 monkeypatch.setenv('BROWSER_AGENT_TOKEN','test-token-'*4)
 h,b=broken_archive()
 async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app),base_url='http://test') as c:
  headers={'Authorization':'Bearer '+'test-token-'*4,'X-Finflow-Owner':'alice'}
  result=await c.post('/procedures/validate',headers=headers,json={'bundle':b})
  assert result.status_code==422 and '页面依赖' in result.json()['error']
  result=await c.post('/procedures/validate',headers=headers,json={'bundle':repair_pages(b,h)})
  assert result.status_code==200 and result.json()['revision']=='page-sequence-v2'
  assert (await c.post('/procedures/validate',json={'bundle':b})).status_code==403


def test_restore_only_recorded_read_click_in_same_search_segment():
 from app.browser_agent.page_repair import restore_recorded_navigation
 a='https://example.com/search'; b='https://example.com/article'
 def record(tool,args,url,after=None):
  r={'tool':tool,'args':args,'failed':False,'state':{'url':url}}
  if after:r['pageContext']={'afterUrl':after,'newTab':False}
  return r
 records={'1:0':record('workflow_extract',{},a), '2:0':record('workflow_click',{'index':2,'effect':'read','operation':'open_article'},a,b), '3:0':record('workflow_extract',{},b)}
 steps=[{'_source':'1:0',**action('workflow_extract',{},a)},{'_source':'3:0',**action('workflow_extract',{},b)}]
 restored,added=restore_recorded_navigation(steps,records,a)
 assert added==['2:0'] and restored[1]['model_output']['action'][0]['workflow_click']['index']==2
 records['2:0']['args']['effect']='write'
 with pytest.raises(ValueError,match='没有唯一、完整'):restore_recorded_navigation(steps,records,a)
 records['2:0']['args']['effect']='read'
 other={'1:0':records['1:0'],'1:1':record('navigate',{'url':a+'?q=other'},a,a),'2:0':records['2:0'],'3:0':records['3:0']}
 with pytest.raises(ValueError,match='没有唯一、完整'):restore_recorded_navigation(steps,other,a)


def test_hash_route_is_a_page_identity_not_session_data():
 from app.browser_agent.procedure import entry_url
 inbox='https://example.com/app?session=secret#/inbox';sent='https://example.com/app?session=secret#/sent?token=private'
 assert entry_url(inbox)=='https://example.com/app#/inbox'
 assert entry_url(sent)=='https://example.com/app#/sent'
 assert entry_url('https://example.com/app#callback_token')=='https://example.com/app'
 with pytest.raises(PageDependencyError):validate_pages({'history':[action('workflow_fill',{},sent)]},inbox)
 steps=[action('workflow_click',{'effect':'read'},inbox),action('workflow_fill',{},sent)]
 steps[0]['pageContext']={'afterUrl':sent,'newTab':False}
 assert validate_pages({'history':steps},inbox)['status']=='passed'
