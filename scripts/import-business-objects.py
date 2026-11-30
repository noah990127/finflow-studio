#!/usr/bin/env python3
"""Add native business records and meeting history to an existing project, without changing its old resources."""
import argparse
import getpass
import hashlib
import importlib.util
import json
import os
from pathlib import Path
import urllib.parse

ROOT=Path(__file__).resolve().parents[1]
spec=importlib.util.spec_from_file_location('project_import',ROOT/'scripts/import-project-management.py')
module=importlib.util.module_from_spec(spec);spec.loader.exec_module(module)

def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--base-url',default='http://127.0.0.1:8080/api')
    parser.add_argument('--username',default=os.environ.get('FINFLOW_IMPORT_USERNAME','default'))
    parser.add_argument('--project-id',required=True)
    args=parser.parse_args()
    uri=urllib.parse.urlparse(args.base_url)
    if uri.username or uri.password or uri.query or uri.fragment or uri.scheme not in ('http','https') or not uri.hostname:raise ValueError('接口地址无效')
    if uri.scheme!='https' and uri.hostname not in ('127.0.0.1','localhost','::1'):raise ValueError('远程导入需要HTTPS')
    package=ROOT/'examples/project-management'
    manifest,_=module.validate_package(package)
    api=module.API(args.base_url)
    api.request('POST','/auth/login',{'username':args.username,'password':os.environ.get('FINFLOW_IMPORT_PASSWORD') or getpass.getpass('工作台登录密码：')})
    base='/projects/'+urllib.parse.quote(args.project_id,safe='')+'/business'
    def file(key):
        entry=next(f for f in manifest['files'] if f['key']==key)
        return package/entry['path']
    # Resolve from the manifest by exact package paths, never copy a source database or original IDs.
    meeting=next(package/x['path'] for x in manifest['files'] if x['path'].endswith('项目周会口述稿.txt'))
    body=meeting.read_text(encoding='utf-8')
    api.request('POST',base+'/collections',{'key':'project-weekly','title':'项目周会'})
    source=api.request('POST',base+'/collections/project-weekly/revisions',{'itemKey':'meeting-2026-11-26','revision':hashlib.sha256(body.encode()).hexdigest(),'title':'11月26日项目周会','content':body,'sourceUrl':'','happenedAt':'2026-11-26T09:00:00Z'})
    schema={'fields':[{'key':k,'label':label,'type':typ,'required':required} for k,label,typ,required in [
        ('title','任务','text',True),('project','项目','text',True),('owner','负责人','text',True),('status','状态','text',False),('start','计划开始','date',False),('end','计划截止','date',False),('progress','完成比例','number',False),('hours','下周计划工时','number',False)]],
        'views':[{'id':'table','title':'任务台账','type':'table'},{'id':'wbs','title':'项目WBS','type':'tasks','labelField':'title','groupField':'project'},{'id':'people','title':'人员分工','type':'tasks','labelField':'title','groupField':'owner'},{'id':'heatmap','title':'人员项目工时','type':'heatmap','labelField':'owner','groupField':'project','valueField':'hours'}]}
    api.request('POST',base+'/objects',{'key':'project-tasks','title':'项目任务台账','schema':schema})
    ledger=json.loads(file('output_ledger_data').read_text(encoding='utf-8'))['sheets']['任务台账']
    changes=[]
    for row in ledger:
        values={'title':row['任务名称'],'project':row['项目'],'owner':row['负责人'],'status':row.get('状态') or None,'hours':row['下周计划工时']}
        # This package stores completion as a fraction (0..1); the task renderer uses percent.
        for target,column in [('start','计划开始'),('end','计划截止'),('progress','完成比例')]:
            if row.get(column) is not None and row.get(column)!='':values[target]=row[column]*100 if target=='progress' else row[column]
        changes.append({'id':row['任务ID'],'values':values})
    fingerprint=hashlib.sha256(file('output_ledger_data').read_bytes()).hexdigest()
    api.request('POST',base+'/objects/project-tasks/commits',{'expectedVersion':0,'operationKey':'initial-'+fingerprint,'consumerKey':'weekly-review','changes':changes,'sourceRevisions':[source['id']]})
    current=api.request('GET',base+'/objects/project-tasks')
    print(f"业务资料已就绪：{len(current['rows'])}项任务，第{current['version']}版；会议历史、WBS、人员视图及原生热力图可查看。")

if __name__=='__main__':
    try:main()
    except (ValueError,RuntimeError,OSError) as e:raise SystemExit(f'导入停止：{e}')
