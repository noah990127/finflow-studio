import test from 'node:test'
import assert from 'node:assert/strict'
import { crewBrief } from '../src/domain/crewBrief.ts'
import { prepareCrewRun, suggestCrewBrief } from '../src/domain/agentCrewRun.ts'

const title = '这个尽快弄好，发一下'
const team = { title, description: '请按要求完成', criteria: '搞定就行' }
const supplement = '整理本周采购差异表，列出每笔订单、负责人和缺口'
const preset = '请根据任务要求和验收标准完成工作，标注需要核对的信息。'

test('an instruction without an object cannot consume a shortcut or start from a built-in brief', () => {
  for (const text of ['', title, '赶紧，给我搞定！', preset, '请给出汇总表', '列出负责人',
    suggestCrewBrief(preset, 0, undefined, true).next, suggestCrewBrief(preset, 2, undefined, true).next]) {
    assert.equal(crewBrief(text, team)?.missing, true, text)
  }
  assert.equal(crewBrief(supplement, team)?.missing, false)
  assert.match(crewBrief(supplement, team).message, /核对后再提交/)
  assert.equal(crewBrief('', team)?.missing, true)
})

test('use live WeTask title/description separately and preserve ordinary short requests', () => {
  const ticket = { title: '请帮忙处理', description: 'ＴＢＤ' }
  assert.equal(crewBrief('请按这张工单的要求完成工作，生成可核对的交付成果，标明依据和需要确认的事项。', ticket)?.missing, true)
  assert.equal(crewBrief(supplement, ticket)?.missing, false)
  assert.equal(crewBrief('', { ...ticket, description: supplement }), undefined)
})

test('clear tasks have no additional step and review-only handoff still binds the same target', () => {
  assert.equal(crewBrief(preset, { title: '月报', criteria: '注明单位' }), undefined)
  assert.equal(crewBrief('写周报'), undefined)
  assert.equal(crewBrief(''), undefined)
  assert.equal(crewBrief('请尽快\u200b发一下')?.missing, true)
  assert.equal(crewBrief('列出差额', { title: '月报', criteria: '完成即可' })?.missing, false)
  const target = { tenantId: 'org', taskId: 'task', title, version: 8 }
  const members = [{ id: 'reviewer', version: 1 }]
  const handoff = 'a'.repeat(64)
  const run = prepareCrewRun(members, supplement, { target, handoff })
  assert.equal(run.input, supplement)
  assert.deepEqual(run.work.target, { tenantId: 'org', taskId: 'task', version: 8, handoff, mode: 'REVIEW' })
  assert.equal(prepareCrewRun(members, supplement, { target, handoff, autoSubmit: true }), undefined)
})

test('casual fillers, honorifics and unknown acceptance criteria do not become a brief', () => {
  for (const phrase of ['麻烦你把这个弄好发一下哈', '你看着弄吧', '按老规矩搞好就行', '小李，麻烦你这个发一下',
    '张三，帮我处理下', '都行', '随便', '完成就可以了', 'ＴＢＤ', '请尽快\u200b发一下']) {
    assert.equal(crewBrief(phrase)?.missing, true, phrase)
    assert.equal(crewBrief(preset, { title: phrase, description: '', criteria: '注明单位' })?.missing, true, phrase)
    assert.equal(crewBrief(preset, { title: '采购月报', criteria: phrase })?.missing, true, phrase)
  }
  for (const goal of ['AI', 'IT', '周报，尽快处理', '邮件，帮我处理', '采购表，尽快发一下', '差额表，尽快弄好发一下', '小李的月报', '采购对账', '起草通知', '核对金额', '写周报'])
    assert.equal(crewBrief('', { title: goal, criteria: '注明来源' }), undefined, goal)
  assert.equal(crewBrief(preset.replace(/[，。]/gu, ''), team)?.missing, true)
})
