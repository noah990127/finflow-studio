import assert from 'node:assert/strict'
import test from 'node:test'
import { setImmediate } from 'node:timers/promises'
import { fileURLToPath } from 'node:url'
import { createRenderer, h, shallowReactive, ssrContextKey } from 'vue'
import { createServer } from 'vite'
import vue from '@vitejs/plugin-vue'
import { newSystem } from '../src/domain/crewSystems.ts'

// Exercise the mounted permission and library components, including their actual API paths and grants.
test('private browser grants can only save websites and cannot follow the same employee into a team', async t => {
  const server = await createServer({
    root: fileURLToPath(new URL('..', import.meta.url)), configFile: false, plugins: [vue()],
    server: { middlewareMode: true, watch: null, hmr: false, ws: false }, optimizeDeps: { noDiscovery: true },
  })
  t.after(() => server.close())
  async function mount(name, props) {
    const { default: component } = await server.ssrLoadModule('/src/components/' + name + '.vue')
    let state
    const target = { ...component, setup(attrs, ctx) { state = component.setup(attrs, ctx); return () => null } }
    const app = createRenderer({ createComment: () => ({}), insert() {}, remove() {}, parentNode: () => ({}),
      nextSibling: () => null }).createApp({ render: () => h(target, { ...props }) })
    app.provide(ssrContextKey, {}).mount({})
    t.after(() => app.unmount())
    await setImmediate()
    return state
  }

  const revision = 'a'.repeat(64)
  const page = 'https://dashboard.example.test/reports'
  const website = { ...newSystem('WEB', page), name: '看板', purpose: '查阅报表' }
  const browser = { mode: 'desktop', unified: true, paired: true, online: true, tenant: 'personal', device: 'mine' }
  const device = { id: 'mine', state: 'ACTIVE', name: '本机', online: true, grants: { browser: true, version: 4 } }
  const teams = []
  const privatePath = '/api/teamops/personal/crew-systems'
  const requests = []
  const writes = []
  let library = { revision, systems: [], skills: [] }
  t.mock.method(globalThis, 'fetch', async (path, init) => {
    requests.push(path)
    if (path === '/api/teamops/tenants') return Response.json(teams)
    if (path === '/api/teamops/acme/devices/summary') return Response.json([device])
    if (path === '/api/browser/agent-tasks/desktop') return Response.json(browser)
    if (path === '/api/teamops/personal/devices/summary') return Response.json([device])
    if (path === privatePath + '/save') {
      writes.push(JSON.parse(init.body))
      library = { ...library, revision: 'b'.repeat(64), systems: [{ ...website, id: 'system', active: true }] }
    }
    if (path.startsWith(privatePath)) return Response.json(library)
    if (path === '/api/teamops/acme/crew-systems') return Response.json({ revision, systems: [], skills: [] })
    throw new Error('Unexpected path ' + path)
  })

  const props = shallowReactive({ disabled: false, tenantId: undefined })
  const panel = await mount('CrewBrowserPermission', props)
  assert.equal(panel.device.value.tenantId, 'personal')
  const editor = await mount('CrewSystemLibrary', { ...props, tenant: 'personal', device: panel.device.value,
    library: panel.library.value, onChanged: panel.update })
  assert.equal(editor.personal.value, true)
  editor.edit()
  for (const kind of ['WETASK', 'MINUTES']) {
    editor.switchKind({ target: { value: kind } })
    assert.equal(editor.draft.value.kind, 'WEB')
    editor.draft.value = newSystem(kind)
    await editor.apply()
    assert.equal(writes.length, 0)
    editor.edit()
  }
  editor.draft.value = website
  await editor.apply()
  assert.deepEqual(writes, [{ ...website, deviceId: 'mine', grantVersion: 4, confirmed: true, revision }])
  await panel.check()
  assert.deepEqual(panel.selection.value, { tenantId: 'personal', deviceId: 'mine', grantVersion: 4,
    url: library.revision, tools: ['BROWSER_MEMORY'], confirmed: true })
  panel.choose(false)
  panel.manual.value = { tools: ['BROWSER', 'BROWSER_FORM'], browserUrl: page }
  assert.equal(panel.selection.value.url, page)
  device.grants.version++
  await panel.check()
  assert.equal(panel.selection.value, undefined)
  assert.deepEqual(panel.manual.value, { tools: [], browserUrl: '' })
  panel.update({ ...library, systems: [{ ...newSystem('MINUTES'), active: true }] })
  assert.equal(panel.library.value, undefined)
  assert.equal(panel.available.value, false)

  teams.push({ id: 'acme', name: '团队' })
  requests.length = 0
  props.tenantId = 'acme'
  await setImmediate()
  assert.equal(panel.device.value.tenantId, 'acme')
  assert.equal(panel.selection.value, undefined)
  assert.equal(panel.library.value.revision, revision)
  assert.ok(requests.includes('/api/teamops/acme/devices/summary'))
  assert.ok(!requests.includes('/api/teamops/personal/devices/summary'))
  assert.ok(requests.includes('/api/teamops/acme/crew-systems'))
  assert.ok(!requests.includes(privatePath))
  panel.manual.value = { tools: ['BROWSER', 'BROWSER_FORM'], browserUrl: page }
  assert.equal(panel.selection.value.tenantId, 'acme')
  teams.length = 0
  requests.length = 0
  await panel.check()
  assert.ok(!requests.some(path => path.endsWith('/crew-systems')))
  assert.equal(panel.selection.value, undefined)
  assert.equal(panel.library.value, undefined)
  props.tenantId = undefined
  browser.online = false
  await setImmediate()
  assert.equal(panel.device.value, undefined)
  assert.equal(panel.library.value.systems[0].name, '看板')
  assert.equal(panel.selection.value, undefined)
})
