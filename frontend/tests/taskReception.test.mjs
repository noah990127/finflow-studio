import test from 'node:test'
import assert from 'node:assert/strict'
import { currentNote, reception } from '../src/teamops/taskReception.ts'

const event=(version,action,extra={})=>({
  version,action,actor:'lead',owner:'a',reason:'',note:'',...extra,
})
const own={owner:'a',reviewer:'lead',collaborators:['peer'],status:'IN_PROGRESS',
  version:20,actions:['PROGRESS','SUBMIT'],risks:[]}
const assigned=event(1,'ASSIGN',{fromStatus:'UNASSIGNED'})
const claim=event(2,'CLAIM',{actor:'a'})
const update=event(3,'PROGRESS',{actor:'a',progress:60,note:'旧报表',nextStep:'前任计划',evidenceUrl:'https://private/'})
const blocked=event(4,'BLOCK',{actor:'a',reason:'前任阻塞'})
const request=event(5,'REQUEST_TRANSFER',{actor:'a',reason:'轮岗交接',note:'已删除的申请人交接说明'})
const approved=event(6,'APPROVE_TRANSFER',{owner:'b',note:'按新口径重算'})
const transfer=[assigned,claim,update,blocked,request,approved]
const receiver={...own,owner:'b',status:'PENDING_CLAIM',actions:['CLAIM'],lastNote:'前任阻塞'}
const original=event(4,'SUBMIT',{actor:'a',attachment:{name:'原件'},note:'提交说明'})
const returned=event(5,'RETURN',{actor:'delegate',reason:'请补三月发票'})
const revision=[assigned,claim,update,original,returned]

test('a new owner gets the reviewed transfer and exact prior work links, never a previous live blocker or unapproved handoff',()=>{
  const view=reception(receiver,[...transfer].reverse(),'b')
  assert.equal(view.title,'接手要点')
  assert.match(view.next,/再认领/)
  assert.deepEqual(view.facts,[{version:5,actor:'a',label:'转派申请',reason:'轮岗交接'}])
  assert.deepEqual(view.sources,[{version:6,label:'批准转派'},{version:3,label:'交接前进展 60%'}])
  assert.doesNotMatch(JSON.stringify(view),/前任|旧报表|private|已删除/)
  assert.equal(currentNote(receiver,transfer,view),'')
  assert.match(reception({...receiver,actions:[]},transfer,'viewer').next,/待负责人/)
  assert.equal(transfer[0],assigned)
})

test('new tenure only, retire on fresh progress, ignore future events, unrelated approvals and withdrawn applications',()=>{
  const after=[...transfer,event(7,'CLAIM',{owner:'b'}),event(8,'PROGRESS',{owner:'b',actor:'b',note:'已重新核对'})]
  const current={...own,owner:'b',version:7,lastNote:'前任阻塞'}
  const now=reception(current,after,'b')
  assert.match(now.next,/接手/)
  assert.equal(currentNote(current,after,now),'')
  assert.equal(reception({...current,version:8},after,'b'),undefined)
  assert.equal(currentNote({...current,version:8,lastNote:'已重新核对'},after), '已重新核对')
  const missing=reception(receiver,[request,event(6,'WITHDRAW_TRANSFER'),{...approved,version:7}],'b')
  assert.deepEqual(missing.facts,[])
  assert.deepEqual(missing.sources,[{version:7,label:'批准转派'}])
  assert.equal(reception(own,[assigned,claim,update,approved],'a'),undefined)
})

test('feedback survives block, resume and extension and points to actual returned delivery, not a draft',()=>{
  const events=[...revision,event(6,'BLOCK'),event(7,'RESUME'),event(8,'EXTEND'),event(9,'APPROVE_EXTENSION'),
    event(10,'PROGRESS',{actor:'peer',note:'已补两张'}),event(11,'REVIEW',{reason:'旧草稿'})]
  const view=reception(own,events,'a')
  assert.equal(view.title,'返修要点')
  assert.match(view.next,/重新提交/)
  assert.deepEqual(view.sources.map(i=>i.version),[4,10])
  assert.deepEqual(view.facts,[{version:5,actor:'delegate',label:'退回意见',reason:'请补三月发票'}])
  assert.doesNotMatch(JSON.stringify(view),/原件|提交说明|旧草稿|前任计划/)
  assert.equal(currentNote({...own,lastNote:'请补三月发票'},events,view),'')
  assert.match(reception({...own,actions:['PROGRESS']},events,'peer').next,/协作人/)
  assert.match(reception({...own,status:'BLOCKED'},events,'a').next,/先解决阻塞/)
  assert.match(reception({...own,status:'EXTENSION_REQUESTED'},events,'a').next,/延期待审批/)
})

test('resubmission links both versions without implying approval, then exits on final decision',()=>{
  const events=[...revision,event(7,'SUBMIT',{actor:'a'})]
  const review={...own,status:'SUBMITTED',actions:['ACCEPT','RETURN']}
  const view=reception(review,events,'lead')
  assert.equal(view.title,'复验要点')
  assert.match(view.next,/核验本次交付/)
  assert.deepEqual(view.sources.map(s=>s.version),[4,7])
  assert.match(reception({...review,actions:[]},events,'a').next,/等待验收/)
  for(const status of ['ACCEPTED','CANCELLED','DRAFT','PENDING_CONFIRMATION'])
    assert.equal(reception({...own,status},events,'a'),undefined)
  const again=reception({...own,status:'RETURNED_FOR_REVISION'},[...events,event(8,'RETURN',{reason:'仍缺一张'})],'a')
  assert.deepEqual(again.sources.map(s=>s.version),[7])
  assert.equal(again.facts[0].reason,'仍缺一张')
})

test('ordinary work stays quiet, role changes, refusal, and pending approvals show the actual actor and blocker',()=>{
  assert.equal(reception(own,[assigned,claim,update],'a'),undefined)
  const reassigned={...own,owner:'b'}
  const changed=event(4,'ASSIGN',{owner:'b',reason:'调整排期'})
  assert.equal(reception(reassigned,[assigned,claim,update,changed],'b').facts[0].reason,'调整排期')
  const refused=event(5,'REJECT',{owner:'b',actor:'b',reason:'无法按时完成'})
  const rejected=reception({...reassigned,status:'REJECTED_CLAIM'},[changed,refused],'lead')
  assert.equal(rejected.facts[0].reason,'无法按时完成')
  const handover=event(7,'HANDOVER',{reason:'调整验收人'})
  assert.match(reception(own,[handover],'peer').next,/整项任务/)
  assert.match(reception({...own,transferPending:true},revision,'a').next,/批准前/)
})

test('an accepted extension is not an open request, and the same text can be reported again as a new progress note',()=>{
  const request=event(6,'EXTEND',{reason:'等待四月数据'})
  const decision=event(7,'APPROVE_EXTENSION')
  const events=[...revision,request,decision]
  const current={...own,lastNote:request.reason}
  assert.equal(currentNote(current,events),'')
  assert.equal(currentNote(current,[...events,event(8,'PROGRESS',{note:request.reason})]),request.reason)
  assert.equal(reception(current,[{...assigned,reason:'原始安排'}],'a'),undefined)
})
