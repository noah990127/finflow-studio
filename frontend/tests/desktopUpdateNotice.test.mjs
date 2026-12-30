import test from 'node:test'
import assert from 'node:assert/strict'
import { fileURLToPath } from 'node:url'
import { createRenderer, h, nextTick, ssrContextKey } from 'vue'
import { createServer } from 'vite'
import vue from '@vitejs/plugin-vue'
import { desktopChoice, desktopPreferenceKey } from '../src/teamops/welink.ts'

test('a selected computer stays visible after drawer close but is never inferred from presence or another fingerprint', async t => {
  const server = await createServer({
    root: fileURLToPath(new URL('..', import.meta.url)), configFile: false, plugins: [vue()],
    server: { middlewareMode: true, watch: null, hmr: false, ws: false }, optimizeDeps: { noDiscovery: true },
  })
  t.after(() => server.close())
  const { default: notice } = await server.ssrLoadModule('/src/teamops/DesktopUpdateNotice.vue')
  const actor = 'employee'
  const computer = { id:'a', name:'A', state:'ACTIVE', fingerprint:'ABC', meetingSource:'CLI',
    online:true, runtimeMode:'LOGIN', update:{version:'1.0', phase:'DOWNLOADING', progress:47, reportedAt:new Date().toISOString()} }
  const key = await desktopPreferenceKey(actor)
  const storage = { getItem: k => k === key ? desktopChoice(computer) : null }
  let devices = [computer], requests = 0
  let ready, timeout
  const restored = new Promise((resolve, reject) => {
    ready = resolve
    timeout = setTimeout(() => reject(new Error('missing saved selection')), 30000)
  })
  t.mock.method(globalThis, 'fetch', async path => {
    assert.equal(path, '/api/teamops/personal/devices/summary')
    requests++
    return Response.json(devices)
  })
  const globals = { window:new EventTarget(), document:new EventTarget(), location:new URL('https://studio.example.test/'), localStorage:storage }
  for (const [name, value] of Object.entries(globals)) {
    const old = Object.getOwnPropertyDescriptor(globalThis, name)
    Object.defineProperty(globalThis, name, { configurable:true, value })
    t.after(() => old ? Object.defineProperty(globalThis, name, old) : Reflect.deleteProperty(globalThis,name))
  }
  let state
  const target = { ...notice, setup(attrs, ctx) { state = notice.setup(attrs,ctx); return () => null } }
  const app = createRenderer({ createComment: () => ({}), insert() {}, remove() {}, parentNode: () => ({}),
    nextSibling: () => null }).createApp({ render: () => h(target, { actor, visible:true, onRefreshed:ready }) })
  app.provide(ssrContextKey, {}).mount({})
  try {
    assert.equal((await restored).id,'a')
    assert.equal(state.device.value.update.progress,47)
    assert.match(state.event.value,/^active:/)
    state.panel.value = { actor, device:computer }
    await nextTick()
    await state.refresh()
    assert.equal(state.event.value,'')
    assert.equal(requests,1,'the open drawer already polls')
    state.panel.value = undefined
    await nextTick()
    assert.match(state.event.value,/^active:/)
    devices = [{ ...computer, fingerprint:'DIFFERENT' }]
    await state.refresh()
    assert.equal(state.device.value,undefined)
    assert.equal(state.observed.value.device,undefined)
    assert.equal(state.event.value,'')
    devices = [computer]
    await state.refresh()
    assert.equal(requests,2,'revoked selection cannot silently activate a lone online device')
  } finally { clearTimeout(timeout); app.unmount() }
})
