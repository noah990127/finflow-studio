import { test } from 'node:test'
import assert from 'node:assert/strict'
import { draftCommand, planningFields, showSource, taskForm } from '../src/teamops/taskComposer.ts'
import { editablePlan } from '../src/teamops/projectPlanning.ts'

test('editing and saving an existing draft never confirms by default', () => {
  const draft = { version: 5, actions: ['CONFIRM', 'SAVE_DRAFT'] }
  const payload = { title: '报表' }
  assert.deepEqual(draftCommand(draft,payload), { action: 'SAVE_DRAFT', version: 5, confirmed: false, draft: payload })
  assert.equal(draftCommand(draft, { ...payload, confirmed: true }).action, 'CONFIRM')
  assert.throws(() => draftCommand({ ...draft, actions: ['CONFIRM'] },payload), /当前版本/)
})

test('scheduled start and source survive reopening without re-submitting origin metadata', () => {
  const task = { version: 2, plannedStartAt: '2030-06-15T14:30:00.000Z', dueAt: '2030-06-16T12:30:00.000Z',
    sourceType: 'email', sourceId: 'mail-1' }
  const form = taskForm('li',task)
  assert.deepEqual(planningFields(form,''), { plannedStartAt: task.plannedStartAt, dueAt: task.dueAt, referenceType: undefined, referenceId: undefined })
  assert.match(showSource(task),/手工登记.*mail-1/)
  assert.throws(() => planningFields({ ...form, start: '2030-06-18T12:00' },''), /不能晚于/)
})

test('manual references accept identifiers but never links, scripts or a missing project', () => {
  const form = { ...taskForm('li'), referenceType: 'integration' }
  assert.equal(planningFields({ ...form, referenceId: ' 流程-1 ' },'').referenceId, '流程-1')
  for (const referenceId of ['', 'https://example.org', '<script>', 'secret\nbody']) {
    assert.throws(() => planningFields({ ...form, referenceId },''), /编号/)
  }
  assert.throws(() => planningFields({ ...form, referenceType: 'project' },''), /关联来源项目/)
})

test('cancelling a plan edit cannot mutate the directory snapshot', () => {
  const source = { ...editablePlan(), unitIds: ['A','B'] }
  const edited = editablePlan(source)
  edited.unitIds.pop()
  assert.deepEqual(source.unitIds, ['A','B'])
})

test('a text-only draft edit retains the original timestamp precision', () => {
  const task = { version: 5, plannedStartAt: '2030-06-15T14:30:12.456Z', dueAt: '2030-06-16T12:30:59.900Z' }
  const saved = planningFields(taskForm('li', task),'',task)
  assert.equal(saved.plannedStartAt, task.plannedStartAt)
  assert.equal(saved.dueAt, task.dueAt)
})
