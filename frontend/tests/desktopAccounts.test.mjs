import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import test from 'node:test'
import { setImmediate, setTimeout as delay } from 'node:timers/promises'
import { fileURLToPath } from 'node:url'
import { createRenderer, h, ref, ssrContextKey } from 'vue'
import { createServer } from 'vite'
import vue from '@vitejs/plugin-vue'

test('one pairing checks independent employee accounts and rechecks missing access on return', async t => {
  const server = await createServer({
    root: fileURLToPath(new URL('..', import.meta.url)), configFile: false, plugins: [vue()],
    server: { middlewareMode: true, watch: null, hmr: false, ws: false }, optimizeDeps: { noDiscovery: true },
  })
  t.after(() => server.close())
  const { default: component } = await server.ssrLoadModule('/src/teamops/DesktopAccounts.vue')
  let app
  t.after(() => app?.unmount())
  const browser = { window: new EventTarget(), document: new EventTarget(), location: new URL('https://studio.example.test/') }
  for (const [name, value] of Object.entries(browser)) {
    const old = Object.getOwnPropertyDescriptor(globalThis, name)
    Object.defineProperty(globalThis, name, { configurable: true, value })
    t.after(() => { if (old) Object.defineProperty(globalThis, name, old); else delete globalThis[name] })
  }
  const device = { id: 'computer', fingerprint: 'ABCD', state: 'ACTIVE', meetingSource: 'CLI',
    online: true, grants: { version: 1, meetings: true } }
  let revealed = 0, finished = 0, connected = 0
  const props = ref({ device, actor: 'employee', quiet: true, onReveal: () => revealed++, onFinish: () => finished++ })
  window.addEventListener('studio:wetask-connected', () => connected++)
  let link = 'LOGIN_REQUIRED', task = 'LOGIN_REQUIRED', discoveries = 0, accountChecks = 0
  const refreshes = []
  const local = 'http://127.0.0.1:47831/v1/'
  t.mock.method(globalThis, 'fetch', async (url, options) => {
    if (url === '/api/auth/company-portals') return Response.json({
      wetask: 'https://auth.example.test/wetask', welinkHelp: 'https://user:pass@example.test/',
    })
    if (url === '/api/teamops/my-wetask-account') {
      refreshes.push(JSON.parse(options.body).refresh)
      return Response.json({ state: await task })
    }
    if (url === local + 'discover') {
      discoveries++
      const nonce = JSON.parse(options.body)
      const proof = createHash('sha256').update(nonce + ':' + device.id + ':' + device.fingerprint).digest('hex')
      return Response.json({ state: 'paired', accounts: 'v1', proof })
    }
    if (url === local + 'account') {
      accountChecks++
      return Response.json({ state: link })
    }
    throw Error('Unexpected request ' + url)
  })
  t.mock.timers.enable({ apis: ['Date', 'setTimeout'], now: 100000 })
  let state
  const target = { ...component, setup(attrs, ctx) { state = component.setup(attrs, ctx); return () => null } }
  app = createRenderer({ createComment: () => ({}), insert() {}, remove() {}, parentNode: () => ({}),
    nextSibling: () => null }).createApp({ render: () => h(target, { ...props.value }) })
  app.provide(ssrContextKey, {}).mount({})
  async function settled(done = () => !state.busy.value) {
    await setImmediate()
    // The local proof is computed by WebCrypto, outside the mock clock.
    for (let i = 0; !done() && i < 100; i++) await delay(5)
    assert.equal(done(), true)
  }
  function resume() {
    window.dispatchEvent(new Event('focus'))
    window.dispatchEvent(new Event('pageshow'))
    document.dispatchEvent(new Event('visibilitychange'))
  }
  await settled()
  assert.deepEqual(refreshes, [false])
  assert.equal(accountChecks, 1)
  assert.equal(revealed, 1)
  assert.equal(state.scan.value, true)
  assert.deepEqual(state.portals.value, { wetask: 'https://auth.example.test/wetask' })
  state.connect('link')
  link = 'READY'
  resume()
  t.mock.timers.tick(5199)
  assert.equal(discoveries, 1)
  assert.deepEqual(refreshes, [false])
  t.mock.timers.tick(1)
  await settled(() => state.link.value === 'READY')
  assert.equal(state.link.value, 'READY')
  assert.equal(state.scan.value, false)
  assert.equal(state.verified.value, false)
  assert.equal(state.task.value, 'LOGIN_REQUIRED')
  assert.equal(accountChecks, 2)
  assert.deepEqual(refreshes, [false, true])
  state.connect('task')
  task = 'CONNECTED'
  resume()
  t.mock.timers.tick(5200)
  await settled(() => state.verified.value)
  assert.equal(state.verified.value, true)
  assert.equal(state.waiting.value, false)
  assert.equal(connected, 1)
  resume()
  t.mock.timers.tick(8000)
  assert.equal(finished, 1)
  assert.equal(revealed, 1)
  assert.equal(accountChecks, 2)
  assert.deepEqual(refreshes, [false, true, true])

  // Unrecognized upstream responses do not count as success or block the other check.
  task = 'BROKEN'
  state.refresh()
  await settled()
  assert.equal(state.link.value, 'READY')
  assert.equal(state.verified.value, false)
  assert.equal(state.task.value, 'UNAVAILABLE')
  assert.equal(connected, 1)

  const before = discoveries
  let previousEmployee
  task = new Promise(resolve => { previousEmployee = resolve })
  props.value.device.grants.meetings = false
  await setImmediate()
  assert.equal(state.task.value, 'CHECKING')
  task = 'MISMATCH'
  props.value.actor = 'another-employee'
  await settled()
  previousEmployee('CONNECTED')
  await setImmediate()
  assert.equal(state.task.value, 'MISMATCH')
  assert.equal(connected, 1)
  assert.equal(state.checkLink.value, false)
  task = 'CONNECTED'
  state.refresh()
  await settled()
  assert.equal(state.task.value, 'CONNECTED')
  assert.equal(connected, 2)
  assert.equal(discoveries, before, 'revoked meetings access must not contact WeLink')
})
