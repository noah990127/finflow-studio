import { test } from 'node:test'
import assert from 'node:assert/strict'
import { deadlineOptions, dispatchMissing, needsDutyProject, taskForm } from '../src/teamops/taskComposer.ts'
import { toInstant } from '../src/teamops/formSupport.ts'
import { isDraftRequest } from '../src/teamops/brief.ts'

test('project duties require a project and a separate choice for each deliverable', () => {
  const request = '让项目中负责接口开发的同事下周三前完成接口联调，周五前提交测试报告，存在资源问题及时向我反馈'
  assert.equal(isDraftRequest(request, 'auto', true), true)
  assert.equal(isDraftRequest(request, 'auto', false), false)
  assert.equal(needsDutyProject(request), true)
  assert.equal(needsDutyProject('请负责采购的同事明天提交预算'), false)
  const cards = ['接口联调', '测试报告'].map((title,i) => taskForm('lei', {
    title, duty: '接口开发', dueAt: '2026-12-' + (23 + 2*i) + 'T10:00:00.000Z', criteria: '可复核',
  }))
  assert.deepEqual(cards.map(card => card.duty), ['接口开发', '接口开发'])
  assert.notEqual(cards[0].due, cards[1].due)
  assert.deepEqual(dispatchMissing(cards[0]), ['负责人'])
  cards[0].owner = 'lin'
  assert.deepEqual(dispatchMissing(cards[0]), [])
  assert.equal(cards[1].owner, '')
  assert.deepEqual(dispatchMissing(cards[1]), ['负责人'])
})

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
