import assert from 'node:assert/strict'
import test from 'node:test'
import {
  canUse, importCommand, importProjects, packageGroups, packageLinks, pairingApproval, pending, runtimeLabel,
  desktopChoice, desktopPreference, desktopPreferenceKey, pairingRequest, selectedDesktop, sendCommand, sourceLabel, usableList, verifyPairing,
} from '../src/teamops/welink.ts'

const device = {
  id: 'pc', fingerprint: 'ABC123ABC123', state: 'ACTIVE', online: false, meetingSource: 'CLI',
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

test('Windows x64 exposes one installer and its checksum regardless of archive order', () => {
  const target = 'windows-amd64'
  const archive = {target, format:'zip', sha256:'a'.repeat(64)}
  const installer = {target, format:'exe', sha256:'b'.repeat(64)}
  for (const items of [[archive,installer], [installer,archive]]) {
    const {primary} = packageGroups(packageLinks('org',items), 'Windows NT 10.0')
    assert.deepEqual(primary, [{target, label:'Windows x64', installer:true, sha256:installer.sha256,
      href:'/api/teamops/org/devices/packages/windows-amd64'}])
  }
})

test('new browsers require explicit selection, offline and revoked grants never redirect', () => {
  const other = { ...device, id: 'other', online: true }
  const chosen = desktopChoice(device)
  assert.equal(selectedDesktop([device], ''), undefined)
  assert.equal(selectedDesktop([device, other], ''), undefined)
  assert.equal(selectedDesktop([other, device], chosen), device)
  assert.equal(selectedDesktop([other], chosen), undefined)
  for (const change of [{ state: 'REVOKED' }, { state: 'PENDING' }, { fingerprint: 'different' }, { meetingSource: 'EXPORT' }]) {
    assert.equal(selectedDesktop([{ ...device, ...change }], chosen), undefined)
  }
  assert.equal(selectedDesktop([device], '{invalid'), undefined)
  assert.equal(selectedDesktop([device], 'pc'), undefined)
  assert.equal(desktopChoice({ ...device, fingerprint: '' }), '')
  assert.equal(desktopChoice({ ...device, name: 'Office', targets: ['secret'] }), chosen)
  assert.ok(!chosen.includes('finance'))
})

test('device selection is account-wide, opaque and isolated from previous users', async () => {
  const key = await desktopPreferenceKey('account-example')
  assert.match(key, /^teamops:welink-device:[a-f0-9]{64}$/)
  assert.equal(await desktopPreferenceKey('account-example'), key)
  assert.notEqual(await desktopPreferenceKey('another'), key)
  assert.notEqual(await desktopPreferenceKey('account-example', 'personal'), key)
  assert.equal(await desktopPreferenceKey(''), '')
})

test('migration checks the actor, full device identity and conflicting historical selections', async t => {
  const old = Object.getOwnPropertyDescriptor(globalThis, 'localStorage')
  const storage = {
    getItem(key) { return this[key] ?? null },
    setItem(key, value) { this[key] = value },
  }
  Object.defineProperty(globalThis, 'localStorage', { configurable: true, value: storage })
  t.after(() => {
    if (old) Object.defineProperty(globalThis, 'localStorage', old)
    else delete globalThis.localStorage
  })
  const account = 'account-example'
  const other = { ...device, id: 'other' }
  const tenants = async () => ['personal', 'team1', 'team2']
  const key = await desktopPreferenceKey(account)
  const previous = await desktopPreferenceKey(account, 'team1')
  const privateKey = await desktopPreferenceKey(account, 'personal')
  const choice = desktopChoice(device)
  const all = [device, other]
  storage.setItem(await desktopPreferenceKey('someone-else', 'team2'), choice)
  assert.deepEqual(await desktopPreference(account, all, tenants), { key, choice: '' })
  storage.setItem(previous, choice)
  assert.deepEqual(await desktopPreference(account, [{ ...device, fingerprint: 'changed' }], tenants), { key, choice: '' })
  storage.setItem(privateKey, desktopChoice(other))
  assert.deepEqual(await desktopPreference(account, all, tenants), { key, choice: '' })
  storage.setItem(privateKey, choice)
  assert.deepEqual(await desktopPreference(account, all, tenants), { key, choice })
  assert.equal(storage.getItem(key), choice)
  storage.setItem(previous, desktopChoice(other))
  // A previously selected machine has disappeared. Never fall back to other equipment.
  const retained = await desktopPreference(account, [other], async () => { throw new Error('unreachable') })
  assert.equal(selectedDesktop([other], retained.choice), undefined)
  assert.equal(retained.choice, choice)
})

test('a pairing code must match the selected meeting source and never infers it from send access', () => {
  for (const meetingSource of ['CLI', 'EXPORT']) {
    const code = { code: 'one-time', meetingSource }
    assert.deepEqual(pairingRequest(meetingSource), { confirmed: true, meetingSource })
    assert.equal(verifyPairing(code, meetingSource), code)
    assert.throws(() => verifyPairing(code, meetingSource === 'CLI' ? 'EXPORT' : 'CLI'))
    assert.throws(() => verifyPairing({ code: 'old' }, meetingSource))
    assert.throws(() => verifyPairing({ ...code, meetingSource: 'UNKNOWN' }, meetingSource))
  }
  assert.throws(() => pairingRequest('UNKNOWN'))
  assert.equal(sourceLabel('CLI'), '本机 WeLink CLI')
  assert.equal(sourceLabel('EXPORT'), '转写文件夹')
  assert.equal(sourceLabel(undefined), sourceLabel('UNKNOWN'))
  assert.equal(canUse({ ...device, meetingSource: 'EXPORT' }, 'SEND'), true)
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

test('only an approved Windows x64 installer gets the direct setup action', () => {
  const sha256 = 'd0'.repeat(32)
  const result = packageLinks('org', ['linux-amd64','windows-amd64','windows-arm64'].map(target =>
    ({target, sha256, format:'exe', href:'https://untrusted.invalid'})))
  assert.deepEqual(result, [{ target:'windows-amd64', label:'Windows x64',
    sha256, href:'/api/teamops/org/devices/packages/windows-amd64', installer:true }])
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
  for (const meetingSource of ['UNKNOWN', undefined]) {
    assert.throws(() => pairingApproval({ ...candidate, meetingSource }, device.fingerprint))
  }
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
