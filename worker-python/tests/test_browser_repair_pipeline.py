import json
from types import SimpleNamespace
from unittest.mock import AsyncMock
import pytest
from app.browser_agent.runtime import BrowserGoal
from app.browser_agent.finalization import evidence, assemble, finalize_procedure, FinalStep
from app.browser_agent.page_dependencies import validate_pages
from app.browser_agent.page_repair import restore_recorded_navigation
from app.browser_agent.flow_tools import register
from test_browser_finalization import fixture
from test_browser_dataflow import step, Registry
from test_browser_agent import setup

@pytest.mark.parametrize('goal',['发送前向我展示正文，获得确认后发送','未经我确认不得提交','等待我的同意再付款','请不要自动发送邮件','Ask for my confirmation before sending','Wait for explicit approval before submission',"Don't send until I confirm"])
def test_explicit_confirmation_cannot_be_overridden_by_auto(goal):
 assert BrowserGoal(url='https://example.com',goal=goal,approval_mode='AUTO').approval_mode=='CONFIRM'

def test_auto_remains_available_without_confirmation_constraint():
 assert BrowserGoal(url='https://example.com',goal='查询并发送日报',approval_mode='AUTO').approval_mode=='AUTO'
 assert BrowserGoal(url='https://example.com',goal='发送日报',approval_mode='AUTO',require_confirmation=True).approval_mode=='CONFIRM'

def test_redirect_navigation_restored_from_successful_records_only():
 a='https://example.com/';b='https://mail.example.com/interstitial';c='https://mail.example.com/inbox'
 records={'22:0':{'tool':'navigate','args':{'url':b,'new_tab':True},'state':{'url':a},'pageContext':{'afterUrl':b,'newTab':True},'failed':False},'23:0':{'tool':'wait','args':{'seconds':1},'state':{'url':b},'pageContext':{'afterUrl':c,'newTab':False},'failed':False}}
 steps=[{'state':{'url':c},'model_output':{'action':[{'workflow_extract':{}}]}}]
 repaired,added=restore_recorded_navigation(steps,records,a)
 assert added==['22:0','23:0'] and len(repaired)==3 and len(steps)==1
 validate_pages({'history':repaired},a)
 del repaired[1]['pageContext']
 with pytest.raises(ValueError):validate_pages({'history':repaired},a)
 records['23:0']['failed']=True
 with pytest.raises(ValueError,match='不能自动补造'):restore_recorded_navigation(steps,records,a)

def repeated_writes():
 h,goal,_=fixture()
 for n in (1,2):h['history'].insert(-1,step('workflow_click',{'index':2,'operation':f'send_{n}','effect':'write'}))
 return h,goal

@pytest.mark.asyncio
async def test_click_receipts_do_not_prove_repeated_business_success():
 h,goal=repeated_writes();model=SimpleNamespace(ainvoke=AsyncMock())
 with pytest.raises(ValueError,match='点击成功不等于发送成功'):await finalize_procedure(h,goal,model)
 model.ainvoke.assert_not_awaited()

def test_verified_rejection_can_be_omitted_but_unknown_submission_cannot():
 h,goal=repeated_writes();first=h['history'][-3]['result'][0]
 first['metadata']['submissionOutcome']={'state':'rejected','verified':True,'evidence':'服务器拒绝：收件地址无效'}
 records,writes=evidence(h);assert writes==['8:0'] and records['7:0']['failed']
 first['error']='当前表单明确拒绝输入校验'
 records,writes=evidence(h);assert writes==['8:0'] and records['7:0']['failed']
 first.pop('error')
 first['metadata']['submissionOutcome']['verified']=False
 with pytest.raises(ValueError,match='逐次业务结果'):evidence(h)

def test_native_optional_defaults_are_semantically_equal():
 h,goal,plan=fixture();s=step('search_page',{'pattern':'Gold','regex':False,'case_sensitive':False,'context_chars':100,'max_results':5})
 s['result'][0]['metadata']['executedAction']['search_page']['css_scope']=None
 h['history'].insert(-1,s);plan.steps.append(FinalStep(source='7:0',tool='search_page',arguments_json=json.dumps(s['model_output']['action'][0]['search_page'])))
 assemble(plan,*evidence(h),h,goal)

