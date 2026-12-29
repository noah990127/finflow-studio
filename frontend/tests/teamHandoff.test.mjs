import test from 'node:test'
import assert from 'node:assert/strict'
import { handoffAction, handoffDraft, handoffRefs, colleagueAction, handoffPassages, appendPassages, progressLine } from '../src/teamops/taskActionDraft.ts'
import { actionBody, newAction } from '../src/teamops/formSupport.ts'

const task={owner:'owner',reviewer:'reviewer',version:10,status:'BLOCKED',criteria:'确认明细一致',
  actions:['REQUEST_TRANSFER','ASSIGN','HANDOVER'],description:'个人文稿',lastNote:'私人消息'}
const history=[
  {version:1,action:'DRAFT',criteria:'草稿标准',note:'未确认草稿'},
  {version:2,action:'CONFIRM',criteria:task.criteria},
  {version:3,action:'PROGRESS',note:'前一任完成'},
  {version:4,action:'APPROVE_TRANSFER',note:'前一任交接'},
  {version:5,action:'PROGRESS',progress:55,note:'旧进度',nextStep:'计划作废'},
  {version:6,action:'PROGRESS',progress:60,note:'查完底稿 https://example.org?token=secret',nextStep:'汇总代码',
    attachment:{name:'内部材料'},evidenceUrl:'https://intranet'},
  {version:7,action:'BLOCK',reason:'缺少审批'},
  {version:8,action:'GUIDANCE',note:'已提交，密码=abc123'},
  {version:9,action:'GUIDANCE',note:'联系财务 admin@company.org'},
  {version:10,action:'REMIND',note:'私人约定'},
  {version:11,action:'PROGRESS',note:'来自未来'},
]
test('handoff takes only reviewed task facts, drops prior tenures and never infers a decision',()=>{
  const text=handoffDraft('REQUEST_TRANSFER',task,history)
  assert.match(text,/〔v2〕验收标准　确认明细一致/)
  assert.match(text,/〔v6〕已报进展 60%　查完底稿/)
  assert.match(text,/〔v6〕原定下一步　汇总代码/)
  assert.match(text,/〔v7〕待协调　缺少审批/)
  assert.match(text,/〔v9〕协调意见　联系财务/)
  assert.doesNotMatch(text,/前一任|旧进度|作废|草稿|内部材料|abc123|secret|http|@|个人|私人|未来/)
  assert.deepEqual(handoffRefs(text+'〔v1〕〔v10〕〔v99〕',history),[2,6,7,9])
  assert.equal(history[0].version,1)
  assert.match(handoffDraft('HANDOVER',task,history.slice(0,8)),/已略去敏感字段/)
})
test('removed text does not reappear on approval and later facts supplement the reviewed handoff',()=>{
  const transfer={...task,actions:['APPROVE_TRANSFER'],transferPending:true,version:12}
  const request={action:'REQUEST_TRANSFER',version:11,note:'确认仅转交本行'}
  const records=[...history.slice(0,-1),request]
  assert.equal(handoffDraft('APPROVE_TRANSFER',transfer,records),request.note)
  request.note=''
  assert.equal(handoffDraft('APPROVE_TRANSFER',transfer,records),'')
  request.note='确认仅转交本行'
  const next=handoffDraft('APPROVE_TRANSFER',{...transfer,status:'IN_PROGRESS'},[...records,{version:12,action:'RESUME'}])
  assert.match(next,/〔v11〕申请人交接　确认仅转交本行/)
  assert.match(next,/〔v12〕阻塞状态　已解除/)
  assert.doesNotMatch(next,/缺少审批|底稿|财务/)
})
test('only existing role actions open collaboration, final edits stay tied to the reviewed task version',()=>{
  assert.equal(colleagueAction(['PROGRESS']),undefined)
  assert.equal(colleagueAction(['REQUEST_TRANSFER']),'REQUEST_TRANSFER')
  assert.equal(colleagueAction(['REQUEST_TRANSFER','HANDOVER']),'HANDOVER')
  assert.equal(handoffDraft('APPROVE_TRANSFER',task,history),'')
  assert.equal(handoffAction('ASSIGN',{...task,owner:''}),false)
  assert.doesNotMatch(handoffDraft('ASSIGN',{...task,status:'IN_PROGRESS'},history),/缺少审批|财务/)
  assert.deepEqual(actionBody('REQUEST_TRANSFER',task,{...newAction(0),reason:'调整分工',note:'请复查',owner:'excluded'}),
    {action:'REQUEST_TRANSFER',confirmed:true,version:10,reason:'调整分工',note:'请复查'})
  assert.throws(()=>actionBody('REQUEST_TRANSFER',task,{...newAction(0),note:'只有摘要'}),/原因/)
})
test('long and multilingual excerpts are bounded without splitting Unicode characters',()=>{
  const text=handoffDraft('HANDOVER',{...task,criteria:'🗂'.repeat(1000)},history)
  assert.ok(text.length<=2000)
  assert.ok(text.isWellFormed())
  assert.match(text,/…/)
})

