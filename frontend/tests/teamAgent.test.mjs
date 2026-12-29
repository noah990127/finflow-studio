import test from 'node:test'
import assert from 'node:assert/strict'
import { contextOf, directQuestion, askAgent, workGoal, personalRoute, checkedProposals } from '../src/teamops/teamAgent.ts'
import { takePersonalDraft, offerPersonalDraft } from '../src/teamops/agentHandoff.ts'

test('private connectors and direct requests stay out of the model path', () => {
  for (const q of ['明天有哪些会议','我有哪些 We Task 项目','今天有哪些例会','我的周报']) assert.ok(directQuestion(q),q)
  for (const q of ['从目标和任务分析风险并建议下一步','把上一条改成邮件','写一个项目计划','梳理本周会议，给出安排建议']) assert.equal(directQuestion(q),false,q)
})
test('recent dialogue contains no raw evidence, task IDs, tool results or credentials from connectors', () => {
  const history = contextOf(Array.from({length: 8}, (_,i) => ({question:String(i),text:'答'.repeat(1200),evidence:[{id:'private'}]})))
  assert.equal(history.length,4)
  assert.deepEqual(history[0],{question:'4',answer:'答'.repeat(1000)})
})
test('the handoff is one-use, actor-bound and puts no question in the location', () => {
  globalThis.location = {hash:'#/team'}
  try {
    offerPersonalDraft('alice','写提纲')
    assert.equal(location.hash,'/')
    assert.equal(takePersonalDraft('bob'),'')
    assert.equal(takePersonalDraft('alice'),'')
    offerPersonalDraft('alice','写提纲')
    assert.equal(takePersonalDraft('alice'),'写提纲')
    assert.equal(takePersonalDraft('alice'),'')
  } finally { delete globalThis.location }
})
test('stream tolerates split UTF-8 and never renders an incomplete answer as success', async t => {
  const wire = '{"type":"progress","text":"查询任务"}\n{"type":"answer","text":"已查询","evidence":[]}\n'
  const bytes = new TextEncoder().encode(wire)
  const stream = chunks => new Response(new ReadableStream({start(c){ for(const b of chunks)c.enqueue(b); c.close() }}))
  const stages = []
  const send = () => askAgent('team',{},'查询',[],new AbortController().signal, s=>stages.push(s))
  const fetch = t.mock.method(globalThis,'fetch',async () => stream([bytes.slice(0,29),bytes.slice(29)]))
  assert.equal((await send()).text,'已查询')
  assert.deepEqual(stages,['查询任务'])
  fetch.mock.mockImplementation(async () => stream([bytes.slice(0,45)]))
  await assert.rejects(send(),/连接中断/)
})

test('mixed work goals do not collapse to lists or hijack project chat', () => {
  for (const q of ['帮我找出逾期任务并提醒负责人', '分析我的 WeTask 待办，按风险排序',
    '把「接入联调」任务进度改成 60%，下一步回归', '总结本周团队任务并给建议', '比较今天会议和我的待办，安排优先级',
    '把研发周会绑定到星云项目', '把我的待办里已经解决的阻塞解除，再提交验收']) {
    assert.ok(workGoal(q),q)
    assert.equal(directQuestion(q),false,q)
  }
  for (const q of ['整理会议纪要','帮我分析会议数据','生成一份周会总结','分析项目文件','@小林 提醒负责人','我有哪些 WeTask 项目']) {
    assert.equal(workGoal(q),false,q)
  }
  for (const text of ['第二项呢','帮我把第一项进度改成60%','提醒刚才那个负责人','那剩下的呢','周五下午三点','选陈静负责的那个'])
    assert.equal(personalRoute(text,true),'goal',text)
  assert.equal(personalRoute('周五下午三点',false),'project')
  assert.equal(personalRoute('我有哪些 WeTask 项目',true),'read')
  assert.equal(personalRoute('分析我的 WeTask 待办，按风险排序',false),'goal')
  assert.equal(personalRoute('@小林 整理周报',true),'project')
  assert.equal(directQuestion('在 WeTask 新建项目'),false)
})

test('cards must reference evidence and cannot turn into unrelated writes', () => {
  const card={taskId:'one',title:'迁移',owner:'alice',status:'IN_PROGRESS',version:2,currentProgress:50,
    draft:{action:'PROGRESS',note:'已验收一半',nextStep:'评审',progress:60}}
  const evidence=[{sources:[{kind:'task',id:'one',title:'迁移',owner:'alice'}]}]
  assert.deepEqual(checkedProposals([card],evidence),[card])
  for (const items of [[card,card],[{...card,taskId:'two'}],[{...card,version:1.2}],
    [{...card,draft:{...card.draft,progress:101}}],[{...card,draft:{...card.draft,action:'ACCEPT'}}]])
    assert.throws(()=>checkedProposals(items,evidence))
})

