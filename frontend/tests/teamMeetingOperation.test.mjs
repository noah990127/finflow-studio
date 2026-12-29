import test from 'node:test'
import assert from 'node:assert/strict'
import { checkedOperation, hideInvitation, protectInvitation, meetingOperationRequest, prepareMeeting } from '../src/teamops/meetingOperation.ts'
import { askAgent, contextOf, directQuestion } from '../src/teamops/teamAgent.ts'
import { meetingLookup } from '../src/teamops/assistantQuery.ts'

test('meeting links are equality hints only and can never become consent or a query delimiter', async () => {
  const { createHash } = await import('node:crypto')
  const url = 'https://meeting.internal/#/join?meetingId=weekly-1&password=secret&token=wetask'
  const q = '帮我把（' + url + '）这个周期会议绑定到数据组件开发团队这个项目上，然后每次开完会就发纪要和下发对应任务'
  assert.equal(meetingOperationRequest(q), true)
  assert.equal(meetingOperationRequest('把研发周会归入星云项目里，每次会后自动整理纪要和下发任务'), true)
  assert.equal(directQuestion(q), false)
  assert.equal(meetingOperationRequest('不要' + q), false)
  assert.equal(meetingOperationRequest('帮我把https://git.internal/repo绑定到星云项目'), false)
  assert.equal(await protectInvitation('分析 https://git.internal/repo'), '分析 https://git.internal/repo')
  assert.ok(!(await protectInvitation('把会议号：123456789关联到星云项目')).includes('123456789'))
  const hash = s => createHash('sha256').update(s).digest('hex')
  const safe = await protectInvitation(q)
  assert.equal(safe, q.replace(url,'〔会议链接/'+hash('JOIN\n'+url)+'/'+hash('SERIES\nweekly-1')+'〕'))
  assert.equal(hideInvitation(safe), hideInvitation(q))
  assert.ok(!JSON.stringify(contextOf([{type:'answer',question:q,text:'x'}])).includes('secret'))
  assert.ok(!(await protectInvitation(q + '，' + url)).includes('secret'))
})

const question = '把今天的研发周会绑定到星云项目并开启会后自动处理'
const filters = { unitId:'east', projectId:'orbit', owner:'alice', mine:'true' }
const operation = {
  kind:'BIND_ENABLE', state:'READY', title:'绑定例会', message:'确认后执行',
  summary:['研发周会', '星云项目', '不使用模型，不自动派单'],
  devices:[{id:'pc',name:'我的电脑'}], projects:[{id:'orbit',name:'星云项目'}],
  choices:[{id:'row',name:'研发周会',series:true}], date:'2026-06-08',
  deviceId:'pc', chosenProjectId:'orbit', choiceId:'row', scope:'SERIES',
  allowModel:false, autoAssign:false, assignmentAvailable:true,
  requestId:'request', previewId:'preview',
}
const wire = value => JSON.parse(JSON.stringify(value))

test('team meeting commands take precedence over calendar reads and navigation shortcuts', () => {
  for (const q of [question, '绑定例会','帮我绑定 WeLink 会议到项目','关联会议','绑定本场会议','解除例会绑定',
      '只把今天这场研发周会关联到星云项目','将下周二的「研发组 One」整个系列绑定到项目《星云》',
      '把开发组周会绑定到星云项目','绑定例会并开启会后自动处理','给研发周会开自动化','开启研发周会的会后自动处理，使用 AI 整理纪要和自动指派任务',
      '给设计评审会开启自动分配任务', '关闭周期会议自动化','暂停「研发周会」的会后自动处理','解绑今天这场研发周会']) {
    assert.equal(meetingOperationRequest(q), true, q)
    assert.equal(meetingLookup(q), false, q)
    assert.equal(directQuestion(q), false, q)
  }
})

