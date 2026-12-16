import test from 'node:test'
import assert from 'node:assert/strict'
import { agendaFor } from '../src/teamops/meetingPrep.ts'

const task = {
  projectId: 'budget', id: 'a', title: '预算复核', owner: 'chen', status: 'PENDING_CLAIM',
  risks: [], lastNote: 'secret note', description: 'secret transcript', dueAt: '2027-01-01T00:00:00Z',
}
const decision = {
  id: 'pick', projectId: 'budget', taskId: 'a', taskTitle: task.title, taskStatus: 'BLOCKED',
  question: '采购按哪个方案？', status: 'PENDING', decider: 'li', requester: 'chen',
  recommendation: 'secret recommendation', options: [{ title: 'secret option' }], result: 'secret result',
}
const objective = {
  id: 'response', name: '响应时长', projectId: 'budget', state: 'BEHIND', source: 'MANUAL',
  baseline: 5, target: 2, actual: 4, gap: 2, unit: '小时', deviation: -18.1, reporter: 'chen',
  evidence: 'secret evidence', hasReport: true,
}

test('only the linked project contributes live topics, without private source fields or duplicate task reminders', () => {
  const other = { projectId: 'payroll', title: 'secret title', question: 'secret question', name: 'secret name' }
  const args = [
    [decision, { ...decision, ...other }], [task, { ...task, ...other }], [], [objective, { ...objective, ...other }],
  ]
  const before = structuredClone(args)
  const topics = agendaFor('budget', ...args)
  assert.deepEqual(topics.discuss.map(t => t.label), ['待决策', '目标滞后'])
  assert.equal(topics.discuss[0].taskId, task.id)
  assert.equal(topics.discuss[0].person, decision.decider)
  assert.match(topics.discuss[1].context, /还需降低 2 小时 · 落后 18.1 个百分点/)
  assert.deepEqual(topics.followUp, [])
  assert.doesNotMatch(JSON.stringify(topics), /secret/)
  assert.deepEqual(args, before)
  assert.deepEqual(agendaFor('', ...args), { discuss: [], followUp: [] })
})

test('distinguishes blockers needing discussion from ones awaiting a reply and regular asynchronous work', () => {
  const blocked = { ...task, status: 'BLOCKED', id: 'b' }
  const waiting = { ...blocked, id: 'w' }
  const rows = [task, blocked, waiting, { ...task, id: 'd', status: 'IN_PROGRESS', risks: ['DEPENDENCY'] },
    { ...task, id: 'e', status: 'EXTENSION_REQUESTED' }, { ...task, id: 'u', status: 'UNASSIGNED' },
    { ...task, id: 's', status: 'SUBMITTED', reviewer: 'reviewer' }]
  const result = agendaFor('budget', [], rows, [waiting, { ...blocked, projectId: 'other' }], [])
  assert.deepEqual(result.discuss.map(t => t.label), ['任务阻塞', '依赖未完成', '申请延期', '待定负责人'])
  assert.deepEqual(result.followUp.map(t => t.label), ['待认领', '已协调', '待验收'])
  assert.equal(result.followUp[0].person, 'chen')
  assert.equal(result.followUp[2].person, 'reviewer')
  assert.doesNotMatch(JSON.stringify(result), /secret/)
})

test('ignores private drafts and retired rows, and does not infer missing measurements', () => {
  const decisions = [{ ...decision, taskStatus: 'CANCELLED' }, { ...decision, status: 'CLOSED' },
    { ...decision, status: 'CANCELLED' }, { ...decision, needsHandover: true }]
  const tasks = ['DRAFT', 'PENDING_CONFIRMATION', 'ACCEPTED', 'CANCELLED'].map(status => ({ ...task, status, id: status }))
  const goals = ['MET', 'ON_TRACK', 'ARCHIVED', 'OVERDUE'].map(state => ({ ...objective, state, hasReport: false }))
  const { discuss, followUp } = agendaFor('budget', decisions, tasks, [], goals)
  assert.deepEqual(discuss.map(t => t.label), ['决策待交接'])
  assert.equal(discuss[0].person, undefined)
  assert.deepEqual(followUp.map(t => t.label), ['目标待填报'])
  assert.match(followUp[0].context, /仅有基线 5 小时/)
  assert.match(followUp[0].prompt, /核实最新数据/)
  assert.doesNotMatch(followUp[0].context, /落后|还需|未达标/)
})

test('unreported goals go to follow-up while automatic zero is evidence for discussion', () => {
  const result = agendaFor('budget', [], [], [], [
    { ...objective, state: 'UNREPORTED', hasReport: false },
    { ...objective, id: 'auto', source: 'ACCEPTED_TASKS', baseline: 0, actual: 0, unit: '项', hasReport: false },
  ])
  assert.deepEqual(result.discuss.map(t => t.label), ['目标滞后'])
  assert.match(result.discuss[0].context, /当前 0 项/)
  assert.deepEqual(result.followUp.map(t => t.label), ['目标待填报'])
  assert.doesNotMatch(JSON.stringify(result), /secret/)
})

test('decision follow-up can be asynchronous even when an independent blocker requires live coordination', () => {
  const decisions = ['NEEDS_INFO', 'IN_REVIEW', 'DECIDED'].map((status, i) => ({ ...decision, id: i, status }))
  const { discuss, followUp } = agendaFor('budget', decisions, [{ ...task, status: 'BLOCKED' }], [], [])
  assert.deepEqual(discuss.map(t => t.label), ['任务阻塞'])
  assert.deepEqual(followUp.map(t => t.label), ['决策待补充', '决策待复核', '决策待执行'])
  assert.deepEqual(followUp.map(t => t.person), ['chen', 'li', 'chen'])
})
