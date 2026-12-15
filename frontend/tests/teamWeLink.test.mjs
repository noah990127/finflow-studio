import assert from 'node:assert/strict'
import test from 'node:test'
import {
  canUse, importCommand, importProjects, packageGroups, packageLinks, pairingApproval, pending, runtimeLabel,
  selectedDesktop, sendCommand, usableList,
} from '../src/teamops/welink.ts'

const device = {
  id: 'pc', fingerprint: 'ABC123ABC123', state: 'ACTIVE', online: false,
  capabilities: ['LIST', 'IMPORT', 'SEND'], targets: ['finance'],
}
const directory = {
  projects: [
    { id: 'budget', unitId: 'dept', status: 'ACTIVE' },
    { id: 'hidden', unitId: 'dept', status: 'ACTIVE' },
    { id: 'past', unitId: 'dept', status: 'ARCHIVED' },
  ],
  managedProjects: ['budget', 'past'],
}
const list = {
  id: 'list', deviceId: 'pc', kind: 'LIST', state: 'SUCCEEDED', expiresAt: '2099-04-30T00:00:00Z',
  meetings: [{ id: 'meeting', title: '转写内容由助手单独读取', heldAt: '2026-04-30T00:00:00Z' }],
}

test('offline work stays pinned, removing a grant never redirects it to another computer', () => {
  const other = { ...device, id: 'other', online: true }
  assert.equal(selectedDesktop([device], '', true), 'pc')
  assert.equal(selectedDesktop([device, other], '', true), '')
  assert.equal(selectedDesktop([other, device], 'pc', false), 'pc')
  assert.equal(selectedDesktop([other], 'pc', false), '')
  assert.equal(selectedDesktop([other], '', false), '')
})

test('only the current online session can report how the helper started', () => {
  const online = { ...device, online: true }
  assert.equal(runtimeLabel({ ...online, runtimeMode: 'LOGIN' }), '登录自启')
  assert.equal(runtimeLabel({ ...online, runtimeMode: 'MANUAL' }), '手动启动')
  assert.equal(runtimeLabel(online), '')
  for (const runtimeMode of [null, 'UNKNOWN']) assert.equal(runtimeLabel({ ...online, runtimeMode }), '')
  for (const change of [{ online: false }, { state: 'REVOKED' }, { state: 'PENDING' }]) {
    assert.equal(runtimeLabel({ ...online, runtimeMode: 'LOGIN', ...change }), '')
  }
})

test('agent downloads use only known platforms, valid checksums and the current tenant origin', () => {
  const sha256 = 'a1'.repeat(32)
  assert.deepEqual(packageLinks('a/b', [
    { target: 'windows-amd64', sha256, href: 'https://example.invalid' },
    { target: 'windows-amd64', sha256 },
    { target: 'linux-amd64', sha256: 'bad' },
    { target: '../../bad', sha256 },
    { target: 'https://example.invalid', sha256 },
  ]), [{ target: 'windows-amd64', label: 'Windows x64', href: '/api/teamops/a%2Fb/devices/packages/windows-amd64', sha256 }])
})

test('desktop downloads show all architectures for the current OS and keep other systems accessible', () => {
  const systems = ['windows', 'linux', 'darwin']
  const links = packageLinks('team', systems.flatMap(os => ['amd64', 'arm64'].map(arch =>
    ({ target: os + '-' + arch, sha256: 'ab'.repeat(32) }))))
  for (const [index, hint] of ['Windows NT 10.0; Win64; x64', 'X11; Linux x86_64', 'Macintosh; Intel Mac OS X'].entries()) {
    const start = index * 2
    const primary = links.slice(start, start + 2)
    const others = [...links.slice(0, start), ...links.slice(start + 2)]
    assert.deepEqual(packageGroups(links, hint), { primary, others })
    assert.deepEqual(packageGroups(primary, hint), { primary, others: [] })
    assert.deepEqual(packageGroups(others, hint), { primary: others, others: [] })
  }
  for (const hint of ['', 'unknown', 'Linux; Android 12', 'iPhone; CPU iPhone OS', 'Macintosh; Mobile/15E148', 'CrOS']) {
    assert.deepEqual(packageGroups(links, hint), { primary: links, others: [] })
  }
})

test('only a pending device matching the reviewed fingerprint can be approved', () => {
  const candidate = { ...device, state: 'PENDING' }
  assert.deepEqual(pairingApproval(candidate, device.fingerprint), { confirmed: true, fingerprint: device.fingerprint })
  assert.throws(() => pairingApproval(device, device.fingerprint))
  assert.throws(() => pairingApproval(candidate, 'stale'))
  assert.throws(() => pairingApproval({ ...candidate, fingerprint: '' }, ''))
})

test('active desktops may queue work offline, subject to their declared capabilities and targets', () => {
  for (const kind of device.capabilities) {
    assert.ok(canUse(device, kind))
    for (const state of ['PENDING', 'REVOKED']) assert.equal(canUse({ ...device, state }, kind), false)
    assert.equal(canUse({ ...device, capabilities: [] }, kind), false)
  }
  assert.equal(canUse({ ...device, targets: [] }, 'SEND'), false)
  for (const state of ['QUEUED', 'RUNNING']) assert.ok(pending({ state }))
  for (const state of ['UNCERTAIN', 'FAILED', 'CANCELLED', 'EXPIRED', 'SUCCEEDED']) assert.equal(pending({ state }), false)
})

test('private draft import uses only a fresh selected source, managed active project and explicit consent', () => {
  const capture = (job, project = 'budget', consent = true, model = false) =>
    importCommand(device, [job], directory, 'list', 'meeting', project, consent, model)
  assert.deepEqual(importProjects(directory), [directory.projects[0]])
  assert.deepEqual(capture(list), {
    confirmed: true, kind: 'IMPORT', listJobId: 'list', meetingId: 'meeting', projectId: 'budget',
    unitId: 'dept', consent: true, allowModel: false,
  })
  assert.equal(capture(list, 'budget', true, true).allowModel, true)
  assert.throws(() => capture(list, 'budget', false))
  for (const project of ['', 'hidden', 'past']) assert.throws(() => capture(list, project))
  for (const change of [
    { kind: 'IMPORT' }, { deviceId: 'other' }, { state: 'RUNNING' }, { id: 'other' },
    { expiresAt: '2000-01-01T00:00:00Z' }, { expiresAt: '' }, { meetings: [] },
  ]) assert.throws(() => capture({ ...list, ...change }))
  assert.equal(usableList(list, device, Date.parse(list.expiresAt)), false)
  assert.equal(usableList(list, { ...device, state: 'REVOKED' }, Date.now()), false)
})

test('send confirmation is pinned to the reviewed desktop, alias and message', () => {
  const preview = { deviceId: 'pc', fingerprint: device.fingerprint, target: 'finance', text: '会议延期\n时间另行通知' }
  assert.deepEqual(sendCommand(device, preview), { confirmed: true, kind: 'SEND', target: 'finance', text: preview.text })
  assert.equal(sendCommand(device, { ...preview, text: '会'.repeat(2000) }).text.length, 2000)
  for (const change of [{ targets: ['new'] }, { id: 'other' }, { fingerprint: 'new' }, { state: 'REVOKED' }]) {
    assert.throws(() => sendCommand({ ...device, ...change }, preview))
  }
  for (const change of [{ text: ' ' }, { text: 'a\0b' }, { text: '会'.repeat(2001) }, { target: 'unknown' }]) {
    assert.throws(() => sendCommand(device, { ...preview, ...change }))
  }
})
