import test from 'node:test'
import assert from 'node:assert/strict'
import { personalDestination, personalPrompt, sessionTaskKey, suggestedMethod, withStages, withMethod } from '../src/teamops/personal.ts'

test('handoff creates an explicit allowlisted prompt without copying meeting text, messages or identities', () => {
  const task = { title: '复核收入\n"注释"', criteria: '与报表核对', dueAt: '2030-06-01T11:00:00Z',
    history: ['internal'], description: 'internal', lastNote: 'internal', creator: 'internal', segmentId: 'internal' }
  const result = personalPrompt(task)
  assert.ok(!result.includes('internal'))
  assert.ok(result.includes('复核收入\n> "注释"'))
  assert.ok(result.includes(task.criteria))
  assert.match(result, /截止时间.*2030/)
  assert.ok(result.split('\n').slice(1).every(line => line.startsWith('> ')))
})
test('personal handoff resolves only a tenant and task on the expected route', () => {
  assert.deepEqual(personalDestination('#/personal?tenant=org-a&task=task_2&body=secret'), { tenantId: 'org-a', id: 'task_2' })
  for (const hash of ['#/team?tenant=t&task=a', '#/personal?task=a', '#/personal?tenant=org&task=..%2Fabc']) {
    assert.equal(personalDestination(hash), undefined)
  }
})
test('return links are scoped to principal, personal project and exact conversation', () => {
  const keys = [['a:b','c','d'],['a','b:c','d'],['a','b:c','e'],['x','b:c','d']].map(v => sessionTaskKey(...v))
  assert.equal(new Set(keys).size, keys.length)
})

test('handoff proposes only current same-project published methods and verified stage labels', () => {
  const task = { projectId: 'p', title: '核对项目预算', criteria: '预算与实际成本一致', risks: ['DEPENDENCY'] }
  const method = { projectId: 'p', state: 'PUBLISHED', expiresAt: '2099-01-01T00:00:00Z',
    content: { title: '核对项目预算', scenario: '预算核对', steps: '导入\r数据', checks: '口径一致', pitfalls: '' },
    author: 'hidden', taskId: 'hidden' }
  const others = [{ ...method, projectId: 'other' }, { ...method, state: 'PENDING' },
    { ...method, expiresAt: '2020-01-01T00:00:00Z' }]
  assert.equal(suggestedMethod(task, others), undefined)
  assert.equal(suggestedMethod(task, [method, ...others]), method)
  assert.match(personalPrompt(task), /并行/)
  assert.match(personalPrompt({ ...task, risks: [], status: 'RETURNED_FOR_REVISION' }), /修订/)
  const lines = withMethod(method) + '\n' + withStages({ stages: [
    { title: '样例\n核对', weight: 40, status: 'VERIFIED', evidenceId: 'hidden', reason: 'hidden' },
    { title: '修订', weight: 60, status: 'SUBMITTED' }], evidence: ['hidden'] })
  assert.ok(lines.split('\n').every(line => line.startsWith('> ')))
  assert.ok(!lines.includes('hidden'))
  assert.match(lines, /已核验 · 40%/)
  assert.match(lines, /待核验 · 60%/)
})
