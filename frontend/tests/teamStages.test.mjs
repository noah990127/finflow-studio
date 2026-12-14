import assert from 'node:assert/strict'
import { test } from 'node:test'
import { distribute, draftError, stageCommand } from '../src/teamops/stages.ts'

const plan = {
  taskVersion: 8, version: 3, canPlan: false, verifiedProgress: 30,
  stages: [
    { position: 1, status: 'VERIFIED', weight: 30 },
    { position: 2, status: 'RETURNED', weight: 30, canSubmit: true },
    { position: 3, status: 'SUBMITTED', weight: 40, canReview: true, canVerify: true },
  ],
  evidence: [{ id: 'task/7', type: 'OUTPUT' }],
}

test('one to ten evenly divided positive weights always add to 100 without changing editable titles', () => {
  for (let n = 1; n <= 10; n++) {
    const original = Array.from({ length: n }, (_, i) => ({ title: '阶段 ' + i, weight: 0 }))
    const steps = distribute(original)
    assert.equal(draftError(steps), '')
    assert.ok(steps.every((s, i) => Number.isInteger(s.weight) && s.title === original[i].title))
    assert.equal(original[0].weight, 0)
    assert.equal(steps.reduce((total, s) => total + s.weight, 0), 100)
  }
  assert.throws(() => distribute([]))
  assert.throws(() => distribute(Array(11).fill({ title: '一' })))
})

test('owner explicitly confirms clean titles, strips untrusted fields and rejects invalid totals', () => {
  const draft = { ...plan, version: 0, canPlan: true }
  const edit = { action: 'PLAN', stages: [{ title: ' 完成核对 ', weight: 100, status: 'VERIFIED' }], actor: 'root' }
  assert.deepEqual(stageCommand(draft, 8, edit), {
    action: 'PLAN', taskVersion: 8, version: 0, confirmed: true, stages: [{ title: '完成核对', weight: 100 }],
  })
  for (const steps of [[], [{ title: '', weight: 100 }], [{ title: '一', weight: 99 }],
    [{ title: '一', weight: 50.5 }, { title: '二', weight: 49.5 }],
    [{ title: '一', weight: 0 }, { title: '二', weight: 100 }],
    [{ title: ' 一 ', weight: 50 }, { title: '一', weight: 50 }]]) {
    assert.throws(() => stageCommand(draft, 8, { ...edit, stages: steps }))
  }
  assert.throws(() => stageCommand(plan, 8, edit))
})

test('a submission uses only the selected immutable reference and the versions in view', () => {
  const edit = { action: 'SUBMIT', position: 2, evidenceId: 'task/7', note: '额外内容', progress: 100 }
  assert.deepEqual(stageCommand(plan, 8, edit),
    { action: 'SUBMIT', position: 2, evidenceId: 'task/7', taskVersion: 8, version: 3, confirmed: true })
  assert.throws(() => stageCommand(plan, 9, edit), /更新/)
  assert.throws(() => stageCommand(plan, 8, { ...edit, evidenceId: 'private' }), /证据/)
  assert.throws(() => stageCommand(plan, 8, { ...edit, position: 1 }))
})

test('return requires a reason, inaccessible references cannot be verified, overall acceptance is unavailable', () => {
  const edit = { action: 'VERIFY', position: 3 }
  assert.equal(stageCommand(plan, 8, edit).action, 'VERIFY')
  assert.throws(() => stageCommand(plan, 8, { ...edit, action: 'ACCEPT' }))
  assert.throws(() => stageCommand(plan, 8, { ...edit, position: 2 }))
  const blocked = { ...plan, stages: [{ ...plan.stages[2], canVerify: false }] }
  assert.throws(() => stageCommand(blocked, 8, edit))
  assert.throws(() => stageCommand(blocked, 8, { ...edit, action: 'RETURN', reason: ' ' }), /退回/)
  assert.equal(stageCommand(blocked, 8, { ...edit, action: 'RETURN', reason: ' 请补附件 ' }).reason, '请补附件')
})