test('continuation is separate from conversation text and never replays a proposal',async t=>{
  const continuation='refs-11111111-1111-1111-1111-111111111111'
  const history=[{type:'answer',continuation,question:'查一下任务',text:'有两项',proposals:[{taskId:'private'}],evidence:[]}]
  t.mock.method(globalThis,'fetch',async (_,options)=>{
    const data=JSON.parse(options.body)
    assert.equal(data.continuation,continuation)
    assert.deepEqual(data.history,[{question:'查一下任务',answer:'有两项'}])
    return new Response(JSON.stringify({type:'answer',text:'ok',evidence:[]})+'\n')
  })
  await askAgent('tenant',{},'提醒第二项',history,new AbortController().signal,()=>{})
})

test('goals involving mail and remote issues go to the scoped agent without exposing them in project chat', () => {
  for (const text of ['根据我的邮件和 WeTask 进展，通知项目组','查一下其他项目的 WeTask 工单',
    '结合会议纪要、邮件，把工单进度更新到 70%，成功后发到 WeLink','我有哪些邮件','查 WeTask 中的 WT-123 工单','搜索 WeTask 里采购相关的工单',
    '帮我查采购相关邮件并发到 WeLink']) {
    assert.equal(personalRoute(text,false),'goal',text)
    assert.equal(directQuestion(text),false,text)
  }
  assert.equal(personalRoute('我有哪些 WeTask 项目',false),'read')
  assert.equal(personalRoute('帮我分析项目文件里的邮件统计',false),'project')
})

test('external cards accept only server review ids and keep private payloads outside conversation history',async t=>{
  const {externalCards} = await import('../src/teamops/teamAgent.ts')
  const id='review-11335577-0000-0000-0000-000000000000'
  const card={id,label:'采购',subject:'核对',text:'私有草稿',targets:[],action:'SEND_MAIL',resume:true}
  assert.deepEqual(externalCards([card]),[card])
  for (const invalid of [[card,card],[{...card,id:'../../request'}],[{...card,action:'DELETE'}],[{...card,resume:'yes'}]])
    assert.throws(()=>externalCards(invalid))
  const prior={type:'answer',question:'复核',text:'请确认',external:[card],evidence:[]}
  t.mock.method(globalThis,'fetch',async (_,options)=>{
    const body=JSON.parse(options.body)
    assert.deepEqual(body.receipts,[id])
    assert.deepEqual(body.connections,['outlook'])
    assert.ok(!options.body.includes('私有草稿') && !options.body.includes('SEND_MAIL'))
    return new Response(JSON.stringify({type:'answer',text:'ok',evidence:[]})+'\n')
  })
  await askAgent('t',{},'继续',[prior],new AbortController().signal,()=>{},['outlook'],[id])
})

test('scoped WeTask searches and receipt follow-ups do not become personal project text or unfiltered lists', () => {
  for (const text of ['看看 WeTask 上陈工负责的任务','查下 WeTask 采购项目的待办','刚才工单提交了吗',
    '上次那条 WeLink 消息发出去了吗','核对操作回执','不要发送邮件，只核对上次的操作回执']) {
    assert.equal(directQuestion(text),false,text)
    assert.equal(personalRoute(text,false),'goal',text)
  }
  for (const text of ['我有哪些 WeTask 工单','WeTask 待办','我有哪些 WeTask 项目']) {
    assert.equal(personalRoute(text,false),'read',text)
  }
})

test('mail suggestions only use an explicit single target and receipt uncertainty stays actionable', async () => {
  const {mailTarget,receiptPhase} = await import('../src/teamops/agentReceipt.ts')
  assert.equal(mailTarget('邮件发给 qa@example.org'),'qa@example.org')
  for (const q of ['转述 qa@example.org 的邮件','不要发给 qa@example.org','发给 a@example.org 和 b@example.org','不发给 qa@example.org']) {
    assert.equal(mailTarget(q),'')
  }
  for (const state of ['UNCERTAIN','UNKNOWN','CONFLICT','FAILED','BAD_STATE']) assert.equal(receiptPhase(state),'attention')
  assert.equal(receiptPhase('VERIFYING'),'pending')
  assert.equal(receiptPhase('CANCELLED'),'finished')
})
