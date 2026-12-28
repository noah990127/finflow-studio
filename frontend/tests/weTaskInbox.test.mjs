import assert from 'node:assert/strict'
import test from 'node:test'
import { automaticWeTask, canAssociate, canDeliver } from '../src/teamops/connectors.ts'
import { myWeTaskLookup, workQuestion } from '../src/teamops/assistantQuery.ts'
import { automationBusy, automationChoice, automationLabel, inboxBadge, sourceIssue, useWeTaskInbox, weTaskHref } from '../src/teamops/weTaskInbox.ts'

const team = { counts: { ALL: 3, CLAIM: 2 }, decisions: { total: 1 }, items: [{ title: '私有工作' }] }
const external = { enabled: true, total: 41, items: [{ tenantName: '内部组织', title: '机密事项' }], sources: [{ state: 'READY' }] }

test('automatic dispatch is a per-organization choice and can still be paused on loss of access', () => {
  const source = { tenantId: 'org', state: 'READY', automatic: false, memberCount: 2, tenantName: '私有名称' }
  assert.deepEqual(automationChoice(source), { tenantId: 'org', enabled: true, confirmed: true })
  for (const invalid of [{ tenantId: '' }, { automatic: undefined }, { memberCount: 0 }, { state: 'UNMAPPED' },
    { state: 'LOGIN_REQUIRED' }, { state: 'MISMATCH' }]) assert.equal(automationChoice({ ...source, ...invalid }), undefined)
  assert.deepEqual(automationChoice({ ...source, automatic: true, memberCount: 0, state: 'UNAVAILABLE' }),
    { tenantId: 'org', enabled: false, confirmed: true })
})

test('review pagination preserves the total badge, clamps after submission and resets across accounts', async () => {
  const reads = []
  const feed = useWeTaskInbox(async params => {
    reads.push(params)
    return params.reviewOnly ? { ...external, reviews: 1, total: 1, allTotal: 41 } : external
  })
  await feed.load(2, false, true)
  assert.equal(feed.page.value, 1)
  assert.equal(feed.reviewOnly.value, true)
  assert.deepEqual(inboxBadge(team, false, feed.data.value, false),
    { count: 45, hint: 'AI 成果待审核 1 项', enabled: true })
  await feed.load(1, true)
  assert.deepEqual(reads.map(r => [r.page, r.reviewOnly, r.refresh]), [[2,true,false],[1,true,false],[1,true,true]])
  feed.reset()
  assert.equal(feed.reviewOnly.value, false)
  await feed.load()
  assert.equal('reviewOnly' in reads.at(-1), false)
  feed.pause()
})

test('only a visible automatic queue polls faster and never forces a provider refresh', async t => {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  const reads = []
  let visible = true
  const feed = useWeTaskInbox(async params => {
    reads.push(params)
    return { ...external, items: [{ automation: { state: reads.length === 1 ? 'RUNNING' : 'REVIEW' } }],
      sources: [{ state: 'READY', automatic: true }] }
  }, () => visible)
  await feed.load()
  t.mock.timers.tick(5000)
  await Promise.resolve()
  assert.equal(reads.length, 2)
  visible = false
  t.mock.timers.tick(15000)
  await Promise.resolve()
  assert.equal(reads.length, 3)
  t.mock.timers.tick(59000)
  assert.equal(reads.length, 3)
  assert.equal(reads.every(r => !r.refresh), true)
  feed.pause()
  for (const state of ['ROUTING', 'QUEUED', 'RUNNING', 'SUBMITTING']) assert.ok(automationBusy({ state }))
  for (const state of ['STOPPED', 'MANUAL', 'SUBMITTED', 'REVIEW']) assert.equal(automationBusy({ state }), false)
  assert.equal(automationLabel({ state: 'REVIEW', memberName: '复核员' }), '复核员 · 成果待审核')
})

test('badge uses the server-deduplicated total across pages and preserves usable partial results', () => {
  assert.deepEqual(inboxBadge(team, false, external, false), { count: 45, hint: '1 项决策', enabled: true })
  assert.deepEqual(inboxBadge(undefined, false, external, false), { count: 41, hint: 'WeTask 41 项', enabled: true })
  assert.deepEqual(inboxBadge(team, false, undefined, true), { count: 4, hint: 'WeTask 待重试', enabled: true })
  assert.deepEqual(inboxBadge(team, true, external, false), { count: 41, hint: '团队待办待重试', enabled: true })
  const partial = { ...external, sources: [...external.sources, { state: 'MISMATCH', tenantName: '其他组织' }] }
  assert.deepEqual(inboxBadge(team, false, partial, false), { count: 45, hint: 'WeTask 待重试', enabled: true })
  assert.equal(inboxBadge(undefined, false, { ...external, total: 0 }, false).enabled, true)
  assert.equal(inboxBadge(undefined, false, { ...external, enabled: false, total: 0 }, false).enabled, false)
  assert.equal(inboxBadge(undefined, true, undefined, true).count, null)
})

