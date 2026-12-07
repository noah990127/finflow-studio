"""Durable compilation state built from receipts during the original execution.

Drafts are not published workflows. A completed business receipt is mandatory
before promotion. In-flight writes remain uncertain after an interruption.
"""
import contextvars
import copy
import json
import time
from pathlib import Path
from .finalization_jobs import persist
from .procedure import digest, bind_procedure
from .attachments import goal_dict
from .finalization import evidence, assemble, FinalFlow, FinalStep, DATA_TOOLS, PAGE_TOOLS

active_draft = contextvars.ContextVar('browser_live_draft', default=None)


class LiveDraft:
    def __init__(self, path: Path, owner: str, goal, history_path: Path):
        self.path, self.owner, self.goal, self.history_path = path, owner, goal, history_path
        self.state = {'version':1,'owner':owner,'state':'BUILDING','completedSteps':0,
                      'dispatches':[],'goal':goal_dict(goal),'goalHash':digest(goal_dict(goal)),'excluded':[],'validation':{'static':'pending','sourceExecution':'in_progress'},'issue':''}
        self.save()

    def save(self):
        self.state['updatedAt'] = time.time()
        persist(self.path,self.state)

    def dispatch(self, action):
        name,args=next(iter(action.items()))
        write=name=='workflow_attach' or name in {'workflow_click','workflow_keys'} and args.get('effect')=='write'
        index=len(self.state['dispatches'])
        self.state['dispatches'].append({'id':index+1,'tool':name,'effect':'write' if write else 'read',
                                         'argumentHash':digest(action),'state':'DISPATCHING'})
        self.save()
        return index

    def receipt(self, index, result):
        entry=self.state['dispatches'][index]
        meta=result.metadata or {}
        entry['state']=('REJECTED' if meta.get('preflightRejected') or (meta.get('submissionOutcome',{}).get('state')=='rejected' and meta.get('submissionOutcome',{}).get('verified') is True) else
                        'UNCERTAIN' if result.error and entry['effect']=='write' else
                        'FAILED' if result.error else 'SUCCEEDED')
        self.save()

    def plan(self, records, writes):
        # UI inspection calls and login handoffs do not belong to the fixed path.
        # Other page transitions are retained in their observed order.
        entries=[]
        for source,record in records.items():
            if record['failed'] or source in self.state['excluded']:
                continue
            name,args=record['tool'],record['args']
            if name in {'workflow_outputs','workflow_draft_status','workflow_draft_discard','workflow_compare_prior_attachments','find_elements','find_text','search_page','dropdown_options','screenshot'}:
                continue
            if name=='request_human' and args.get('kind')=='LOGIN':
                continue
            if name not in DATA_TOOLS | PAGE_TOOLS:
                raise ValueError('实时草稿需整理未适配动作：'+name)
            entries.append(FinalStep(source=source,tool=name,arguments_json=json.dumps(args,ensure_ascii=False)))
        if not entries:
            raise ValueError('等待有效步骤')
        # Discard only aliases with no actual reference AND an identical
        # retained declared value. Audit history remains unchanged.
        referenced=set()
        for item in entries:
            args=json.loads(item.arguments_json)
            if 'binding_json' in args:referenced.add(json.loads(args['binding_json'])['source'])
            if 'bindings_json' in args:referenced.update(ref['source'] for ref in json.loads(args['bindings_json']).values())
        active_values={json.loads(item.arguments_json)['value'] for item in entries if item.tool=='workflow_input' and json.loads(item.arguments_json)['name'] in referenced}
        entries=[item for item in entries if not (item.tool=='workflow_input' and json.loads(item.arguments_json)['name'] not in referenced and json.loads(item.arguments_json)['value'] in active_values)]

        # Discard superseded, unused pure intermediate values only when a
        # concrete artifact exists. Page reads and all external steps stay.
        if not writes and any(item.tool=='workflow_artifact' for item in entries):
            needed=set()
            kept=[]
            for item in reversed(entries):
                args=json.loads(item.arguments_json)
                if item.tool in {'workflow_render','workflow_transform','workflow_calculate'} and args.get('name') not in needed:
                    continue
                kept.append(item)
                if 'binding_json' in args:
                    ref=json.loads(args['binding_json']);needed.add(ref['source'])
                if 'bindings_json' in args:
                    needed.update(ref['source'] for ref in json.loads(args['bindings_json']).values())
            entries=list(reversed(kept))
        return FinalFlow(summary='实时构建的有效工序，保留成功操作和数据依赖。',steps=entries)

    def observe(self,history):
        # The full SDK history is durable before a draft references its hash.
        persist(self.history_path,history)
        self.state.update(completedSteps=len(history.get('history',[])),sourceHistoryHash=digest(history),state='BUILDING',issue='')
        self.state.pop('candidate',None)
        self.state.pop('bundle',None)
        try:
            records,writes=evidence(history,require_success=False)
            self.state['observedSteps']=[{'source':key,'tool':record['tool'],'failed':record['failed']} for key,record in records.items()]
            markers=[r['args']['stage_id'] for r in records.values() if r['tool']=='workflow_stage' and not r['failed']]
            self.state['activeStageId']=markers[-1] if markers else ''
            plan=self.plan(records,writes)
            self.state['candidate'] = plan.model_dump()
            # The original explicit policy is preserved by assemble. An AUTO
            # task may build a static draft but must still prove the business
            # outcome before publication; mode alone is not a missing receipt.
            bundle=assemble(plan,records,writes,history,self.goal,source_succeeded=False)
            self.state.update(state='VALIDATED_DRAFT',bundle=bundle,validation=bundle['validation'])
        except (ValueError,KeyError,TypeError) as error:
            self.state.update(state='BUILDING',issue=str(error)[:1200],validation={'static':'pending','sourceExecution':'in_progress'})
        self.save()
        return self.summary()

    def summary(self):
        return {**{k:self.state[k] for k in ('state','completedSteps','issue','validation')},'activeStageId':self.state.get('activeStageId','')}

    def inspect(self):
        candidate=self.state.get('candidate',{})
        return {**self.summary(),'steps':self.state.get('observedSteps',[]),'effectiveSteps':[{k:s[k] for k in ('source','tool')} for s in candidate.get('steps',[])],
                'excluded':self.state['excluded']}

    def discard(self, sources):
        """Remove obsolete read-only exploration after a replacement exists.

        Never remove input definitions, confirmations, artifacts or writes. The
        original execution record remains intact and the final candidate is
        still checked against every successful external operation.
        """
        if not self.history_path.exists():
            raise ValueError('尚无可调整的历史步骤')
        history=json.loads(self.history_path.read_text())
        records,writes=evidence(history,require_success=False)
        if not sources or len(sources)>20 or len(set(sources))!=len(sources):
            raise ValueError('一次最多调整20个明确的旧步骤')
        for source in sources:
            record=records.get(source)
            if not record or record['failed'] or source in writes or record['tool'] in {'workflow_input','workflow_review','workflow_artifact','request_human','workflow_stage','workflow_attach','workflow_verify_attachments'}:
                raise ValueError('不能丢弃未知步骤、用户输入、产物、确认或提交：'+source)
        old=list(self.state['excluded'])
        self.state['excluded']=sorted(set(old+sources))
        summary=self.observe(history)
        if summary['state'] != 'VALIDATED_DRAFT':
            issue=summary['issue']
            self.state['excluded']=old
            self.observe(history)
            raise ValueError('调整会破坏当前工序依赖：'+issue)
        return self.inspect()

    def seal(self,history):
        # Reuse the draft that was validated during execution, without another
        # model or browser invocation. Require a real terminal success receipt.
        _,writes=evidence(history)
        if any(d['effect']=='write' and d['state'] in {'DISPATCHING','UNCERTAIN'} for d in self.state['dispatches']):
            raise ValueError('存在未确认的对外操作凭据，不能自动发布')
        if writes and self.state.get('businessVerification')!='independent_verifier_passed':
            raise ValueError('对外操作缺少独立业务结果核验，不能发布')
        if self.state.get('sourceHistoryHash')!=digest(history):
            self.observe(history)
        if self.state.get('state')!='VALIDATED_DRAFT' or not self.state.get('bundle'):
            self.state['state']='SOURCE_COMPLETE'
            self.save()
            raise ValueError(self.state.get('issue') or '实时草稿尚未通过校验')
        bundle=copy.deepcopy(self.state['bundle'])
        bundle['validation']['sourceExecution']='succeeded'
        bundle['validation']['businessOutcome']=self.state.get('businessVerification','source_reported_complete')
        bundle['provenance'].update(method='live_compiled',finalizationAttempts=0)
        bundle['hash']=digest({k:v for k,v in bundle.items() if k not in {'hash','parameters'}})
        bind_procedure(bundle,bundle['parameters'])
        self.state.update(state='SEALED',bundle=bundle,validation=bundle['validation'])
        self.save()
        return bundle