@pytest.mark.asyncio
async def test_retry_receives_last_proposal_and_concrete_error():
 from test_browser_finalization import repair_fixture
 h,goal,plan=repair_fixture();llm=SimpleNamespace(ainvoke=AsyncMock(return_value=SimpleNamespace(completion=plan)))
 bad=plan.model_copy(deep=True);bad.steps[3].arguments_json=json.dumps({'name':'report','template':'${x}','bindings_json':'{"x":{"source":"missing"}}'})
 await finalize_procedure(h,goal,llm,previous={'proposal':bad.model_dump(),'error':'missing navigation'})
 messages=llm.ainvoke.await_args.args[0];assert len(messages)==3 and '绑定必须引用已声明的前序输出' in messages[-1].content

@pytest.mark.asyncio
async def test_native_validation_rejection_prevents_dispatch():
 tools=Registry();tools.registry=SimpleNamespace(create_action_model=lambda:lambda **kwargs:kwargs);tools.act=AsyncMock(return_value=SimpleNamespace(error=None,metadata=None))
 page=SimpleNamespace(evaluate=AsyncMock(return_value='{"invalid":true}'));browser=SimpleNamespace(get_current_page=AsyncMock(return_value=page))
 register(tools,browser,None,None,[],'AUTO')
 result=await tools.actions['workflow_click'](index=1,operation='send',effect='write')
 assert result.metadata['preflightRejected'] and result.metadata['submissionOutcome']['state']=='rejected';tools.act.assert_not_awaited()
 page.evaluate.return_value='{"invalid":false}'
 result=await tools.actions['workflow_click'](index=1,operation='send',effect='write')
 assert result.metadata['submissionOutcome']['state']=='unknown' and result.metadata['submissionOutcome']['verified'] is False;tools.act.assert_awaited_once()

@pytest.mark.asyncio
async def test_actual_auto_executor_waits_for_user_when_goal_requires_confirmation(setup):
 from test_browser_agent import Queue,request,wait_state
 from a2a.types import TaskState
 store,executor,runtime=setup;receipts=[]
 async def run(spec,workspace,progress,human):receipts.append(await human('收件人、主题、正文','APPROVAL'));return 'verified'
 runtime.run=run;queue=Queue()
 await executor.execute(request(approved=True,requestKey='confirmation-policy',browserGoal={'url':'https://example.com','goal':'发送前先让我确认','approval_mode':'AUTO'}),queue)
 task=await wait_state(store,queue.events[-1].id,TaskState.input_required);assert not receipts
 await executor.execute(request(task,command='approve',promptId=task.metadata['promptId']),Queue());await wait_state(store,task.id,TaskState.completed)
 assert receipts[0].get('source')!='execution_policy'

@pytest.mark.asyncio
async def test_evidence_blocker_is_persisted_without_model_or_background_retry(tmp_path):
 from app.browser_agent.finalization_jobs import request_finalization, jobs
 h,goal=repeated_writes();(tmp_path/'task.json').write_text(json.dumps(h))
 (tmp_path/'task.candidate.json').write_text(json.dumps({'owner':'alice'}))
 def factory():raise AssertionError('Invalid evidence must never invoke a model')
 with pytest.raises(ValueError,match='Task not found'):
  await request_finalization(tmp_path,'task','bob',goal,factory,retry=True)
 assert not (tmp_path/'task.finalization.json').exists()
 for retry in (False,True):
  with pytest.raises(ValueError,match='逐次业务结果'):
   await request_finalization(tmp_path,'task','alice',goal,factory,retry=retry)
 state=json.loads((tmp_path/'task.finalization.json').read_text())
 assert state['state']=='failed' and state['owner']=='alice' and state['attempts']==2
 assert (str(tmp_path.resolve()),'alice','task') not in jobs
