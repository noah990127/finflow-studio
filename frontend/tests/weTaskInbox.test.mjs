import assert from 'node:assert/strict'
import test from 'node:test'
import { automaticWeTask, canAssociate, canDeliver } from '../src/teamops/connectors.ts'
import { myWeTaskLookup, workQuestion } from '../src/teamops/assistantQuery.ts'
import { grantedTools, readGrant, validBrowserPage, grantCommand, automationBusy, automationChoice, automationLabel, inboxBadge, sourceIssue, useWeTaskInbox, weTaskHref } from '../src/teamops/weTaskInbox.ts'

const grantRevision = 'a'.repeat(64)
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

test('per-organization read grants keep inactive permissions and private metadata out of the request', () => {
  const source = { tenantId: 'a', tenantName: '秘密', state: 'READY', automatic: false, memberCount: 2, tools: [] }
  const initial = readGrant({ ...source, tools: ['MAIL', 'BROWSER'], browserUrl: 'https://hidden.test/report' })
  assert.deepEqual(initial, { tools: [], browserUrl: '' })
  assert.deepEqual(grantCommand(source, initial), { tenantId: 'a', enabled: true, confirmed: true, tools: [] })
  assert.equal(grantCommand({ ...source, tools: undefined }, initial), undefined)
  const current = { ...source, grantRevision, automatic: true, tools: ['MINUTES', 'BROWSER'], browserUrl: 'https://portal.test/dashboard' }
  assert.deepEqual(grantCommand(current, readGrant(current)), {
    tenantId: 'a', enabled: true, confirmed: true, grantRevision, tools: ['MINUTES', 'BROWSER'], browserUrl: current.browserUrl,
  })
  assert.deepEqual(grantCommand(current, { tools: ['WETASK', 'MAIL'], browserUrl: current.browserUrl }),
    { tenantId: 'a', enabled: true, confirmed: true, grantRevision, tools: ['MAIL', 'WETASK'] })
  for (const tools of [['UNKNOWN'], ['WETASK', 'WETASK'], ['BROWSER']])
    assert.equal(grantCommand(source, { tools, browserUrl: '' }), undefined)
  assert.equal(grantCommand({ ...source, state: 'MISMATCH' }, initial), undefined)
  assert.deepEqual(grantedTools(['unexpected', 'MAIL', 'MAIL']).map(t => t.key), ['MAIL'])
  assert.deepEqual(automationChoice(current), { tenantId: 'a', enabled: false, confirmed: true })
})

test('an old snapshot can only enable ticket-only work or pause, never restore a permission', () => {
  const source = { tenantId: 'org', state: 'READY', automatic: false, memberCount: 1, tools: [] }
  const edited = { tools: ['MAIL'], browserUrl: '', grantRevision: 'b'.repeat(64) }
  for (const stale of [undefined, null, '', 'invalid']) {
    assert.equal(grantCommand({ ...source, grantRevision: stale }, edited), undefined)
    assert.equal(grantCommand({ ...source, automatic: true, grantRevision: stale, tools: ['MAIL'] },
      { tools: [], browserUrl: '' }), undefined)
  }
  assert.deepEqual(grantCommand({ ...source, grantRevision }, edited),
    { tenantId: 'org', enabled: true, confirmed: true, tools: ['MAIL'], grantRevision })
  assert.deepEqual(grantCommand({ ...source, grantRevision }, { tools: [], browserUrl: '' }),
    { tenantId: 'org', enabled: true, confirmed: true, tools: [], grantRevision })
  assert.deepEqual(automationChoice({ ...source, automatic: true, grantRevision, tools: ['MAIL'] }),
    { tenantId: 'org', enabled: false, confirmed: true })
})

