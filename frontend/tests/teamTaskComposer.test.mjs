import { test } from 'node:test'
import assert from 'node:assert/strict'
import { deadlineOptions, dispatchMissing, taskForm } from '../src/teamops/taskComposer.ts'
import { toInstant } from '../src/teamops/formSupport.ts'

test('review preserves the extracted assignment, due time and criteria for a single instruction', () => {
  const item = { title: '交付报表', owner: 'lin', dueAt: '2030-11-16T07:00:00.000Z', criteria: '数据已复核', reason: '请核对分工' }
  const form = taskForm('lei', item)
  assert.equal(form.owner, 'lin')
  assert.equal(form.reviewer, 'lei')
  assert.equal(form.criteria, item.criteria)
  assert.equal(toInstant(form.due), item.dueAt)
  assert.equal(form.reason, item.reason)
  assert.deepEqual(dispatchMissing(form), [])
})

test('no assignee, due date or acceptance test is inferred from free text', () => {
  const form = taskForm('lei', { title: '交付报表', description: '负责人待定', criteria: ' ' })
  assert.equal(form.owner, '')
  assert.deepEqual(dispatchMissing(form), ['截止时间', '验收标准'])
  form.due = '2030-04-05T18:00'
  form.criteria = '逐项对账'
  assert.deepEqual(dispatchMissing(form), []) // Can register an unassigned task.
})

test('draft adjustments preserve the reviewer and do not mutate stored relationships', () => {
  const draft = { version: 3, reviewer: 'mei', collaborators: ['ana'], dependencyIds: ['t1'] }
  const form = taskForm('lei', draft)
  assert.equal(form.reviewer, 'mei')
  form.collaborators.pop()
  form.dependencyIds.push('t2')
  assert.deepEqual(draft.collaborators, ['ana'])
  assert.deepEqual(draft.dependencyIds, ['t1'])
})

test('deadline choices use future local calendar dates even at year end', () => {
  assert.deepEqual(deadlineOptions(new Date(2030, 11, 31, 17, 59)).map(d => d.value), ['2030-12-31T18:00', '2031-01-01T18:00'])
  assert.deepEqual(deadlineOptions(new Date(2030, 11, 31, 18)).map(d => d.value), ['2031-01-01T18:00'])
})

test('editing an extracted criterion never leaves its exact old duplicate in free text', () => {
  const title = '请陈静明天下午3点前交付报表'
  const item = { title, criteria: '数据已复核', description: title + '，验收标准：数据已复核。' }
  assert.equal(taskForm('lead', item).description, '')
  const extra = { ...item, description: item.description + '注意版本号。' }
  assert.equal(taskForm('lead', extra).description, extra.description)
  assert.equal(taskForm('lead', { ...item, version: 1 }).description, item.description)
})
