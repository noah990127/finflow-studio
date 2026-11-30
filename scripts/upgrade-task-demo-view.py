"""Upgrade the existing simulated meeting task demo to WBS, preserving grants and the Excel ledger."""
import importlib.util,json,uuid
from pathlib import Path
ROOT=Path(__file__).resolve().parents[1]
sp=importlib.util.spec_from_file_location('seed',ROOT/'scripts/seed-native-work-sharing.py');seed=importlib.util.module_from_spec(sp);sp.loader.exec_module(seed)
def main():
 path=ROOT/'.run/native-work-sharing-demo.json'
 if not path.exists():return
 demo=json.loads(path.read_text());flow=demo['flows']['tasks'];s=seed.client();state=seed.api(s,'GET','/work-shares/'+flow['shareId']);d=state['fixed']['definition'];implementation=d['implementation']
 if any(step['id']=='task_view' for step in implementation['steps']):print('Task demo already upgraded');return
 implementation['inputGuide']='描述要同步或调整的任务，也可以提供新的会议结论。例如：根据最新纪要更新任务，把负责人和截止时间未明确的事项保留下来。默认展示任务视图，Excel底稿可展开查看。'
 step=next(step for step in implementation['steps'] if step['id']=='result')
 step['code']='只依据ledger已写入后的任务表生成严格JSON：{"version":1,"type":"tasks","title":"项目任务跟踪","tasks":[{"id":"原id","title":"任务列","owner":"执行人列","status":"状态列","end":"截止日期YYYY-MM-DD，可省略"}]}。显示全部真实任务，不把系统owner列当负责人。未明确日期时省略end，未提供进度时省略progress，不能编造数据。不加Markdown围栏。'
 step['outputName']='任务视图数据.json'
 implementation['steps'].append({'id':'task_view','title':'任务管理视图','kind':'TOOL','code':json.dumps({'tool':'presentation.render','version':1,'arguments':{'document':{'$input':'data','as':'json'}}}),'outputName':'项目任务.view.json','inputs':[seed.inp('data',step='result')]})
 stage=implementation['businessStages'][0];stage['stepIds'].append('task_view')
 for o in stage['outcomes']:
  if o['stepId']=='result':o['role']='INTERNAL'
 stage['outcomes'].append({'stepId':'task_view','role':'PRIMARY'})
 implementation['results']=[r for r in implementation['results'] if r['stepId']!='result']+[{'stepId':'task_view','title':'任务管理视图','scope':'PER_RUN'}]
 base=f"/projects/{demo['projectId']}/works/{flow['sessionId']}"
 new=seed.api(s,'PUT',base+'/implementation',json={'implementation':implementation,'expected_version':d['version']})
 seed.api(s,'PUT',base+'/share',json={'definitionId':new['id'],'inputResourceId':flow['inputId'],'grants':state['grants']})
 run=seed.api(s,'POST',base+'/implementation/runs',json={'definitionId':new['id'],'requestId':str(uuid.uuid4())})
 flow['definitionId']=new['id'];flow['runId']=run['id'];path.write_text(json.dumps(demo,ensure_ascii=False,indent=2));print('Existing task demo upgraded; execution:',run['id'])
if __name__=='__main__':main()
