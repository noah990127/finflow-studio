import { test } from 'node:test'
import assert from 'node:assert/strict'
import { actionBody, newAction } from '../src/teamops/formSupport.ts'
import { memberActions, openDraft, saveDraft } from '../src/teamops/taskActionDraft.ts'

const task = { owner: 'chen', reviewer: 'li', version: 7, progress: 25 }
const update = { ...newAction(60), note: '已复核大部分记录，待确认差异', evidenceUrl: 'https://example.org/result',
  nextStep: '安排核对', eta: '2030-05-03T09:00' }
const history = [{ actor: task.owner, action: 'PROGRESS', note: '上一周进展', evidenceUrl: 'https://example.org/old' }]
const open = (id, drafts, entries = history) => openDraft(id, task.progress, drafts, entries, task.owner).fields

test('draft choices stay within the actions granted to an owner, collaborator or reviewer', () => {
  assert.deepEqual(memberActions(['BLOCK', 'PROGRESS', 'EXTEND', 'SUBMIT']), ['PROGRESS', 'SUBMIT', 'BLOCK'])
  assert.deepEqual(memberActions(['PROGRESS', 'HANDOVER']), ['PROGRESS'])
  assert.deepEqual(memberActions(['ACCEPT', 'RETURN']), [])
})

test('switching drafts carries only relevant edits, never sends a progress update with another action', () => {
  const drafts = new Map([['PROGRESS', saveDraft(update, false, '')]])
  const block = open('BLOCK', drafts)
  assert.deepEqual(actionBody('BLOCK', task, block), { action: 'BLOCK', version: 7, confirmed: true, reason: update.note })
  const submit = open('SUBMIT', drafts)
  assert.deepEqual(actionBody('SUBMIT', task, submit), {
    action: 'SUBMIT', version: 7, confirmed: true, note: update.note, evidenceUrl: update.evidenceUrl,
  })
  block.reason = '请协调核对'
  submit.note = '已复核所有记录'
  drafts.set('BLOCK', saveDraft(block, false, ''))
  drafts.set('SUBMIT', saveDraft(submit, false, ''))
  assert.deepEqual(open('PROGRESS', drafts), update)
  assert.equal(open('BLOCK', drafts).reason, block.reason)
  assert.equal(open('SUBMIT', drafts).note, submit.note)
})

test('private attachment captions, hidden links and consent cannot stand in for new evidence', () => {
  const drafts = new Map([['PROGRESS', saveDraft(update, true, update.note)]])
  assert.equal(open('BLOCK', drafts).reason, '')
  assert.equal(open('PROGRESS', drafts).note, '')
  assert.deepEqual(open('SUBMIT', drafts), newAction(task.progress))
  drafts.set('PROGRESS', saveDraft(update, true, '自动说明'))
  const submit = open('SUBMIT', drafts)
  assert.equal(submit.note, update.note)
  assert.throws(() => actionBody('SUBMIT', task, submit), /无需交付物/)
})

test('a fresh submission may use only the current owner’s most recent relevant progress', () => {
  const drafts = new Map()
  assert.equal(open('SUBMIT', drafts).note, history[0].note)
  assert.equal(open('SUBMIT', drafts).evidenceUrl, history[0].evidenceUrl)
  for (const changed of [{ action: 'RETURN' }, { action: 'SUBMIT' }, { action: 'ASSIGN' },
    { actor: 'teammate' }, { attachment: { version: 1 } }]) {
    assert.deepEqual(open('SUBMIT', drafts, [{ ...history[0], ...changed }, ...history]), newAction(task.progress))
  }
})

test('only a rejected claim can be reassigned to the same owner, still requiring a reason and independent reviewer', () => {
  const rejected = { ...task, status: 'REJECTED_CLAIM' }
  const fields = { ...newAction(0), owner: task.owner, reason: '排期已协调' }
  assert.deepEqual(actionBody('ASSIGN', rejected, fields),
    { action: 'ASSIGN', confirmed: true, owner: task.owner, reason: fields.reason, version: 7 })
  for (const status of [undefined, 'PENDING_CLAIM', 'IN_PROGRESS', 'BLOCKED']) {
    assert.throws(() => actionBody('ASSIGN', { ...task, status }, fields), /新的负责人/)
  }
  assert.throws(() => actionBody('ASSIGN', rejected, { ...fields, reason: ' ' }), /原因/)
  assert.throws(() => actionBody('ASSIGN', rejected, { ...fields, owner: task.reviewer }), /验收人/)
})
