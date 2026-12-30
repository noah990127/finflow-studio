import test from 'node:test'
import assert from 'node:assert/strict'
import { primaryQueue, mailPriority } from '../src/teamops/todayFocus.ts'
import { loadIntent, reviewLabel } from '../src/teamops/workload.ts'
import { pendingMethodLabel, sourceScope } from '../src/teamops/playbooks.ts'

test('today surfaces one deduplicated action total even when tasks need several interventions', () => {
  assert.equal(primaryQueue(), undefined)
  assert.equal(primaryQueue({ PRIORITY: 0, MY_REVIEW: 1 }), undefined)
  assert.deepEqual(primaryQueue({ PRIORITY: 3, MY_REVIEW: 3 }), {
    label: '等我验收 3', detail: '等我验收 3', filter:'PRIORITY',
  })
  const actions = primaryQueue({ PRIORITY: 2, NEEDS_HELP: 2, REASSIGN: 1, SUBMITTED: 9 })
  assert.equal(actions.label, '需要我处理 2')
  assert.equal(actions.detail, '等我协调 2、待分派或交接 1')
})

test('do not bury uncertain Outlook receipt behind a newer ordinary draft', () => {
  const data = ['REVIEW','FAILED','UNCERTAIN','UPDATED','REVIEW'].map((state, id) => ({state,id}))
  assert.deepEqual(mailPriority(data).map(row=>row.id),[2,1,3,0,4])
  assert.deepEqual(data.map(row=>row.id),[0,1,2,3,4])
  assert.deepEqual(mailPriority(),[])
})

test('method counts identify a partial page, and the weekly source list respects employee scope', () => {
  assert.equal(pendingMethodLabel({items:[], more:false}),'')
  const items=[{state:'PENDING'},{state:'PUBLISHED'},{state:'PENDING'}]
  assert.equal(pendingMethodLabel({items,more:true}),'方法待审核 2+')
  assert.equal(pendingMethodLabel({items,more:false}),'方法待审核 2')
  assert.deepEqual(sourceScope(true,[],'alex'),{filter:'ACCEPTED_THIS_WEEK',size:20,owner:'alex'})
  assert.deepEqual(sourceScope(false,['proj'],'alex'),{filter:'ACCEPTED',size:20})
})

test('the AI review shortcut targets only explicit managed read goals, never approval or private deliverables', () => {
  const d={projects:[{id:'p',name:'仓储改造'},{id:'x',name:'市场活动'}], units:[], members:[{username:'alice',displayName:'罗苹'}],managedProjects:['p']}
  const result=loadIntent('仓储改造有哪些 AI 参与待验收的工作？',d)
  assert.equal(result.order,'ai')
  assert.equal(result.filter,'AI_REVIEW')
  assert.equal(result.projectId,'p')
  assert.equal(loadIntent('AI 成员在做什么',d).filter,'AI')
  for (const q of ['AI 参与待验收的都通过','把 AI 成员待验收的任务退回','邮件通知 AI 成员待验收的任务','市场活动有哪些 AI 待验收','AI 成员待验收的罗苹任务','AI 成员需要我验收的任务','AI 参与待验收的个人草稿'])
    assert.equal(loadIntent(q,d),undefined,q)
  assert.equal(loadIntent('AI 参与待验收',d,{owner:'alice'}),undefined)
})

test('only server-granted review controls mark an AI assisted task actionable by me', () => {
  const submitted = {status:'SUBMITTED', reviewer:'alice', actions:['REMIND']}
  const person = user => ({alice:'罗苹'})[user]
  assert.equal(reviewLabel(submitted,person),'待 罗苹 验收')
  assert.equal(reviewLabel({...submitted,reviewer:''},person),'待确认验收人')
  assert.equal(reviewLabel({...submitted,actions:['ACCEPT']},person),'待我验收')
  assert.equal(reviewLabel({...submitted,actions:['ACCEPT'],delegatedReview:true},person),'可由我代验收')
  assert.equal(reviewLabel({...submitted,status:'ACCEPTED'},person),'')
})
