import test from 'node:test'
import assert from 'node:assert/strict'
import { browserGrant, changeGoalMode, changeSystemMode, desktopConfirmation } from '../src/domain/crewBrowser.ts'
import { newSystem, saveSystem, systemIssue } from '../src/domain/crewSystems.ts'
import { prepareCrewRun } from '../src/domain/agentCrewRun.ts'
import { grantCommand, readGrant } from '../src/teamops/weTaskInbox.ts'

const revision = 'a7'.repeat(32)
const page = 'https://portal.example.test/#/weekly'
const device = { tenantId: 'org', deviceId: 'local', grantVersion: 3 }
const grant = { ...device, confirmed: true, tools: ['BROWSER_MEMORY'], url: revision }

test('manual system selection binds the checked device, tenant and directory revision in each work context', () => {
  const run = opts => prepareCrewRun([{ id: 'one', version: 1 }], '找出本周尚未交付的工作', { browser: grant, ...opts })
  const target = { tenantId: 'org', taskId: 'x', version: 9 }
  for (const options of [{}, { target }, { wetaskTenantId: 'org', wetaskVersion: 1 }])
    assert.deepEqual(run(options).work.browser, grant)
  assert.match(desktopConfirmation(grant.tools), /确认/)
  assert.equal(run({ target, autoSubmit: true }), undefined)
  assert.equal(run({ wetaskTenantId: 'other', wetaskVersion: 1 }), undefined)
  assert.equal(run({ target: { ...target, tenantId: 'other' } }), undefined)
  for (const patch of [{ url: page }, { url: revision + ' ' }, { url: 'x'.repeat(64) }, { confirmed: false },
    { tools: [...grant.tools, 'BROWSER'] }, { tools: [...grant.tools, 'BROWSER_GOAL'] }, { tools: [...grant.tools, 'MINUTES'] },
    { grantVersion: 0 }, { deviceId: '' }]) assert.equal(browserGrant({ ...grant, ...patch }), undefined)
})

test('switching between URL and system selection clears prior browser grants and keeps unrelated policy sources', () => {
  const initial = { tools: ['MAIL', 'BROWSER_GOAL', 'BROWSER_UPLOAD', 'BROWSER_FORM', 'BROWSER_SUBMIT'], browserUrl: page }
  const memory = changeSystemMode(initial, revision)
  assert.deepEqual(memory, { tools: ['MAIL', 'BROWSER_MEMORY'], browserUrl: revision })
  assert.deepEqual(changeSystemMode(memory), { tools: ['MAIL'], browserUrl: '' })
  assert.deepEqual(changeSystemMode(initial, page), { tools: ['MAIL'], browserUrl: '' })
  assert.deepEqual(changeGoalMode(memory, true), { tools: ['MAIL', 'BROWSER_GOAL'], browserUrl: '' })
  assert.deepEqual(changeGoalMode(memory, true, page), { tools: ['MAIL', 'BROWSER_GOAL'], browserUrl: page })
})

test('automatic WeTask policy requires explicit versioned opt-in, no mixing or deriving browser permissions', () => {
  const source = { tenantId: 'org', state: 'READY', memberCount: 1, grantRevision: 'c'.repeat(64), automatic: true,
    tools: ['MAIL','BROWSER_GOAL'], browserUrl: page }
  assert.deepEqual(readGrant(source), { tools: source.tools, browserUrl: page })
  const memory = changeSystemMode(readGrant(source), revision)
  assert.deepEqual(grantCommand(source, memory),
    { tenantId: 'org', enabled: true, confirmed: true, grantRevision: source.grantRevision, ...memory })
  assert.deepEqual(readGrant({ ...source, ...memory }), memory)
  assert.deepEqual(readGrant({ ...source, ...memory, automatic: false }), { tools: [], browserUrl: '' })
  assert.equal(grantCommand({ ...source, grantRevision: undefined }, memory), undefined)
  for (const browserUrl of ['', page, revision.slice(1), ' ' + revision])
    assert.equal(grantCommand(source, { ...memory, browserUrl }), undefined)
  for (const tool of ['BROWSER','BROWSER_INTERACT','BROWSER_GOAL','BROWSER_MEMORY','BROWSER_DOWNLOAD'])
    assert.equal(grantCommand(source, { ...memory, tools: [...memory.tools, tool] }), undefined)
})

test('saving one system strips server metadata and unrelated permissions, never infers elevated tools from a URL', () => {
  const library = { revision, systems: [], skills: [] }
  assert.equal(newSystem('WEB', page + '?token=x').url, '')
  const item = { ...newSystem('WEB', page), name: '看板', purpose: '核对本周延期项' }
  assert.deepEqual(saveSystem({ ...item, active: true, version: 4, grantVersion: 99 }, library, device), {
    ...item, tools: ['BROWSER_GOAL'], revision, deviceId: 'local', grantVersion: 3, confirmed: true,
  })
  const saved = { ...library, systems: [{ ...item, id: 'x' }] }
  assert.ok(systemIssue(item, saved))
  assert.ok(systemIssue({ ...item, name: '另一名称' }, saved))
  assert.equal(saveSystem(item, saved, device, 'x').id, 'x')
  assert.equal(saveSystem(item, saved, device, 'stale'), undefined)
  for (const patch of [{ url: 'https://invalid.test?x=1' }, { name: 'a'.repeat(41) }, { name: '<b>' }, { purpose: page },
    { purpose: 'a\nb' }, { purpose: ' ' }, { tools: ['BROWSER_FORM'] }, { tools: ['BROWSER_GOAL', 'BROWSER_SUBMIT'] },
    { tools: ['BROWSER_GOAL','BROWSER_INTERACT'] }, { tools: ['BROWSER_GOAL','WETASK'] }])
    assert.equal(saveSystem({ ...item, ...patch }, library, device), undefined)
  for (const kind of ['MINUTES', 'WETASK']) {
    const native = newSystem(kind, page)
    assert.equal(native.url, '')
    assert.deepEqual(saveSystem(native, library, device).tools, [kind])
    assert.equal(saveSystem({ ...native, url: page }, library, device), undefined)
    assert.equal(saveSystem({ ...native, tools: ['BROWSER_GOAL'] }, library, device), undefined)
    assert.equal(saveSystem({ ...native, name: '不同名称' }, { ...library, systems: [{ ...native, id: "one" }] }, device), undefined)
  }
})
