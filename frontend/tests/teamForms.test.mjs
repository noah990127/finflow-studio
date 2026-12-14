import { test } from 'node:test'
import assert from 'node:assert/strict'
import {
  actionBody, defaultScope, evidenceLink, inScope, newAction, nextActions, progressHint,
  toInstant, toLocal, unitPath, validateAttachment,
} from '../src/teamops/formSupport.ts'

const task = { version: 8, owner: 'zoe', reviewer: 'ray', dueAt: '2030-11-16T10:00:00.000Z' }
const directory = {
  tenant: { name: '运营', role: 'MANAGER' }, managedUnits: ['r', 't'], managedProjects: ['p'],
  units: [{ id: 'r', name: '产品', parentId: '' }, { id: 't', name: '平台', parentId: 'r' }, { id: 'o', name: '销售', parentId: '' }],
  members: [
    { username: 'zoe', enabled: true, unitId: 't', teamIds: [] },
    { username: 'ray', enabled: true, unitId: 'r', teamIds: [] },
    { username: 'ada', enabled: true, unitId: 'o', teamIds: ['t'] },
    { username: 'ben', enabled: true, unitId: 'o', teamIds: [] },
    { username: 'tom', enabled: true, accountEnabled: false, unitId: 'r', teamIds: [] },
  ],
  projects: [{ id: 'p', owner: 'ray', unitId: 'r', memberIds: ['ada', 'tom'] }],
}

test('task scope follows managed units, secondary team membership, project membership and account status', () => {
  assert.deepEqual(defaultScope(directory, 'ray'), { projectId: '', unitId: 'r' })
  assert.deepEqual(defaultScope(directory, 'ray', 'o', 'p'), { projectId: 'p', unitId: 'r' })
  assert.equal(unitPath(directory, 't'), '产品 / 平台')
  assert.deepEqual(inScope(directory, 'r', '').map(m => m.username), ['zoe', 'ray', 'ada'])
  assert.deepEqual(inScope(directory, 't', '').map(m => m.username), ['zoe', 'ada'])
  assert.deepEqual(inScope(directory, 'r', 'p').map(m => m.username), ['ray', 'ada'])
})

test('actions keep the displayed version and do not manufacture operations not supplied by the server', () => {
  assert.deepEqual(nextActions({ actions: ['CANCEL', 'RETURN', 'ACCEPT'] }), ['ACCEPT', 'RETURN', 'CANCEL'])
  assert.deepEqual(actionBody('CLAIM', task, newAction(0)), { action: 'CLAIM', version: 8, confirmed: true })
  assert.throws(() => actionBody('CHANGE_STATUS', task, newAction(0)))
  for (const action of ['BLOCK', 'RETURN', 'REJECT', 'CANCEL', 'DENY_EXTENSION', 'ASSIGN', 'EXTEND']) {
    assert.throws(() => actionBody(action, task, newAction(0)), /原因/)
  }
  assert.throws(() => actionBody('ASSIGN', task, { ...newAction(0), owner: 'ray', reason: '调整' }), /验收人/)
})

test('evidence must be a full HTTP(S) URL and submission needs either evidence or an explicit waiver', () => {
  const fields = { ...newAction(93), note: '已说明交付情况' }
  for (const url of ['javascript:alert(1)', '//bad', 'data:text/html,a', 'https://user:password@example.org', '/artifact']) {
    assert.equal(evidenceLink(url), '')
    assert.throws(() => actionBody('SUBMIT', task, { ...fields, evidenceUrl: url }))
  }
  assert.throws(() => actionBody('SUBMIT', task, fields), /无需交付物/)
  const withWaiver = actionBody('SUBMIT', task, { ...fields, noEvidenceReason: '已现场答复' })
  assert.equal(withWaiver.noEvidenceReason, '已现场答复')
  assert.equal(withWaiver.progress, undefined)
  assert.equal(withWaiver.action, 'SUBMIT')
  assert.equal(actionBody('SUBMIT', task, { ...fields, evidenceUrl: 'https://example.org/交付' }).evidenceUrl,
    'https://example.org/%E4%BA%A4%E4%BB%98')
})

