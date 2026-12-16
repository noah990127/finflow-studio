import { test } from 'node:test'
import assert from 'node:assert/strict'
import { canDocument, cycleTime, firstPassRate, methodCommand, methodSource, outline, playbookSeed, playbookTask, reuseText } from '../src/teamops/playbooks.ts'

test('method quality uses accepted deliveries and avoids overstating success', () => {
  assert.equal(firstPassRate({ accepted: 4, firstPass: 4 }), '')
  assert.equal(firstPassRate({ accepted: 5, firstPass: 4, tasks: 20 }), '80%')
  assert.equal(firstPassRate({ accepted: 6, firstPass: 0 }), '0%')
  assert.equal(firstPassRate({ accepted: 4000, firstPass: 3999 }), '超过 99.9%')
  assert.equal(firstPassRate({ accepted: 6, firstPass: 6 }), '100%')
})

const content = { title: '核对', scenario: '交接', steps: '比对版本号', checks: '一致', pitfalls: '' }
const draft = {
  taskId: 't1', taskVersion: 8, projectId: 'private', submitted: '原文', baseVersion: 3,
  canPublish: false, latest: { state: 'RETURNED', feedback: '私有意见' },
}

test('only project managers and owners can document an accepted project task', () => {
  const directory = { managedProjects: ['p'] }
  const task = { owner: 'a', projectId: 'p', status: 'ACCEPTED' }
  assert.equal(canDocument(task, directory, 'b'), true)
  assert.equal(canDocument({ ...task, projectId: 'other' }, directory, 'a'), true)
  assert.equal(canDocument({ ...task, projectId: 'other' }, directory, 'b'), false)
  assert.equal(canDocument({ ...task, projectId: '' }, directory, 'a'), false)
  assert.equal(canDocument({ ...task, status: 'SUBMITTED' }, directory, 'a'), false)
})

test('submission preview is never part of the write, revision and consent are required', () => {
  assert.deepEqual(methodCommand(draft, { ...content, raw: '不分享' }, 60, true),
    { taskId: 't1', taskVersion: 8, baseVersion: 3, content, validDays: 60, publish: false, confirmed: true })
  assert.throws(() => methodCommand(draft, content, 90, false))
  assert.throws(() => methodCommand({ ...draft, latest: { state: 'PENDING' } }, content, 60, true))
  assert.throws(() => methodCommand(draft, { ...content, steps: ' ' }, 60, true))
  for (const days of [0, -1, NaN, 1.5, 366]) assert.throws(() => methodCommand(draft, content, days, true))
})

test('extraction skips sensitive lines and copied instructions never contain evidence or private metadata', () => {
  assert.equal(outline('对齐列名； 复核\nhttps://a.example.org\n13800000000\ntoken=sensitive\n机密\na@b.c'), '对齐列名\n复核')
  const book = { ...draft, content, state: 'PUBLISHED', expiresAt: '2030-01-01T00:00:00Z' }
  const now = Date.parse('2029-01-01T00:00:00Z')
  for (const action of ['TASK', 'AGENT']) {
    const text = reuseText(book, action, now)
    assert.match(text, /比对版本号/)
    assert.doesNotMatch(text, /private|原文|私有意见|t1/)
    assert.throws(() => reuseText(book, action, Date.parse(book.expiresAt)))
    assert.throws(() => reuseText({ ...book, state: 'WITHDRAWN' }, action, now))
  }
})

test('task fields are populated directly without guessing labels in the steps', () => {
  const book = {
    ...draft, state: 'PUBLISHED', expiresAt: '2030-01-01T00:00:00Z',
    content: { ...content, steps: '比对\n验收标准 旧版仅参考', pitfalls: '核对期间', owner: 'bad' },
  }
  assert.deepEqual(playbookTask(book, Date.parse('2029-01-01T00:00:00Z')), {
    title: '核对', description: '适用场景 交接\n操作步骤\n比对\n验收标准 旧版仅参考\n注意事项 核对期间', criteria: '一致',
  })
  assert.throws(() => playbookTask(book, Date.parse(book.expiresAt)))
})

test('only an explicit prefill binds a project and edition, and no receipt leaks into assistant text', () => {
  const now = Date.parse('2029-01-01T00:00:00Z')
  const item = { ...draft, content, state: 'PUBLISHED', expiresAt: '2030-01-01T00:00:00Z', version: 2 }
  assert.throws(() => playbookSeed(item, now), /预填/)
  const filled = { ...item, prefillId: 'one-use-receipt' }
  const seed = playbookSeed(filled, now)
  assert.deepEqual(methodSource(seed, item.projectId), { referenceType: 'playbook', referenceId: 'one-use-receipt:2' })
  assert.throws(() => methodSource(seed, 'other'), /项目/)
  assert.throws(() => playbookSeed(filled, Date.parse(filled.expiresAt)), /失效/)
  assert.doesNotMatch(JSON.stringify(seed), /原文|私有意见|t1/)
  assert.doesNotMatch(reuseText(filled, 'AGENT', now), /receipt|private/)
})

test('cycle time distinguishes missing samples from short completed tasks', () => {
  assert.equal(cycleTime(null), '暂无数据')
  assert.equal(cycleTime(0), '不足 1 分钟')
  assert.equal(cycleTime(420), '7 分钟')
  assert.equal(cycleTime(5400), '1.5 小时')
  assert.equal(cycleTime(129600), '1.5 天')
})
