import test from 'node:test'
import assert from 'node:assert/strict'
import { reportRequest } from '../src/teamops/brief.ts'
import { factId, factLink, factState, personLabel, summary } from '../src/teamops/publications.ts'

test('only explicit digest and workspace search commands open the report surface', () => {
  assert.deepEqual(reportRequest('生成综合日报'), { days: 1, q: '' })
  assert.deepEqual(reportRequest('请查看团队综合周报。'), { days: 7, q: '' })
  assert.deepEqual(reportRequest('搜索团队资料：余额差异'), { days: 0, q: '余额差异' })
  for (const text of ['生成周报', '请小王明天给我提交综合简报', '审批综合简报', '搜索团队资料'])
    assert.equal(reportRequest(text), undefined)
})

test('source links preserve tenant and type without including search phrases or report text', () => {
  for (const [kind, route] of Object.entries({ TASK: 'task', MEETING: 'meeting', DECISION: 'decision', OBJECTIVE: 'objectiveProject' })) {
    const fact = { key: { kind, id: 'a&b' }, projectId: 'p/q', detail: 'confidential' }
    assert.equal(factId(fact), kind + '/a&b')
    assert.equal(factLink('org = 1', fact), '#/team?tenant=org+%3D+1&' + route + '=' + (kind === 'OBJECTIVE' ? 'p%2Fq' : 'a%26b'))
  }
})

test('completion and overdue rates share the same formal task denominator', () => {
  assert.equal(summary({ tasks: 0, accepted: 0, overdue: 0 }), '')
  assert.equal(summary({ tasks: 3, accepted: 2, overdue: 1 }), '正式任务 3 项，已验收 2 项（66.7%），当前逾期 1 项（33.3%）')
  assert.equal(factState({key:{kind:'DECISION'}, status:'PENDING'}), '待决策')
  assert.equal(factState({key:{kind:'TASK'}, status:'SUBMITTED'}), '待验收')
  assert.equal(personLabel({username:'owner',displayName:'陈明'}), '陈明 · owner')
})
