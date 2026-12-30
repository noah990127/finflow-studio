import test from 'node:test'
import assert from 'node:assert/strict'
import { setImmediate } from 'node:timers/promises'
import { fileURLToPath } from 'node:url'
import { createRenderer, h, ssrContextKey } from 'vue'
import { createServer } from 'vite'
import vue from '@vitejs/plugin-vue'
import { desktopChoice, desktopPreferenceKey } from '../src/teamops/welink.ts'

test('device controls and WeTask identity follow the employee while jobs stay in the active team', async t => {
  const server = await createServer({
    root: fileURLToPath(new URL('..', import.meta.url)), configFile: false, plugins: [vue()],
    server: { middlewareMode: true, watch: null, hmr: false, ws: false }, optimizeDeps: { noDiscovery: true },
  })
  t.after(() => server.close())
  const mounted = []
  t.after(() => mounted.forEach(app => app.unmount()))
  async function mount(name, props) {
    const { default: component } = await server.ssrLoadModule('/src/teamops/' + name + '.vue')
    let state
    const target = { ...component, setup(attrs, ctx) { state = component.setup(attrs, ctx); return () => null } }
    const app = createRenderer({ createComment: () => ({}), insert() {}, remove() {}, parentNode: () => ({}),
      nextSibling: () => null }).createApp({ render: () => h(target, { ...props }) })
    app.provide(ssrContextKey, {}).mount({})
    mounted.push(app)
    await setImmediate()
    return state
  }

  const actor = 'employee'
  const personal = { id: 'personal', name: '个人工作台' }
  const a = { id: 'a', name: '甲' }, b = { id: 'b', name: '乙' }
  const teams = [a, b]
  const device = { id: 'computer', name: '本机', state: 'ACTIVE', fingerprint: '123', meetingSource: 'CLI',
    capabilities: ['LIST'], online: true, grants: { meetings: true, browser: true, send: false, version: 3 } }
  const source = { id: 'meeting', seriesId: 'series', title: '例会', heldAt: '2026-04-30T01:00:00Z' }
  const project = { id: 'work', unitId: 'dept', status: 'ACTIVE' }
  const key = await desktopPreferenceKey(actor)
  const storage = { [key]: desktopChoice(device), getItem(k) { return this[k] ?? null }, setItem(k, value) { this[k] = value } }
  const calls = []
  let removed = false
  t.mock.method(globalThis, 'fetch', async path => {
    calls.push(path)
    if (path === '/api/teamops/tenants') return Response.json(teams)
    if (path === '/api/auth/company-portals') return Response.json({})
    if (path === '/api/teamops/my-wetask-account') return Response.json({ state: 'CONNECTED' })
    for (const id of ['personal', 'a', 'b']) {
      const base = '/api/teamops/' + id + '/devices'
      if (id === 'a' && removed && path.startsWith(base)) return new Response('', { status: 403 })
      if (path === '/api/teamops/' + id + '/directory') {
        return Response.json({ tenant: { id }, projects: [project], managedProjects: [project.id] })
      }
      if (path === base) return Response.json({ devices: [device], jobs: [{
        id, deviceId: device.id, state: 'SUCCEEDED', kind: 'LIST', date: '2026-04-30', meetings: [source], expiresAt: '2099-04-30T00:00:00Z',
      }] })
      if (path === base + '/computer/bindings') return Response.json({})
      if (path === base + '/packages') return Response.json({ items: [] })
      if (path === base + '/computer/permissions' || path === base + '/computer/jobs') return Response.json({})
    }
    throw new Error('Unexpected path ' + path)
  })
  // Load the Vue bundle before introducing a minimal document for event handling.
  await server.ssrLoadModule('/src/teamops/DesktopDevicePanel.vue')
  const globals = { window: new EventTarget(), document: new EventTarget(), location: new URL('https://studio.example.test/'),
    localStorage: storage, sessionStorage: { getItem() { return null } } }
  for (const [name, value] of Object.entries(globals)) {
    const old = Object.getOwnPropertyDescriptor(globalThis, name)
    Object.defineProperty(globalThis, name, { configurable: true, value })
    t.after(() => { if (old) Object.defineProperty(globalThis, name, old); else delete globalThis[name] })
  }
  const { businessTeam } = await server.ssrLoadModule('/src/teamops/desktopScopes.ts')
  assert.equal(businessTeam([], actor), undefined)
  assert.equal(businessTeam([a], actor), a)
  assert.equal(businessTeam(teams, actor), undefined)
  assert.equal(businessTeam(teams, actor, 'b'), b)
  assert.equal(businessTeam([a], actor, 'b'), undefined)
  const panel = await mount('DesktopDevicePanel', { actor, scope: personal })
  await panel.load()
  assert.equal(panel.device.value.id, device.id)
  assert.ok(calls.every(path => path.startsWith('/api/teamops/personal/devices')))
  assert.deepEqual(panel.jobs.value.map(job => job.id), ['personal'])
  panel.toggleTeam()
  assert.deepEqual(panel.jobs.value, [])
  panel.changeTeam(a)
  await panel.load()
  assert.deepEqual(panel.jobs.value.map(job => job.id), ['a'])
  await setImmediate()
  const callbacks = panel.actions.value
  const tasks = await mount('WeLinkTasks', { device, jobs: panel.jobs.value, directory: panel.projects.value, now: Date.now(),
    bindings: [], ...callbacks })
  tasks.viewList('2026-04-30')
  assert.equal(tasks.rows.value[0].canBindSeries, false)
  tasks.bindingProject.value = project.id
  assert.equal(tasks.rows.value[0].canBindSeries, true)
  await tasks.bindMeeting(source, 'SERIES')
  assert.ok(calls.includes('/api/teamops/a/devices/computer/bindings'))
  assert.equal(await panel.queue(device.id, { kind: 'LIST' }), true)
  assert.ok(calls.includes('/api/teamops/a/devices/computer/jobs'))
  await panel.savePermissions(device, device.grants)
  assert.ok(calls.includes('/api/teamops/personal/devices/computer/permissions'))
  assert.ok(!calls.includes('/api/teamops/a/devices/computer/permissions'))
  removed = true
  await panel.load()
  assert.equal(panel.device.value.id, device.id)
  assert.equal(panel.workDevice.value, undefined)
  assert.deepEqual(panel.jobs.value, [])
  assert.equal(await panel.queue(device.id, { kind: 'LIST' }), false)
  panel.changeTeam(b)
  await panel.load()
  assert.deepEqual(panel.jobs.value.map(job => job.id), ['b'])
  assert.equal(await callbacks.queue(device.id, { kind: 'SEND' }), false)
  assert.ok(!calls.includes('/api/teamops/b/devices/computer/jobs'))
  await tasks.bindMeeting(source, 'SERIES')
  panel.toggleTeam()
  await tasks.bindMeeting(source, 'OCCURRENCE')
  assert.deepEqual(calls.filter(path => path.endsWith('/bindings')), ['/api/teamops/a/devices/computer/bindings'])
  assert.deepEqual(panel.jobs.value.map(job => job.id), ['personal'])
  const team = await mount('DesktopDevicePanel', { actor, scope: b, directory: { tenant: b } })
  await team.load()
  assert.equal(team.device.value.id, device.id)
  assert.deepEqual(team.jobs.value.map(job => job.id), ['b'])
  const start = calls.length
  let refreshed = 0
  window.addEventListener('studio:wetask-connected', () => refreshed++)
  for (const computer of [undefined, device]) {
    const accounts = await mount('DesktopAccounts', { actor, taskOnly: true, device: computer, quiet: false, embedded: true })
    assert.equal(accounts.task.value, 'CONNECTED')
  }
  assert.deepEqual(calls.slice(start).filter(path => path.startsWith('/api/teamops/')), Array(2).fill('/api/teamops/my-wetask-account'))
  const inboxCard = await mount('DesktopAccounts', { taskOnly: true, quiet: false, embedded: true, inbox: true })
  assert.equal(inboxCard.task.value, 'CONNECTED')
  assert.equal(refreshed, 2, 'cached success in an error card must not trigger a new sync loop')
  inboxCard.refresh()
  await setImmediate()
  assert.equal(refreshed, 3)
  assert.equal(panel.installing.value, false)
  assert.equal(team.installing.value, false)
  assert.ok(!calls.some(path => path.includes('/packages')))
  assert.ok(!calls.some(path => path.includes('127.0.0.1')))
  const changes = []
  const selector = await mount('DesktopBusinessTeam', { actor, requested: 'personal', disabled: false, onChange: team => changes.push(team?.id) })
  assert.equal(selector.selected.value, '')
  assert.equal(selector.issue.value, '')
  selector.choose({ target: { value: 'a' } })
  selector.choose({ target: { value: 'forged' } })
  assert.equal(selector.selected.value, 'a')
  teams.shift()
  await selector.load()
  assert.deepEqual(changes, [undefined, 'a', undefined])
  assert.equal(selector.selected.value, '')
  assert.ok(selector.issue.value)
  await selector.load()
  assert.equal(selector.selected.value, '')
  assert.equal(changes.at(-1), undefined)
  selector.choose({ target: { value: 'b' } })
  assert.equal(selector.issue.value, '')
  assert.equal(changes.at(-1), 'b')
})