test('queries, instructions about other services and negations do not start a meeting operation', () => {
  for (const q of ['目前哪些会议已绑定项目？','如何绑定例会','不要把周会绑定到项目','别开启周会自动派单',
      '我可以绑定例会吗','“绑定例会”','看看绑定例会的步骤','解释「开启例会自动派单」','绑定 WeLink 群聊',
      '绑定电脑','绑定项目','我会绑定项目','绑定 WeTask 项目','绑定 Outlook 会议','安排团队明天开会','梳理本周会议的风险','今天有哪些会议']) {
    assert.equal(meetingOperationRequest(q), false, q)
  }
  assert.equal(meetingLookup('今天有哪些会议'), true)
  for (const q of ['今天的例会设置为会后自动处理','明天的周会归入星云项目']) {
    assert.equal(meetingOperationRequest(q), false)
    assert.equal(directQuestion(q), false)
    assert.equal(meetingLookup(q), false)
  }
})

test('prepare and wait keep the original filters and request, never replay a LIST or confirmation', () => {
  const first = wire(prepareMeeting(question, filters))
  assert.deepEqual(first, {question, ...filters, mine:true})
  const waiting = wire(prepareMeeting(question, filters, {...operation,state:'WAITING',choiceId:''}))
  assert.deepEqual(waiting, {...first,requestId:'request',deviceId:'pc',chosenProjectId:'orbit',date:'2026-06-08',
    scope:'SERIES'})
  for (const change of [{deviceId:'pc2'}, {date:'2026-06-09'}, {load:true}]) {
    const next = wire(prepareMeeting(question, filters, operation, change))
    assert.deepEqual(next, {...waiting, ...change, load:true})
  }
  const edit = wire(prepareMeeting(question, filters, operation, {allowModel:true,autoAssign:true}))
  assert.deepEqual(edit, {...waiting, choiceId:'row',allowModel:true, autoAssign:true})
})

test('grants stay with the reviewed binding and never carry over to a new selection', () => {
  const granted = {...operation, allowModel:true, autoAssign:true}
  const request = (plan, change) => wire(prepareMeeting(question, filters, plan, change))
  for (const change of [{date:'2026-06-09'}, {deviceId:'other'}, {choiceId:'other'},
      {chosenProjectId:'other'}, {load:true}]) {
    const next = request(granted, change)
    assert.ok(!('allowModel' in next) && !('autoAssign' in next))
  }
  const waiting = {...operation,state:'WAITING',choiceId:''}
  assert.equal(request(waiting,{autoAssign:false}).autoAssign,false)
  assert.equal(request(waiting,{autoAssign:false}).allowModel,undefined)
  assert.equal(request(granted,{autoAssign:false}).allowModel,true)
  assert.equal(request(granted,{autoAssign:false}).autoAssign,false)
})

test('existing bindings use their own choices and never request a fresh desktop list', () => {
  for (const kind of ['ENABLE','PAUSE','UNBIND']) {
    const plan = {...operation, kind, autoAssign:true, assignmentAvailable:false}
    const input = wire(prepareMeeting('操作', {}, plan, {chosenProjectId:'next', autoAssign:false}))
    assert.deepEqual(input, {question:'操作', mine:false, requestId:'request', chosenProjectId:'next', deviceId:'pc',
      ...(kind === 'UNBIND' ? {} : {scope:'SERIES'}), ...(kind === 'ENABLE' ? {autoAssign:false} : {})})
  }
})

test('only a structured server preview is reviewable, never a text answer or incomplete operation', async t => {
  const send = () => askAgent('team',{},'请处理',[],new AbortController().signal,()=>{})
  const stream = data => new Response(JSON.stringify(data) + '\n')
  const fetch = t.mock.method(globalThis,'fetch', async () => stream({type:'operation', operation, text:'已处理',evidence:[]}))
  const result = await send()
  assert.deepEqual(result, {type:'operation', operation})
  assert.deepEqual(contextOf([{...result,question,text:'私密回执'},{type:'answer',question:'你好',text:'在的'}]),
    [{question:'你好',answer:'在的'}])
  assert.equal(fetch.mock.calls.length,1)
  for (const field of [{previewId:''}, {kind:'SEND'}, {summary:[]}, {requestId:''}, {choices:null},
      {deviceId:'wrong'}, {choiceId:''}, {chosenProjectId:'other'}, {autoAssign:true, assignmentAvailable:false}]) {
    assert.throws(() => checkedOperation({...operation, ...field}), /无法核对/)
  }
  fetch.mock.mockImplementation(async () => stream({type:'operation',text:'已处理',evidence:[]}))
  await assert.rejects(send(), /无法核对/)
})
