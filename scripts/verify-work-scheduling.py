"""Live scheduling acceptance using isolated synthetic CSV data and real fixed SQL.
No clock manipulation, mock execution, network browsing, or external writes.
"""
import csv
import io
import json
import os
import time
import uuid
from datetime import datetime, timedelta, timezone
from pathlib import Path
import requests

ROOT = Path(__file__).resolve().parents[1]
BASE = os.getenv('FINFLOW_TEST_BASE', 'http://127.0.0.1:8080') + '/api'
s = requests.Session()
s.trust_env = False


def api(method, path, **kwargs):
    r = s.request(method, BASE + path, timeout=30, **kwargs)
    if not r.ok:
        raise RuntimeError(f'{method} {path}: HTTP {r.status_code}: {r.text[:400]}')
    return r.json() if r.content else None


def until(fn, timeout=150):
    end = time.monotonic()+timeout
    while time.monotonic() < end:
        value = fn()
        if value:
            return value
        time.sleep(1)
    raise TimeoutError('等待真实执行超时')


def main(*, endpoint=None, account=None, report_path=None, switch_node=None):
    global BASE
    if endpoint:
        BASE = endpoint + "/api"
    username, password = account or (os.getenv('FINFLOW_TEST_USERNAME', 'test1'), os.getenv('FINFLOW_TEST_PASSWORD'))
    if not password:
        password = dict(line.split('=', 1) for line in (ROOT/'.finflow-test-accounts').read_text().splitlines() if line and not line.startswith('#'))[username]
    api('POST', '/auth/login', json={'username':username,'password':password})
    project = api('POST','/projects',json={'name':'自动调度验收 '+datetime.now().strftime('%H:%M:%S'),'description':'隔离合成数据；实际定时触发、SQL汇总与版本验证'})['id']
    session = api('POST',f'/projects/{project}/assistant/sessions',json={'title':'定时汇总订单'})['id']
    path = f'/projects/{project}/works/{session}/implementation'
    sch = f'/projects/{project}/business/automations'
    report = {'projectId':project,'sessionId':session,'syntheticData':True,'status':'running'}
    report_path = report_path or ROOT/'.run/work-scheduling-acceptance.json'
    report_path.parent.mkdir(parents=True, exist_ok=True)
    def save(): report_path.write_text(json.dumps(report,ensure_ascii=False,indent=2))
    save()
    binding = None
    def upload(amount, resource=None):
        return api('POST',f'/projects/{project}/files',params={'resourceId':resource} if resource else {},files={'file':('orders.csv',f'id,amount\na,{amount}\nb,20\n'.encode(),'text/csv')})
    def state(): return api('GET',path)
    def status(): return api('GET',sch+'/work/'+session)
    def run_done(run_id):
        run = next((r for r in state()['runs'] if r['id']==run_id),None)
        if run and run['status'] in ('FAILED','CANCELLED'):
            raise RuntimeError('真实执行失败: '+str(run.get('error')))
        return run if run and run['status']=='SUCCEEDED' else None
    def total(run):
        output=run['stages'][-1]['output']
        r=s.get(BASE+f"/files/{output['resourceId']}/download",params={'version':output['version']},timeout=15);r.raise_for_status()
        return float(next(csv.DictReader(io.StringIO(r.content.decode('utf-8-sig'))))['total'])
    def fire_done(after_ids):
        f=next((x for x in status()['history'] if x['id'] not in after_ids),None)
        if f and f['status'] not in ('DISPATCHING','QUEUED','RUNNING','RETRYING','WAITING','SUCCEEDED'):
            raise RuntimeError('调度执行异常: '+str(f))
        return f if f and f['status']=='SUCCEEDED' else None
    try:
        src=upload(10)['id']
        definition=api('PUT',path,json={'expected_version':0,'implementation':{'title':'定时汇总订单','steps':[{'id':'aggregate','title':'计算合计','kind':'SQL','code':'select sum(amount) as total from source','outputName':'订单合计.csv','inputs':[{'alias':'source','resourceId':src}]}],'checks':[{'stepId':'aggregate','type':'NON_EMPTY'}]}})
        d=definition['id'];report['definitionId']=d;save()
        first=api('POST',path+'/runs',json={'definitionId':d,'requestId':str(uuid.uuid4())})
        first=until(lambda:run_done(first['id'])); assert total(first)==30 and state()['definition']['verified']
        report.update(manualRunId=first['id'],initialTotal=30);save()
        upload(80,src)
        def configure(kind,delay):
            return api('POST',sch,json={'sessionId':session,'definitionId':d,'title':'定时汇总订单','intervalMinutes':1,'enabled':True,'scheduleType':kind,'timezone':'Asia/Shanghai','firstAt':(datetime.now(timezone.utc)+timedelta(seconds=delay)).isoformat()})
        binding=configure('ONCE',20);report['bindingId']=binding['id'];save()
        if switch_node:
            BASE = switch_node('ONCE') + "/api"
        assert not status()['history'], '配置时不应立即执行'
        f=until(lambda:fire_done(set())); run=until(lambda:run_done(f['runId'])); assert total(run)==100 and run['definitionId']==d
        assert not status()['binding']['enabled'];report.update(onceFire=f,onceTotal=100);save()
        upload(180,src)
        binding=configure('INTERVAL',10)
        if switch_node:
            BASE = switch_node('INTERVAL') + "/api"
        f2=until(lambda:fire_done({f['id']})); run2=until(lambda:run_done(f2['runId'])); assert total(run2)==200 and run2['definitionId']==d
        api('POST',sch+'/'+binding['id']+'/pause'); assert not status()['binding']['enabled']
        assert len(status()['history'])==2 and len(state()['runs'])==3
        assert state()['definition']['hash']==definition['hash']
        report.update(intervalFire=f2,intervalTotal=200,status='passed',historyCount=2);save()
        print('真实定时验收通过：原始汇总30，单次自动汇总100，周期自动汇总200；执行历史2条，调度已暂停。')
    finally:
        if binding and status()['binding']['enabled']:
            api('POST',sch+'/'+binding['id']+'/pause')

if __name__=='__main__':
    main()
