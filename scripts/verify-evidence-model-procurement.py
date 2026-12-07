"""Platform acceptance for evidence-backed deterministic document views.
Uses a new test project and the provided procurement PDF. No browser or email.
"""
import argparse,json,os,time,uuid,re,hashlib
from pathlib import Path
import requests
ROOT=Path(__file__).resolve().parents[1]
NAMES={"采购业务流程图.md","采购业务缺口报告.md","采购业务梳理报告.md"}
ACTIVE={'RUNNING','QUEUED','WAITING_CONFIRMATION','CANCEL_REQUESTED'}

def main():
    parser=argparse.ArgumentParser(description=__doc__);parser.add_argument('--source',type=Path,required=True);parser.add_argument('--resume',action='store_true');parser.add_argument('--continue-generation',action='store_true',help='Resume a failed isolated generation; never dispatch browser or email');parser.add_argument('--resume-replay',action='store_true',help='Resume only the failed fixed run from its durable quality checkpoint');parser.add_argument('--timeout',type=int,default=900);parser.add_argument('--base-url',default='http://127.0.0.1:8080');args=parser.parse_args()
    account=os.getenv('FINFLOW_TEST_USERNAME','test1');password=os.getenv('FINFLOW_TEST_PASSWORD') or dict(l.split('=',1) for l in (ROOT/'.finflow-test-accounts').read_text().splitlines() if '=' in l and not l.startswith('#'))[account]
    http=requests.Session();http.trust_env=False
    def api(method,path,**kw):
        r=http.request(method,args.base_url+'/api'+path,timeout=120,**kw);r.raise_for_status();return r.json()
    def download(ref):
        r=http.get(args.base_url+f'/api/files/{ref["resourceId"]}/download',params={'version':ref['version']},timeout=120);r.raise_for_status();return r.content
    api('POST','/auth/login',json={'username':account,'password':password})
    path=ROOT/'.run/evidence-model-procurement-acceptance.json'
    if args.resume or args.continue_generation or args.resume_replay:report=json.loads(path.read_text())
    else:
        project=api('POST','/projects',json={'name':'采购共享模型验收 '+time.strftime('%m%d-%H%M%S'),'description':'结构化证据模型及三份确定性Markdown；无外部交付'})['id'];chat=api('POST',f'/projects/{project}/assistant/sessions',json={'title':'采购业务知识建模'})['id'];source=api('POST',f'/projects/{project}/files',files={'file':('采购发文.pdf',args.source.read_bytes(),'application/pdf')})
        goal='根据当前项目采购发文.pdf完成业务知识建模，识别对象、角色职责、业务规则、状态、数据关系及流程分支；输出采购业务流程图.md、采购业务缺口报告.md、采购业务梳理报告.md。所有结论须有原文依据，未明确标待确认。加载business-knowledge-modeling；用技术优先统一规划一个document.generate_bundle组件，三个output_specs分别显式声明view FLOW、GAPS、REPORT，先验收唯一共享模型再确定性生成三份成果并保存可复用工作流。仅本地业务建模验收，不启动浏览器，不发送邮件。'
        report={'projectId':project,'sessionId':chat,'sourceId':source['id'],'requestId':str(uuid.uuid4()),'status':'running','externalActions':False};path.write_text(json.dumps(report,ensure_ascii=False,indent=2))
        response=api('POST',f'/assistant/sessions/{chat}/messages',json={'projectId':project,'text':goal,'page':'project-home','executionMode':'AUTO','requestId':report['requestId']});report['runId']=response['run']['id'];path.write_text(json.dumps(report,ensure_ascii=False,indent=2));print('NEW PROJECT',project,'RUN',report['runId'],flush=True)
    project=report['projectId'];chat=report['sessionId'];route=f'/projects/{project}/works/{chat}/implementation';deadline=time.monotonic()+args.timeout
    def save():path.write_text(json.dumps(report,ensure_ascii=False,indent=2))
    if args.continue_generation:
        assert report['externalActions'] is False and not api('GET',f'/browser/agent-tasks?sessionId={chat}')
        previous=api('GET',f'/assistant/runs/{report["runId"]}');assert previous['status']=='FAILED' and not report.get('replayRunId')
        report.setdefault('previousRuns',[]).append({'runId':report['runId'],'status':previous['status'],'reason':report.get('reason')});report['requestId']=str(uuid.uuid4());report['status']='running';save()
        response=api('POST',f'/assistant/sessions/{chat}/messages',json={'projectId':project,'text':'继续执行','page':'project-home','executionMode':'AUTO','requestId':report['requestId']});report['runId']=response['run']['id'];save();print('CONTINUE',report['runId'],flush=True)
    def verify_outputs(refs,model):
        assert len(refs)==3
        artifacts=[];facts={f['id'] for f in model['facts']};unknown={r['id'] for r in model['relationships'] if r['status']=='UNKNOWN'}
        for ref in refs:
            r=api('GET',f'/files/{ref["resourceId"]}');name=r['name'];raw=download(ref);text=raw.decode();assert all(re.search(r'\b'+re.escape(i)+r'\b',text) for i in facts),name
            if name.endswith('流程图.md'):
                graph=text.split('```mermaid',1)[1].split('```',1)[0];assert not any(re.search(r'\b'+re.escape(i)+r'\b',graph) for i in unknown);assert len(re.findall(r'-->',graph))==sum(r['kind']=='FLOW' and r['status']=='EXPLICIT' for r in model['relationships'])
            artifacts.append({'name':name,'version':ref['version'],'bytes':len(raw),'sha256':hashlib.sha256(raw).hexdigest()})
        assert {x['name'] for x in artifacts}==NAMES;return artifacts
    try:
        if not report.get('firstStatus')=='passed':
            while time.monotonic()<deadline:
                run=api('GET',f'/assistant/runs/{report["runId"]}');report['agentStatus']=run['status'];save()
                if run['status']=='WAITING_CONFIRMATION':raise RuntimeError('unexpected confirmation; no external operations allowed')
                if run['status'] not in ACTIVE:assert run['status']=='SUCCEEDED',run['resultSummary'];break
                time.sleep(3)
            else:raise TimeoutError('original request still running; do not duplicate')
            state=api('GET',route);definition=state['definition'];assert definition,'missing fixed workflow';assert [s['kind'] for s in definition['implementation']['steps']]==['PROMPT','QUALITY','TOOL','TOOL','TOOL'];assert all(json.loads(s['code'])['tool']=='document.model_view' for s in definition['implementation']['steps'][2:])
            report.update(definitionId=definition['id'],definitionHash=definition['hash']);save()
            work=next(w for w in api('GET',f'/projects/{project}/works') if w['sessionId']==chat);assert work['status']=='SUCCEEDED';refs=work['stages'][0]['outputs'];refs=[r for r in refs if r.get('role') in (None,'PRIMARY')]
            files=api('GET',f'/projects/{project}/files');base=next(f for f in files if f['name']=='共享分析底稿.json');model=json.loads(download({'resourceId':base['id'],'version':base['currentVersion']}));assert model['schema']=='evidence-model-v1';report['firstArtifacts']=verify_outputs(refs,model);report['firstModel']={'facts':len(model['facts']),'nodes':len(model['nodes']),'relations':len(model['relationships']),'gaps':len(model['uncertainties'])};report['firstStatus']='passed';save();print('FIRST PASS',report['firstModel'],flush=True)
        else:
            state=api('GET',route);definition=state['definition'];assert definition['hash']==report['definitionHash']
        if args.resume_replay:
            assert report['externalActions'] is False and not api('GET',f'/browser/agent-tasks?sessionId={chat}')
            prior=next(r for r in state['runs'] if r['id']==report['replayRunId']);assert prior['status']=='FAILED' and prior['canResume']
            priorModel=prior['stages'][0]['output']['resourceId'];report.setdefault('previousReplayRuns',[]).append({'id':prior['id'],'error':prior['error'],'modelResourceId':priorModel});report['replayRequestId']=str(uuid.uuid4());save()
            replay=api('POST',route+'/runs/'+prior['id']+'/resume',json={'requestId':report['replayRequestId']});report['replayRunId']=replay['id'];report['status']='running';save();print('RESUME REPLAY',replay['id'],flush=True)
        if not report.get('replayRequestId'):report['replayRequestId']=str(uuid.uuid4());save()
        if not report.get('replayRunId'):
            replay=api('POST',route+'/runs',json={'definitionId':definition['id'],'requestId':report['replayRequestId']});report['replayRunId']=replay['id'];save();print('REPLAY',replay['id'],flush=True)
        while time.monotonic()<deadline:
            state=api('GET',route);assert state['definition']['hash']==report['definitionHash'];replay=next(r for r in state['runs'] if r['id']==report['replayRunId']);report['replayStatus']=replay['status'];save()
            if replay['status'] in ('FAILED','CANCELED','WAITING_INPUT'):raise RuntimeError(replay.get('error') or replay['status'])
            if replay['status']=='SUCCEEDED':break
            time.sleep(3)
        else:raise TimeoutError('replay still running; do not duplicate')
        assert state['definition']['verified'];
        if report.get('previousReplayRuns'):
            assert replay['stages'][0]['output']['resourceId']==report['previousReplayRuns'][-1]['modelResourceId'];report['replayResumedSameModel']=True
        model=json.loads(download(replay['stages'][0]['output']));refs=[s['output'] for s in replay['stages'][2:]];report['replayArtifacts']=verify_outputs(refs,model);report['replayQuality']=replay['quality']['status'];report['verified']=True;assert not api('GET',f'/browser/agent-tasks?sessionId={chat}');report['status']='passed';report.pop('reason',None);save();print('REPLAY PASS',flush=True)
    except BaseException as e:report['status']='failed';report['reason']=str(e)[:500];save();raise
if __name__=='__main__':main()
