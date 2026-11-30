#!/usr/bin/env python3
"""Organize the packaged meeting project using declared step identities; never rename/delete files."""
import argparse,getpass,hashlib,importlib.util,json,os
from pathlib import Path
ROOT=Path(__file__).resolve().parents[1]
spec=importlib.util.spec_from_file_location('project_import',ROOT/'scripts/import-project-management.py')
module=importlib.util.module_from_spec(spec);spec.loader.exec_module(module)
def main():
 p=argparse.ArgumentParser(description=__doc__);p.add_argument('--project-id',required=True);p.add_argument('--base-url',default='http://127.0.0.1:8080/api');p.add_argument('--username',default=os.environ.get('FINFLOW_IMPORT_USERNAME','default'));a=p.parse_args()
 from urllib.parse import urlparse
 u=urlparse(a.base_url)
 if u.scheme not in ('http','https') or not u.hostname or u.username or u.password or u.query or u.fragment or (u.scheme!='https' and u.hostname not in ('127.0.0.1','localhost','::1')):raise ValueError('远程接入需要无凭据的HTTPS地址')
 api=module.API(a.base_url);api.request('POST','/auth/login',{'username':a.username,'password':os.environ.get('FINFLOW_IMPORT_PASSWORD') or getpass.getpass('工作台登录密码：')})
 base=f'/projects/{a.project_id}';works=api.request('GET',base+'/works');matching=[]
 for w in works:
  state=api.request('GET',base+f"/works/{w['sessionId']}/implementation")
  definition=state.get('definition')
  if definition and {'ledger_data','ledger_view','project_view','people_view','ppt','risk_view','load_view'}.issubset({s['id'] for s in definition['implementation']['steps']}):matching.append((w,state))
 if len(matching)!=1:raise ValueError('不能唯一识别周会工序，停止自动整理')
 work,state=matching[0];steps={s['id']:s for s in state['definition']['implementation']['steps']}
 def depends(step,target,seen=None):
  seen=set() if seen is None else seen
  if step in seen:return False
  seen.add(step)
  return step==target or any(depends(i['stepId'],target,seen) for i in steps.get(step,{}).get('inputs',[]) if i.get('stepId'))
 if not all(depends(s,'ledger_data') for s in ('ledger_view','project_view','people_view','heatmap_view','load_view')):raise ValueError('视图来源关系已变化，停止自动归组')
 existing=api.request('GET',base+'/business/catalog');rules=existing['rules']
 # Categories belong to this packaged scenario, not to the platform.
 categories=list(existing.get('categories',[]))
 for key,title in [('LEDGER','业务台账'),('ANALYSIS','分析看板'),('REPORT','汇报成果'),('SOURCE','原始资料')]:
  if not any(c['id']==key for c in categories):categories.append({'id':key,'title':title})
 categories=[c for c in categories if c['id']!='UNFILED']+[{'id':'UNFILED','title':'未分类'}]
 settings={
 'ledger_view':('object:project-tasks','项目任务台账','LEDGER','任务表',False),
 'project_view':('object:project-tasks','项目任务台账','LEDGER','WBS',False),
 'people_view':('object:project-tasks','项目任务台账','LEDGER','人员分工',False),
 'heatmap_view':('people-load','人员负荷','ANALYSIS','当前负荷',False),
 'load_view':('people-load','人员负荷','ANALYSIS','会前会后对比',False),
 'risk_view':('project-risk','项目风险','ANALYSIS','风险与调整建议',False),
 'changes_view':('weekly-changes','周会待确认事项','LEDGER','变更与待确认',False),
 'ppt':('weekly-report','项目周报','REPORT','汇报演示',False),
 'ledger_data':('ledger-data','台账处理数据','LEDGER','处理数据',True)}
 rules=[r for r in rules if not (r.get('sessionId')==work['sessionId'] and r.get('stepId') in settings)]
 for step,(key,title,category,view,hidden) in settings.items():
  if step in steps:rules.append(dict(sessionId=work['sessionId'],stepId=step,groupKey=key,title=title,category=category,viewLabel=view,hidden=hidden))
 # Only explicit generator template/structured input IDs are hidden; raw uploaded materials stay available.
 technical=set()
 for step in steps.values():
  for i in step['inputs']:
   if i.get('resourceId') and i['alias'] in ('template','source'):technical.add(i['resourceId'])
 resources=api.request('GET',base+'/workspace')['resources'];known={r['id'] for r in resources}
 for rid in sorted(technical&known):
  rules=[r for r in rules if r.get('resourceId')!=rid]
  rules.append(dict(resourceId=rid,groupKey='technical-'+rid,title='工序数据与模板',category='SOURCE',viewLabel='原始文件',hidden=True))
 # These packaged originals are explicitly assigned; ambiguous matches are left untouched.
 originals={
  '项目周会口述稿.txt':('collection:project-weekly','项目周会','SOURCE','导入口述稿'),
  '项目任务台账_会议前.xlsx':('ledger-originals','任务台账原件','SOURCE','会前台账'),
  '项目任务台账_会后.xlsx':('ledger-originals','任务台账原件','SOURCE','会后台账'),
  '项目管理说明.txt':('project-guide','项目说明','SOURCE','项目说明'),
  '使用说明.txt':('usage-guide','平台使用说明','SOURCE','平台使用说明')}
 for name,(key,title,category,view) in originals.items():
  matches=[r for r in resources if r['name']==name]
  if len(matches)!=1:continue
  rid=matches[0]['id'];rules=[r for r in rules if r.get('resourceId')!=rid]
  rules.append(dict(resourceId=rid,groupKey=key,title=title,category=category,viewLabel=view,hidden=False))
 if rules!=existing['rules'] or categories!=existing.get('categories'):api.request('PUT',base+'/business/catalog',{'expectedVersion':existing['version'],'rules':rules,'categories':categories})
 print('资料整理已保存：任务视图、人员负荷、风险、周报按业务身份归组；原文件保留。')
if __name__=='__main__':
 try:main()
 except (ValueError,RuntimeError,OSError) as e:raise SystemExit(f'整理停止：{e}')
