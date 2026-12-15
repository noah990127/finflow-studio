import test from 'node:test'
import assert from 'node:assert/strict'
import { appendIssue, finalOutput, compareFigures, figureSummary, pendingCrewWrite, prepareCrewRun, stageStatus } from '../src/domain/agentCrewRun.ts'

const first = { id: 'a', version: 2, name: '核对', roles: [{ name: '核对', instructions: '只核对原文' }] }
const last = { ...first, id: 'b', name: '整理' }
const busy = { status: 'RUNNING', completed: 1, total: 2, outputs: ['部分结果'], crew: { roles: [{}, {}] } }

test('only ordered versioned references and reviewed text go to inference', () => {
  assert.deepEqual(prepareCrewRun([last, first], '  核对用量\n  '), {
    members: [{ id: 'b', version: 2 }, { id: 'a', version: 2 }], input: '核对用量',
  })
  for (const members of [[], [first, first], [{ ...last, version: 0 }],
    Array.from({ length: 6 }, (_, i) => ({ ...first, id: String(i) }))]) {
    assert.equal(prepareCrewRun(members, '整理'), undefined)
  }
  for (const input of ['   ', '文\0字', '甲'.repeat(12001)]) assert.equal(prepareCrewRun([first], input), undefined)
  assert.equal(prepareCrewRun([first], '乙'.repeat(12000)).input.length, 12000)
})

test('a stopped or failed member leaves preceding work intact without reporting a final output', () => {
  const failed = { ...busy, status: 'FAILED' }
  const canceled = { ...busy, status: 'CANCELED' }
  assert.equal(stageStatus(failed, 0), '已完成')
  assert.equal(stageStatus(failed, 1), '未完成')
  assert.equal(stageStatus(canceled, 1), '未执行')
  assert.equal(stageStatus(busy, 1), '处理中')
  assert.equal(stageStatus({ ...busy, completed: 0 }, 1), '等待中')
  const done = { ...busy, status: 'SUCCEEDED', completed: 2 }
  for (const item of [undefined, busy, failed, canceled, done, { ...done, outputs: ['a', ' '] }]) {
    assert.equal(finalOutput(item), '')
  }
  assert.equal(finalOutput({ ...done, outputs: ['依据', '最终结果'] }), '最终结果')
})

test('appending protects the existing draft, counts the separator and detects duplicate inserts', () => {
  assert.equal(appendIssue('', 'a'.repeat(60000)), '')
  assert.equal(appendIssue('a'.repeat(59997), 'b'), '')
  assert.match(appendIssue('a'.repeat(59998), 'b'), /60000/)
  assert.match(appendIssue('摘要\n\n结果', '结果'), /已在/)
  assert.match(appendIssue('结果', '结果'), /已在/)
})

test('ambiguous posts reuse one id until acknowledged and stale acknowledgements cannot clear newer retries', () => {
  let next = 0
  const keys = pendingCrewWrite(() => 'id-' + ++next)
  const start = { action: 'start', command: prepareCrewRun([first, last], '整理') }
  assert.equal(keys.id(start), 'id-1')
  assert.equal(keys.id({ ...start }), 'id-1')
  const retry = { action: 'retry', path: 'prior' }
  assert.equal(keys.id(retry), 'id-2')
  keys.acknowledge('id-1')
  assert.equal(keys.id(retry), 'id-2')
  keys.acknowledge('id-2')
  assert.equal(keys.id(retry), 'id-3')
})

test('new numbers prompt review without flagging list markers, width or thousands formatting', () => {
  const newFigures = (input, output) => compareFigures(input, output).added
  assert.deepEqual(newFigures('已复核 4 份，另有 2 份', '1. 已复核４份\n2. 另有2份\n共6份。总计6份'), ['6份'])
  assert.deepEqual(newFigures('预算 3,200 元，实际 7.5％', '预算3200元，实际 7.5%'), [])
  assert.deepEqual(newFigures('减少 3 万元', '减少3亿元，增幅 -2.5%'), ['3亿元', '-2.5%'])
  assert.deepEqual(newFigures('2026年11月12日', '2026年12月12日'), ['12月'])
  assert.deepEqual(newFigures('12人', '2人已参与。另有 5 人'), ['2人', '5人'])
})

test('show omissions even when the remaining figures are correct and keep reviews compact', () => {
  assert.deepEqual(compareFigures('已核对 4 份，另有 2 份', '剩余2份'), { added: [], omitted: ['4份'] })
  assert.deepEqual(compareFigures('计划 3 万元', '计划3亿元'), { added: ['3亿元'], omitted: ['3万元'] })
  assert.deepEqual(compareFigures('总额100元', '总额 100 元'), { added: [], omitted: [] })
  assert.equal(figureSummary(['10%', '20%', '30%', '40%', '50%']), '10%、20%、30%、40% 等 5 项')
  assert.ok(figureSummary(['1'.repeat(4000)]).length <= 24)
})
