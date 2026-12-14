import test from 'node:test'
import assert from 'node:assert/strict'
import { personalDestination, personalPrompt, sessionTaskKey } from '../src/teamops/personal.ts'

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
