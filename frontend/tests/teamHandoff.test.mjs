import test from 'node:test'
import assert from 'node:assert/strict'
import { handoffAction, handoffDraft, handoffRefs, colleagueAction } from '../src/teamops/taskActionDraft.ts'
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