test('displayed times round trip to UTC and extensions must move the deadline forward', () => {
  const dueAt = toLocal(task.dueAt)
  assert.equal(toInstant(dueAt), task.dueAt)
  const request = { ...newAction(10), reason: '需补充数据', dueAt }
  assert.throws(() => actionBody('EXTEND', task, request), /晚于/)
  const later = '2030-12-16T10:00:00.000Z'
  assert.equal(actionBody('EXTEND', task, { ...request, dueAt: toLocal(later) }).dueAt, later)
})

test('only unambiguous percentages prefill progress, 100% alone never changes status', () => {
  assert.equal(progressHint('已完成 32％'), 32)
  assert.equal(progressHint('进展为100%'), 100)
  for (const text of ['进展过半', '完成', '20% 到 50%', '-10%', '101%', '3.5%']) assert.equal(progressHint(text), undefined)
  const body = actionBody('PROGRESS', task, { ...newAction(100), note: '已实现' })
  assert.equal(body.action, 'PROGRESS')
  assert.equal(body.status, undefined)
  assert.throws(() => actionBody('PROGRESS', task, { ...newAction(111), note: '提交' }))
})

test('recording consent classification and upload limits are checked before network calls', () => {
  assert.equal(validateAttachment({ name: 'meeting.M4A', size: 1024 }), true)
  assert.equal(validateAttachment({ name: 'transcript.VTT', size: 1024 }), false)
  for (const file of [{ name: 'meeting.png', size: 1 }, { name: 'meeting.mp3', size: 0 },
    { name: 'memo.srt', size: 1048577 }, { name: 'meeting.mov', size: 104857601 }]) {
    assert.throws(() => validateAttachment(file))
  }
})

test('handover demands a reason, an independent reviewer and an explicit complete collaborator list', () => {
  const fields = { ...newAction(60), reviewer: 'mei', collaborators: ['sam', 'alex'] }
  assert.throws(() => actionBody('HANDOVER', task, fields), /原因/)
  fields.reason = '岗位轮换'
  assert.deepEqual(actionBody('HANDOVER', task, fields), {
    action: 'HANDOVER', version: 8, reason: '岗位轮换', confirmed: true, reviewer: 'mei', collaborators: ['sam', 'alex'],
  })
  assert.deepEqual(actionBody('HANDOVER', task, { ...fields, collaborators: [] }).collaborators, [])
  assert.throws(() => actionBody('HANDOVER', task, { ...fields, reviewer: 'zoe' }), /验收人/)
  for (const collaborators of [['mei'], ['zoe'], ['sam', 'sam'], Array(31).fill('sam')]) {
    assert.throws(() => actionBody('HANDOVER', task, { ...fields, collaborators }))
  }
})

test('guidance appears only when authorized and submits the reviewed text and version', () => {
  assert.deepEqual(nextActions({ actions: ['HANDOVER', 'CANCEL', 'REMIND', 'GUIDANCE'] }),
    ['GUIDANCE', 'REMIND', 'HANDOVER', 'CANCEL'])
  assert.deepEqual(nextActions({ actions: ['RESUME'] }), ['RESUME'])
  const fields = { ...newAction(75), reason: '旧原因', evidenceUrl: 'https://example.org', owner: 'ray' }
  for (const note of ['', '  ', '内\0容', '甲'.repeat(2001)]) {
    assert.throws(() => actionBody('GUIDANCE', task, { ...fields, note }), /协调意见/)
  }
  for (const note of ['核', '请与数据组核对字段', '甲'.repeat(2000)]) {
    assert.deepEqual(actionBody('GUIDANCE', task, { ...fields, note: ' ' + note + ' ' }),
      { action: 'GUIDANCE', version: 8, confirmed: true, note })
  }
})
