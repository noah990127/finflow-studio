import test from 'node:test'
import assert from 'node:assert/strict'
import {
  decisionLabel, availableActions, decisionCommand, decisionPeople, decisionResponse, eligibleTask,
} from '../src/teamops/decisions.ts'
import { toLocal } from '../src/teamops/formSupport.ts'

const candidates = {
  canCreate: true,
  deciders: [{ username: 'boss', displayName: '林' }, { username: 'lee', displayName: '林' }],
  requesters: [{ username: 'lee', displayName: '林' }, { username: 'boss', displayName: '林' }],
}
const draft = {
  taskId: 'task', decider: 'boss', question: '  是否需要调整预算？ ',
  options: [{ title: '本期', impact: '  本期补录 ' }, { title: '下期', impact: '  需要差异说明' }],
  recommendation: ' 本期完成核对。 ', dueAt: toLocal('2098-08-14T06:00:00.000Z'),
}
const decision = { ...draft, id: 'decision', version: 3, actions: ['REQUEST_INFO', 'DECIDE', 'UNKNOWN'] }
const reply = { note: ' 核实本期账务。 ', choice: 0, requester: 'lee', decider: 'boss' }

test('only owners and managers of assigned active tasks can use the selector', () => {
  const scope = { managedProjects: ['managed'], managedUnits: ['unit'] }
  const task = { owner: 'lee', status: 'BLOCKED', projectId: 'other', unitId: 'unit' }
  assert.ok(eligibleTask(task, scope, 'lee'))
  assert.ok(!eligibleTask(task, scope, 'observer'))
  assert.ok(eligibleTask({ ...task, projectId: '' }, scope, 'observer'))
  assert.ok(eligibleTask({ ...task, projectId: 'managed' }, scope, 'observer'))
  assert.ok(!eligibleTask({ ...task, owner: '', projectId: 'managed' }, scope, 'observer'))
  for (const status of ['DRAFT', 'PENDING_CONFIRMATION', 'ACCEPTED', 'CANCELLED', 'REJECTED_CLAIM']) {
    assert.ok(!eligibleTask({ ...task, status }, scope, 'lee'))
  }
})

test('submission uses server candidates, distinct accounts and a future UTC deadline', () => {
  assert.deepEqual(decisionPeople(candidates.deciders, 'lee'), [{ value: 'boss', label: '林 · boss' }])
  const body = decisionCommand({ ...draft, requester: 'spoof' }, candidates, 'lee')
  assert.equal(body.dueAt, '2098-08-14T06:00:00.000Z')
  assert.equal(body.confirmed, true)
  assert.equal(body.options[0].impact, '本期补录')
  assert.equal(body.recommendation, '本期完成核对。')
  assert.ok(!('requester' in body))
  for (const decider of ['lee', 'unauthorized', '']) assert.throws(() => decisionCommand({ ...draft, decider }, candidates, 'lee'))
  assert.throws(() => decisionCommand(draft, { ...candidates, canCreate: false }, 'lee'))
  for (const dueAt of ['', '2000-01-01T09:00', 'bad']) assert.throws(() => decisionCommand({ ...draft, dueAt }, candidates, 'lee'))
})

test('decisions require meaningful, distinct options with impacts and bounded descriptions', () => {
  for (const patch of [
    { question: ' ' }, { question: 'x'.repeat(501) }, { recommendation: 'x'.repeat(1001) },
    { taskId: '' }, { options: draft.options.slice(0, 1) }, { options: Array(7).fill(draft.options[0]) },
    { options: [{ title: 'A', impact: 'a' }, { title: ' a ', impact: 'b' }] },
    ...[{ title: '' }, { title: 'a'.repeat(121) }, { impact: ' ' }, { impact: 'a'.repeat(1001) }]
      .map(fields => ({ options: [{ ...draft.options[0], ...fields }, draft.options[1]] })),
  ]) assert.throws(() => decisionCommand({ ...draft, ...patch }, candidates, 'lee'))
})

test('only a reviewed version and still-authorized action can be submitted, with choice zero preserved', () => {
  assert.deepEqual(availableActions(decision), ['DECIDE', 'REQUEST_INFO'])
  assert.deepEqual(decisionResponse(decision, decision, 'DECIDE', reply), {
    action: 'DECIDE', version: 3, confirmed: true, choice: 0, note: '核实本期账务。',
  })
  for (const patch of [{ id: 'other' }, { version: 4 }, { actions: [] }]) {
    assert.throws(() => decisionResponse(decision, { ...decision, ...patch }, 'DECIDE', reply))
  }
  for (const choice of [undefined, null, '0', -1, 0.5, 2]) {
    assert.throws(() => decisionResponse(decision, decision, 'DECIDE', { ...reply, choice }))
  }
  assert.throws(() => decisionResponse(decision, decision, 'UNKNOWN', reply))
  assert.throws(() => decisionResponse(decision, decision, 'CANCEL', reply))
})

test('feedback and review do not forward stale choices or replacement accounts', () => {
  for (const action of ['REQUEST_INFO', 'SUPPLEMENT', 'REPORT', 'RETURN', 'CLOSE', 'CANCEL']) {
    const current = { ...decision, actions: [action] }
    assert.deepEqual(decisionResponse(current, current, action, reply), {
      action, version: 3, confirmed: true, note: '核实本期账务。',
    })
    for (const note of [' ', 'a'.repeat(2001)]) assert.throws(() => decisionResponse(current, current, action, { note }))
  }
})

test('handover needs two different currently eligible people', () => {
  const current = { ...decision, actions: ['HANDOVER'] }
  const submit = fields => decisionResponse(current, current, 'HANDOVER', { ...reply, ...fields }, candidates)
  assert.deepEqual(submit({}), { action: 'HANDOVER', version: 3, confirmed: true, note: '核实本期账务。', requester: 'lee', decider: 'boss' })
  for (const change of [{ requester: 'boss' }, { requester: 'other' }, { decider: 'other' }]) assert.throws(() => submit(change))
})

test('cancelled tasks require withdrawal rather than approval and keep historical labels', () => {
  for (const status of ['PENDING', 'NEEDS_INFO', 'DECIDED', 'IN_REVIEW'])
    assert.equal(decisionLabel({ status, taskStatus: 'CANCELLED' }), '待撤销')
  assert.equal(decisionLabel({ status: 'CANCELLED', taskStatus: 'CANCELLED' }), '已撤销')
  assert.equal(decisionLabel({ status: 'CLOSED', taskStatus: 'CANCELLED' }), '已结束')
  assert.equal(decisionLabel({ status: 'DECIDED', needsHandover: true }), '待交接')
})