test('title, explicitly labelled work and conclusions remain distinct from acceptance',()=>{
  const t={...task,title:'研发进展汇报'}
  const draft=handoffDraft('HANDOVER',t,[...history,{version:10,action:'PROGRESS',progress:82,
    note:'复核中\n已做事项：分析 8 份样本\n结论：仍有 2 项待确认'}])
  assert.match(draft,/任务目标　研发进展汇报/)
  assert.match(draft,/〔v10〕已报进展 82%　复核中/)
  assert.match(draft,/〔v10〕已做事项（自报）　分析 8 份样本/)
  assert.match(draft,/〔v10〕结论（自报）　仍有 2 项待确认/)
  assert.doesNotMatch(draft,/已验收|个人文稿|私人消息/)
})

test('select explicit paragraphs from the authorized task and reject stale or duplicate references',()=>{
  const t={...task,id:'one',actions:['HANDOVER','PROGRESS']}
  const events=[...history,{version:10,action:'PROGRESS',note:'第一段仅内部\n核对 78%，下一步：不要自动带入\n电话 13812345678 /api/files/private/preview'}]
  const list=handoffPassages('HANDOVER',t,events,'reviewer')
  const selected=list.find(p=>p.version===10 && p.label.endsWith('第2段'))
  const text=appendPassages('请跟进',list,[selected.id],2000)
  assert.match(text,/请跟进\n〔v10〕已报进展 · 第2段　核对 78%/)
  assert.doesNotMatch(text,/第一段|电话|个人文稿|协作/)
  assert.deepEqual(progressLine(text,''),{note:text,nextStep:'',separate:false,percent:undefined})
  assert.doesNotMatch(JSON.stringify(list),/13812345678|\/api\/files|abc123|私人约定|内部材料|前一任完成|来自未来|计划作废/)
  for(const changed of [{id:'two'},{version:11},{actions:[]}]) {
    const next=handoffPassages('HANDOVER',{...t,...changed},events,'reviewer')
    assert.throws(()=>appendPassages('',next,[selected.id],2000))
  }
  assert.throws(()=>appendPassages(text,list,[selected.id],2000))
  assert.throws(()=>appendPassages('',list,[selected.id,selected.id],2000))
  assert.throws(()=>appendPassages('',list,[selected.id],10))
})

test('approval cannot rehydrate deleted passages and AI follow-up only sees the confirmed current handoff',()=>{
  const t={...task,id:'one',version:11,actions:['APPROVE_TRANSFER'],transferPending:true}
  const request={version:11,action:'REQUEST_TRANSFER',note:'只转交此段'}
  assert.equal(handoffDraft('APPROVE_TRANSFER',t,history.slice(0,-1)),'')
  assert.deepEqual(handoffPassages('APPROVE_TRANSFER',t,[...history.slice(0,-1),request],'manager').map(x=>x.quote),['只转交此段'])
  const current={...t,owner:'bob',status:'PENDING_CLAIM',version:12,actions:['CLAIM'],transferPending:false,risks:[]}
  const events=[...history,request,{version:12,action:'APPROVE_TRANSFER',note:'给新负责人\n请复核结论'}]
  assert.deepEqual(handoffPassages('AI_FOLLOW_UP',current,events,'owner'),[])
  assert.deepEqual(handoffPassages('AI_FOLLOW_UP',{...current,transferPending:true},events,'bob'),[])
  const list=handoffPassages('AI_FOLLOW_UP',current,events,'bob')
  assert.deepEqual(list.map(x=>x.quote),['给新负责人','请复核结论'])
  const text=appendPassages('请处理',list,[list[1].id],2000,true)
  assert.match(text,/仅供核对.*\n〔v12〕已确认交接 · 第2段　请复核结论/)
  assert.deepEqual(handoffRefs(text,events),[12])
  assert.doesNotMatch(text,/给新负责人|只转交此段|底稿|私人消息/)
})
