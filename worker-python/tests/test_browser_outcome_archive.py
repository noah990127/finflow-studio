import json, hashlib, copy
import pytest
from app.browser_agent.outcome_archive import load_outcomes
from app.browser_agent.procedure import digest
from app.browser_agent.finalization import evidence
from app.browser_agent.calculation import calculate
from test_browser_repair_pipeline import repeated_writes

@pytest.mark.parametrize('gold,fx,expected',[('3,653.53','6.65415','781.62'),('4000','7','900.22')])
def test_decimal_conversion_uses_current_bound_values(gold,fx,expected):
 assert calculate('gold * fx / 31.1034768',{'gold':gold,'fx':fx},2)==expected

@pytest.mark.parametrize('expression,values',[('__import__("os").system("echo fail")',{}),('x ** 99',{'x':2}),('x / 0',{'x':2}),('x',{'x':'unknown'}),('x',{'x':'3,65.3'}),('x',{'x':'1e900'}),('x',{'x':True})])
def test_calculation_rejects_code_and_invalid_data(expression,values):
 with pytest.raises(ValueError):calculate(expression,values,2)

def setup_archive(tmp_path):
 h,_=repeated_writes();source='7:0';image=b'archived screenshot fixture'
 h['history'][7]['state']['screenshot_path']='/original/step8.png'
 record={'owner':'alice','historyHash':digest(h),'outcomes':{source:{'state':'rejected','evidence':'Invalid recipient; website rejected submission','method':'reviewed_post_action_screenshot','screenshotSource':'/original/step8.png','screenshotHash':hashlib.sha256(image).hexdigest()}}}
 p=tmp_path/'submission-evidence'/'task'/'7-0.png';p.parent.mkdir(parents=True);p.write_bytes(image)
 (tmp_path/'task.outcomes.json').write_text(json.dumps(record));return h,p

def test_reviewed_rejection_omits_only_failed_submission_and_keeps_original_history(tmp_path):
 h,_=setup_archive(tmp_path);original=copy.deepcopy(h)
 records,writes=evidence(h,load_outcomes(tmp_path,'task','alice',h))
 assert writes==['8:0'] and records['7:0']['failed'] and h==original

@pytest.mark.parametrize('change',['owner','history','image','source'])
def test_review_cannot_be_reused_on_other_owner_history_or_screenshot(tmp_path,change):
 h,image=setup_archive(tmp_path);actor='alice'
 if change=='owner':actor='bob'
 elif change=='history':h['history'][0]['state']['url']='https://other.test/'
 elif change=='image':image.write_bytes(b'changed')
 else:
  p=tmp_path/'task.outcomes.json';r=json.loads(p.read_text());r['outcomes']['7:0']['screenshotSource']='/unrelated.png';p.write_text(json.dumps(r))
 with pytest.raises(ValueError):load_outcomes(tmp_path,'task',actor,h)
