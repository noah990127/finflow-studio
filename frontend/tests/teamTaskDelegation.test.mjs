import test from 'node:test'
import assert from 'node:assert/strict'
import { mayDelegate, sessionRequest, delegationLabel } from '../src/teamops/taskDelegation.ts'

const task = {
  id: 'q1', owner: 'lin', status: 'IN_PROGRESS', version: 8, actions: ['PROGRESS', 'BLOCK', 'SUBMIT'],
  risks: [], transferPending: false, description: '私有说明', source: '会议记录', reviewer: 'tang',
}

test('only the responsible person with a server grant can delegate', () => {
  const pending = { ...task, status: 'PENDING_CLAIM', actions: ['CLAIM', 'REJECT'] }
  assert.ok(mayDelegate(pending, 'lin'))
  assert.ok(mayDelegate(task, 'lin'))
  assert.ok(mayDelegate({ ...task, status: 'RETURNED_FOR_REVISION' }, 'lin'))
  // Dependencies affect final submission, but a private working copy is still useful.
  assert.ok(mayDelegate({ ...task, risks: ['DEPENDENCY'] }, 'lin'))
  for (const actor of ['', 'boss', 'tang', 'colleague']) {
    assert.ok(!mayDelegate(task, actor))
    assert.ok(!mayDelegate(pending, actor))
  }
  for (const patch of [
    { actions: ['PROGRESS'] }, { actions: ['SUBMIT'] }, { actions: ['CLAIM'] }, { status: 'SUBMITTED' },
    { transferPending: true }, { risks: ['TEAM_INACTIVE'] }, { risks: ['OWNER_INACTIVE'] },
    { status: 'BLOCKED' }, { status: 'CANCELLED' }, { status: 'ACCEPTED' },
  ]) assert.ok(!mayDelegate({ ...task, ...patch }, 'lin'))
})

test('opening a task workspace references the current version without sending content or authorization', () => {
  assert.deepEqual(sessionRequest('org', task), { tenantId: 'org', taskId: 'q1', version: 8 })
  assert.deepEqual(sessionRequest('org', { ...task, projectId: 'team' }, 'personal'), {
    tenantId: 'org', taskId: 'q1', version: 8, projectId: 'personal',
  })
  assert.deepEqual(sessionRequest('org', task, ''), { tenantId: 'org', taskId: 'q1', version: 8 })
})

test('separate execution, review and submission from human acceptance, even after a task changes', () => {
  const run = { status: 'SUCCEEDED', completed: 2, total: 2, hasArtifact: true, taskVersion: 8 }
  assert.equal(delegationLabel({ ...run, status: 'RUNNING', completed: 1 }, 8), 'AI 执行中 · 1/2')
  assert.equal(delegationLabel(run, 8), 'AI 成果待核对')
  assert.equal(delegationLabel(run, 9), '查看上次委派')
  assert.equal(delegationLabel({ ...run, status: 'FAILED' }, 8), 'AI 执行中断')
  assert.equal(delegationLabel({ ...run, status: 'CANCELED' }, 8), 'AI 已停止')
  assert.equal(delegationLabel({ ...run, submitted: true }, 9), 'AI 已提交成果')
})