test('local browser grants require one scoped URL and submission never implies form access', () => {
  const source = { tenantId: 'org', state: 'READY', automatic: true, memberCount: 2, tools: [], grantRevision }
  const browserUrl = 'https://portal.test/report'
  for (const tools of [['BROWSER_DOWNLOAD'], ['BROWSER_FORM'], ['BROWSER_FORM','BROWSER_SUBMIT'],
    ['BROWSER_INTERACT'], ['BROWSER_INTERACT','BROWSER_UPLOAD'], ['BROWSER_FORM','BROWSER_INTERACT'],
    ['BROWSER','BROWSER_DOWNLOAD','BROWSER_FORM','BROWSER_SUBMIT','BROWSER_INTERACT','BROWSER_UPLOAD'],
    ['BROWSER','BROWSER_DOWNLOAD','BROWSER_FORM','BROWSER_SUBMIT']]) {
    assert.deepEqual(readGrant({ ...source, tools, browserUrl }), { tools, browserUrl })
    assert.deepEqual(grantCommand(source, { tools, browserUrl }),
      { tenantId: 'org', enabled: true, confirmed: true, grantRevision, tools, browserUrl })
    assert.equal(grantCommand(source, { tools, browserUrl: '' }), undefined)
    assert.equal(grantCommand(source, { tools, browserUrl: 'https://portal.test/logout' }), undefined)
  }
  for (const tools of [['BROWSER_SUBMIT'], ['BROWSER', 'BROWSER_SUBMIT'], ['BROWSER_DOWNLOAD', 'BROWSER_SUBMIT'],
    ['BROWSER_UPLOAD'], ['BROWSER','BROWSER_UPLOAD'], ['BROWSER_INTERACT','BROWSER_SUBMIT'], ['BROWSER_FORM','BROWSER_SUBMIT','BROWSER_UPLOAD']])
    assert.equal(grantCommand(source, { tools, browserUrl }), undefined)
  assert.equal(automationLabel({ state: 'REVIEW', format: 'xlsx', formats: ['xlsx','pptx','unknown'] }),
    '成果待审核 · Excel、PPT')
})

test('only one complete credential-free HTTPS page can be approved for the local browser', () => {
  for (const url of ['https://corp.test', 'https://intranet.test:8443/report/123', 'https://h.corp.test/A-1_x.~', ' https://corp.test/stats/ '])
    assert.equal(validBrowserPage(url), true, url)
  for (const url of ['', 'http://corp', 'file:///tmp/log', 'javascript:alert(1)', '/local', '//corp',
    'https://user@example.org/', 'https://user:pass@site', 'https://@site', 'https://*.site', 'https://site/*',
    'https://site/?token', 'https://site/#main', 'https://site/?', 'https://site/#', 'https://site/\nx',
    'https://one.test https://two.test', 'https://site\\path', 'https:///site',
    'https://localhost/', 'https://127.0.0.1/', 'https://host.1a/', 'https://host.test:/', 'https://host.test:0/',
    'https://host.test:65536/', 'https://portal.test/中文', 'https://portal.test/../relative', 'https://host.test//path',
    'https://host.test/a/./b', 'https://portal.test/%2Fsecret', 'https://portal.test/Submit', 'https://host.test/logout.html',
    'https://host.test/report/deLete/id', 'https://host.test/token/abc', 'https://portal.test/' + 'a'.repeat(1020)])
    assert.equal(validBrowserPage(url), false, url)
})

