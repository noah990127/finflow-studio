import test from 'node:test'
import assert from 'node:assert/strict'
import { contextOf, directQuestion, askAgent } from '../src/teamops/teamAgent.ts'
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