test('checking and ready sources poll independently of team revisions and stop on hide', async t => {
  t.mock.timers.enable({ apis: ['setTimeout'] })
  const reads = []
  const feed = useWeTaskInbox(async params => {
    reads.push(params)
    return reads.length === 1 ? { ...external, sources: [...external.sources, { state: 'CHECKING' }] } : external
  })
  await feed.load()
  assert.deepEqual(reads, [{ page: 1, size: 20, refresh: false }])
  t.mock.timers.tick(1999)
  assert.equal(reads.length, 1)
  t.mock.timers.tick(1)
  await Promise.resolve()
  assert.equal(reads.length, 2)
  t.mock.timers.tick(59999)
  assert.equal(reads.length, 2)
  t.mock.timers.tick(1)
  await Promise.resolve()
  assert.equal(reads.length, 3)
  feed.pause()
  t.mock.timers.tick(120000)
  assert.equal(reads.length, 3)
})

test('manual retries force a refresh, paging reuses the snapshot and clamps a shrinking list', async () => {
  const reads = []
  const feed = useWeTaskInbox(async params => {
    reads.push(params)
    if (reads.length === 1) throw new Error('offline')
    return reads.length === 2 ? external : { ...external, total: 21 }
  })
  await feed.load()
  assert.equal(feed.failed.value, true)
  await feed.load(1, true)
  assert.equal(feed.failed.value, false)
  await feed.load(3)
  assert.deepEqual(reads.map(p => [p.page, p.refresh]), [[1, false], [1, true], [3, false], [2, false]])
  assert.equal(feed.page.value, 2)
  feed.pause()
})

test('late responses cannot overwrite a new page or restore another account or tenant', async () => {
  const reads = []
  const feed = useWeTaskInbox(() => new Promise(resolve => reads.push(resolve)))
  const first = feed.load()
  const second = feed.load(2)
  reads[1](external)
  await second
  reads[0]({ ...external, total: 0 })
  await first
  assert.equal(feed.data.value.total, 41)
  assert.equal(feed.page.value, 2)
  const old = feed.load()
  feed.reset()
  reads[2](external)
  await old
  assert.equal(feed.data.value, undefined)
  assert.equal(feed.page.value, 1)
  assert.equal(feed.loading.value, false)
})

test('disabled installations and older sites perform only the initial check', async () => {
  for (const status of [0, 404, 405]) {
    let reads = 0
    const feed = useWeTaskInbox(async () => {
      reads++
      if (status) throw { status }
      return { enabled: false, total: 0, sources: [], items: [] }
    })
    await feed.load()
    await feed.load()
    assert.equal(reads, 1)
    assert.equal(feed.failed.value, false)
  }
})

test('only explicit personal WeTask reads request a private feed in assistant answers', () => {
  for (const q of ['我的 WeTask 待办', '我在 WeTask 里有哪些待办？', '查看我的 WeTask 工单', '我有哪些 WeTask 任务', 'list my WeTask issues']) {
    assert.equal(myWeTaskLookup(q), true, q)
    assert.equal(workQuestion(q), true, q)
  }
  for (const q of ['查一下团队的 WeTask 待办', '发给别人我的 WeTask 待办', '我的 WeTask 项目', '我有哪些待办', '不要查我的 WeTask 任务'])
    assert.equal(myWeTaskLookup(q), false, q)
})

test('unsafe links fall back to a copyable number and source errors suggest a recovery', () => {
  assert.equal(weTaskHref('https://tasks.example/team/WT-1'), 'https://tasks.example/team/WT-1')
  for (const url of ['', '/local', '//example.org', 'javascript:alert(1)', 'http://example.org', 'https://user:pass@example.org'])
    assert.equal(weTaskHref(url), undefined)
  assert.equal(sourceIssue('READY'), '')
  assert.equal(sourceIssue('CHECKING'), '')
  for (const state of ['LOGIN_REQUIRED', 'MISMATCH', 'UNMAPPED', 'UNAVAILABLE']) assert.match(sourceIssue(state), /重试/)
})

test('only active WeTask bindings enable automatic creation, only old unattempted tasks allow linking', () => {
  const board = { enabled: true, sources: { current: 'MANAGED', old: 'LEGACY', deleted: 'REMOVED' } }
  for (const project of ['current', 'old']) assert.equal(automaticWeTask(board, project), true)
  for (const project of ['', 'local', 'deleted']) assert.equal(automaticWeTask(board, project), false)
  assert.equal(automaticWeTask({ ...board, enabled: false }, 'current'), false)
  const progress = { canLink: true, linked: false, needsReconciliation: false }
  const preview = { canSend: true, version: 4, fingerprint: 'preview-v4', state: 'READY' }
  assert.equal(canAssociate(preview, progress, true), true)
  for (const state of ['FAILED', 'CANCELLED', 'QUEUED', 'LEASED', 'UNCERTAIN', 'SENT', 'LINKED', 'UNAVAILABLE']) {
    const current = { ...preview, state }
    assert.equal(canAssociate(current, progress, true), false)
    assert.equal(canDeliver(current, 4), ['FAILED','CANCELLED'].includes(state))
    assert.equal(canDeliver({ ...current, canSend: false }, 4), false)
  }
})