test('gathering is active work and the list shows only recognized formats', () => {
  const item = { state: 'GATHERING', memberName: '核算员', format: 'xlsx' }
  assert.equal(automationBusy(item), true)
  assert.equal(automationLabel(item), '核算员 · 正在查找所需资料 · Excel')
  assert.equal(automationLabel({ ...item, format: 'unapproved' }), '核算员 · 正在查找所需资料')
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

test('a deliberate reopen rechecks a disabled source without adding background polling', async () => {
  let attempts = 0
  const feed = useWeTaskInbox(async params => ++attempts === 1 ? { ...external, enabled:false } :
    { ...external, matching: 1, title:params.keyword })
  await feed.load()
  await feed.load(1,false,false,'重查')
  assert.equal(attempts,1)
  await feed.open(feed.keyword.value)
  assert.equal(feed.data.value.enabled,true)
  assert.equal(feed.data.value.title,'重查')
  feed.pause()
})

test('both filtered lists keep their unfiltered counts and matching decisions distinct', () => {
  const result = { ...team, counts:{ ALL:0 }, allCounts:team.counts, decisions:{ total:0,allTotal:1 } }
  const remote = { ...external,total:0,matching:0,allTotal:41,reviews:0,allReviews:1 }
  assert.deepEqual(inboxBadge(result,false,remote,false),{ count:45,hint:'AI 成果待审核 1 项',enabled:true })
  assert.deepEqual(inboxBadge(result,false,undefined,false),{ count:4,hint:'1 项决策',enabled:false })
})

test('search removes stale rows immediately, retains failed scope for retry and drops it on reopen', async () => {
  const queries = []
  const feed = useWeTaskInbox(async params => {
    queries.push(params)
    if (queries.length === 2) throw new Error('connection')
    return { ...external,matching:41 }
  })
  await feed.load()
  const loading = feed.load(1,false,true,'跨页')
  assert.equal(feed.data.value,undefined)
  await loading
  assert.equal(feed.failed.value,true)
  await feed.load()
  assert.equal(queries[2].keyword,'跨页')
  assert.equal(queries[2].reviewOnly,true)
  await feed.load(2)
  assert.equal(queries[3].keyword,'跨页')
  await feed.open()
  assert.equal('keyword' in queries[4],false)
  assert.equal('reviewOnly' in queries[4],false)
  feed.pause()
})

test('a legacy endpoint cannot present unfiltered records as search matches', async () => {
  const feed = useWeTaskInbox(async () => external)
  await feed.load(1,false,false,'财务')
  assert.equal(feed.failed.value,true)
  assert.equal(feed.data.value,undefined)
  feed.pause()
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

test('dynamic browser grants apply the same safe path rule to both sides of a hash route', () => {
  const source = { tenantId: 'org', automatic: true, state: 'READY', memberCount: 2, tools: [], grantRevision }
  const tools = ['BROWSER', 'BROWSER_INTERACT']
  const command = browserUrl => grantCommand(source, { tools, browserUrl })
  for (const browserUrl of ['https://portal.test/#/projects/weekly', 'https://portal.test/#/',
    'https://portal.test:8443/hub/index.html#/projects/A-2_report.~', 'https://portal.test#/section/abc']) {
    assert.equal(validBrowserPage(browserUrl, true), true, browserUrl)
    assert.equal(validBrowserPage(browserUrl), false)
    assert.equal(grantCommand(source, { tools: ['BROWSER'], browserUrl }), undefined)
    assert.deepEqual(command(browserUrl), { tenantId: 'org', enabled: true, confirmed: true, tools, browserUrl, grantRevision })
  }
  for (const path of ['//evil.test', '/%2e', '/a/./b', '/a/../b', '/./', '/secret?token=x', '/%23',
    '/a#other','/a#/other', '/a\\b', '/account/approve', '/auth', '/account/submit.cgi', '/remove/item', '/Logout']) {
    assert.equal(command('https://portal.test/#' + path), undefined, path)
    assert.equal(command('https://portal.test' + path + '#/projects'), undefined, path)
  }
  for (const suffix of ['#', '#abc', '#//', '# ', '#?q=1', '#/a/禁用', '#/' + 'x'.repeat(1024)])
    assert.equal(command('https://portal.test/' + suffix), undefined, suffix)
})

test('autonomous website work requires an explicit new grant in this organization', () => {
  const browserUrl = 'https://portal.test/work#/projects'
  const source = { tenantId: 'org', state: 'READY', automatic: true, memberCount: 1, grantRevision, browserUrl,
    tools: ['MAIL','BROWSER_INTERACT','BROWSER_UPLOAD'] }
  assert.deepEqual(grantCommand(source, readGrant(source)).tools, source.tools)
  assert.deepEqual(readGrant({ ...source, automatic: false }), { tools: [], browserUrl: '' })
  for (const tools of [['BROWSER_GOAL'], ['BROWSER_UPLOAD', 'BROWSER_GOAL'],
    ['MAIL','BROWSER_DOWNLOAD','BROWSER_FORM','BROWSER_SUBMIT','BROWSER_UPLOAD','BROWSER_GOAL']]) {
    assert.deepEqual(grantCommand(source, { tools, browserUrl }),
      { tenantId: 'org', enabled: true, confirmed: true, grantRevision, tools, browserUrl })
    assert.equal(grantCommand(source, { tools, browserUrl: '' }), undefined)
    assert.deepEqual(readGrant({ ...source, tools }), { tools, browserUrl })
  }
  for (const tools of [['BROWSER_GOAL','BROWSER_INTERACT'], ['BROWSER_GOAL','BROWSER_SUBMIT'],
    ['BROWSER_GOAL','BROWSER_GOAL'], ['BROWSER_UPLOAD']])
    assert.equal(grantCommand(source, { tools, browserUrl }), undefined)
})

test('reviewers and authors get a private count separate from tasks without personal details',()=>{
  const combined=inboxBadge({...team,canvasReviews:2},false,external,false)
  assert.deepEqual(combined,{count:47,hint:'画布评审 2 项',enabled:true})
  assert.equal(inboxBadge({...team,canvasReviews:2},true,undefined,false).count,null)
})
