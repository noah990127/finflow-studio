import assert from 'node:assert/strict'
import test from 'node:test'
import { actionBody, newAction } from '../src/teamops/formSupport.ts'
import { actionCue, deliveryBlock, openDraft, progressLine, reviewedText, taskActions } from '../src/teamops/taskActionDraft.ts'

const task = {
  id: 't1', owner: 'owner', reviewer: 'reviewer', collaborators: ['other'],
  actions: ['PROGRESS', 'BLOCK', 'SUBMIT'], risks: [], version: 3,
  unitId: 'finance', projectId: 'report', status: 'IN_PROGRESS', progress: 65,
}

test('explicit status and structured progress must agree before posting', () => {
  for (const text of ['已完成 65%，下一步：核对余额', '已完成 65%\n下一步: 核对余额']) {
    const parts = progressLine(text, '')
    assert.deepEqual(parts, { note: '已完成 65%', nextStep: '核对余额', separate: true, percent: 65 })
    assert.throws(() => actionBody('PROGRESS', task, { ...newAction(75), ...parts }), /进度不一致/)
    assert.deepEqual(actionBody('PROGRESS', task, { ...newAction(65), ...parts }), {
      action: 'PROGRESS', confirmed: true, note: '已完成 65%', nextStep: '核对余额',
      progress: 65, eta: undefined, version: task.version,
    })
  }
  for (const text of ['进展为65%', '已复核 65％，有两处差异', '本周已核对 65%，等待复核', '65% 已对账', '完成65%'])
    assert.equal(progressLine(text, '').percent, 65)
})

test('only a correction carries a reason, unrelated metrics and source quotations remain valid', () => {
  const changed = { ...newAction(25), note: '已核实 3 项，当前进度：25％' }
  assert.throws(() => actionBody('PROGRESS', task, changed), /下调原因/)
  assert.throws(() => actionBody('PROGRESS', task, {...changed, progress: 90}), /进度不一致/)
  assert.equal(actionBody('PROGRESS', task, {...changed, reason:' 去除重复记录 '}).reason, '去除重复记录')
  for (const note of ['误差率 5%','〔v2〕核对 · 第1段　已完成 25%', '预计完成 25%', '进度 25% 至 50%']) {
    const body = actionBody('PROGRESS', task, {...newAction(75), note, reason:'不应送出'})
    assert.equal(body.reason, undefined)
  }
})

test('business metrics, ambiguous estimates or a future step do not imply task completion', () => {
  for (const text of ['误差 5%', '转化率提高 20%', '预计完成 80%', '完成约 40%', '已完成 50%-80%',
    '已完成 10.5%', '已完成 120%', '已完成 -2%', '已完成 45%，目标 90%', '首轮完成，下一步：目标 90%'])
    assert.equal(progressLine(text, '').percent, undefined)
  const original = '已完成 65%，下一步：核对余额'
  assert.deepEqual(progressLine(original, '人工指定'), { note: original, nextStep: '人工指定', separate: false, percent: 65 })
  for (const text of ['下一步：核对', '已完成，下一步：', '核对下一步：复核，下一步：跟进', '核对，下一步：复核\n其他事项'])
    assert.equal(progressLine(text, '').separate, false)
})

test('the primary action follows permissions and outstanding dependencies or children', () => {
  const complete = { ...task, progress: 100 }
  assert.equal(taskActions(complete, false)[0], 'SUBMIT')
  assert.equal(taskActions(complete, true)[0], 'PROGRESS')
  assert.equal(taskActions({ ...complete, status: 'RETURNED_FOR_REVISION' }, false)[0], 'PROGRESS')
  assert.deepEqual(taskActions({ ...complete, actions: ['PROGRESS'] }, false), ['PROGRESS'])
  assert.deepEqual(taskActions({ ...complete, actions: [] }, false), [])
  assert.deepEqual(taskActions({ ...task, actions: ['REMIND', 'HANDOVER'], risks: ['TEAM_INACTIVE'] }, false),
    ['HANDOVER', 'REMIND'])
  assert.match(actionCue(task, 'other', 'PROGRESS'), /协作人/)
  assert.equal(actionCue(task, 'viewer', undefined), '')
  assert.ok(deliveryBlock({ task, children: [{ status: 'SUBMITTED' }] }))
  assert.ok(deliveryBlock({ task: { ...task, risks: ['DEPENDENCY'] } }))
  assert.equal(deliveryBlock({ task, children: [{ status: 'ACCEPTED' }, { status: 'CANCELLED' }] }), '')
})

test('a new assignment through approved transfer never borrows old work from an earlier tenure', () => {
  const history = [{ action: 'APPROVE_TRANSFER' }, { action: 'PROGRESS', actor: task.owner, note: '先前任期',
    evidenceUrl: 'https://example.org/old' }]
  const draft = openDraft('SUBMIT', task.progress, new Map(), history, task.owner)
  assert.deepEqual(draft.fields, newAction(task.progress))
})

test('recovering text after a concurrent edit requires the same scope, team and grant', () => {
  const draft = { ...newAction(65), note: '已完成 65%', nextStep: '复核', reason: '等待协助',
    eta: '2027-02-10T09:00', evidenceUrl: 'https://private.invalid', noEvidenceReason: '已宣讲' }
  const latest = { ...task, progress: 88, version: task.version + 1 }
  assert.deepEqual(reviewedText('PROGRESS', task, latest, draft, ''),
    { ...newAction(88), note: draft.note, nextStep: draft.nextStep })
  assert.deepEqual(reviewedText('SUBMIT', task, latest, draft, ''), { ...newAction(88), note: draft.note })
  assert.deepEqual(reviewedText('BLOCK', task, latest, draft, ''), { ...newAction(88), reason: draft.reason })
  assert.equal(reviewedText('SUBMIT', task, latest, draft, draft.note), undefined)
  for (const patch of [{ version: 3 }, { owner: 'new' }, { reviewer: 'new' }, { collaborators: ['new'] },
    { collaborators: [] }, { projectId: 'other' }, { unitId: 'other' }, { id: 'other' }, { actions: [] }])
    assert.equal(reviewedText('SUBMIT', task, { ...latest, ...patch }, draft, ''), undefined)
  for (const id of ['ACCEPT', 'ASSIGN', 'CANCEL', 'RETURN', 'CONFIRM']) {
    const actions = [id]
    assert.equal(reviewedText(id, { ...task, actions }, { ...latest, actions }, draft, ''), undefined)
  }
})
