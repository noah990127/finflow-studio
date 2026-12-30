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
  const saved = new Map([[key, desktopChoice(computer)]])
  const storage = { getItem: k => saved.get(k) ?? null, setItem: (k, v) => saved.set(k, v) }
  let devices = [computer], requests = 0, unavailable = 0, httpError = 0
  let ready, timeout
  const restored = new Promise((resolve, reject) => {
    ready = resolve
    timeout = setTimeout(() => reject(new Error('missing saved selection')), 30000)
  })
  t.mock.method(globalThis, 'fetch', async (path, options) => {
    assert.equal(path, '/api/teamops/personal/devices/summary')
    assert.equal(options.method ?? 'GET', 'GET')
    requests++
    if (httpError) return Response.json({}, {status:httpError})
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
    nextSibling: () => null }).createApp({ render: () => h(target, {
      actor, visible:true, onRefreshed:ready, onUnavailable:() => unavailable++,
    }) })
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
    const offer = 'a'.repeat(64)
    const newest = { ...computer, updateControl:'READY',
      update:{ ...computer.update, phase:'AVAILABLE', offer } }
    devices = [newest]
    await state.refresh()
    assert.match(state.event.value,/^available:/)
    state.dismiss()
    const dismissed = state.event.value
    assert.equal(state.dismissed.value,dismissed)
    devices = [{ ...newest, update:{ ...newest.update, reportedAt:new Date().toISOString() } }]
    await state.refresh()
    assert.equal(state.event.value,dismissed,'polling must not nag about the same dismissed package')
    devices = [{ ...newest, update:{ ...newest.update, offer:'b'.repeat(64) } }]
    await state.refresh()
    assert.match(state.event.value,/^available:/)
    assert.notEqual(state.event.value,state.dismissed.value,'a new package deserves its own decision')
    assert.equal(requests,4,'dismissal and refresh never post an install')
    httpError = 503
    await state.refresh()
    assert.equal(state.device.value, undefined, 'never leave an old offer clickable')
    assert.equal(state.observed.value.device, undefined)
    assert.equal(state.event.value, 'interrupted')
    assert.equal(unavailable, 0)
    httpError = 0
    devices = [{...computer, online:false, update:{phase:'INSTALLING', reportedAt:new Date(Date.now()-240000).toISOString()}}]
    window.dispatchEvent(new Event('online'))
    await new Promise(resolve => setImmediate(resolve))
    assert.match(state.event.value, /^recovering:/)
    assert.equal(requests,6,'reconnect should re-read the original choice immediately')
    const activated = new Date().toISOString()
    devices = [{...computer, update:{phase:'UPDATED', version:'1.1', updatedVersion:'1.1', updatedAt:activated, reportedAt:activated}}]
    await state.refresh()
    assert.match(state.event.value, /^success:/)
    devices = [{ ...computer, fingerprint:'DIFFERENT' }]
    await state.refresh()
    assert.equal(unavailable, 1)
    assert.equal(state.device.value,undefined)
    assert.equal(state.observed.value.device,undefined)
    assert.equal(state.event.value,'')
    devices = [computer]
    await state.refresh()
    assert.equal(requests,8,'revoked selection cannot silently activate a lone online device')
    state.follow(computer)
    httpError = 403
    await state.refresh()
    window.dispatchEvent(new Event('online'))
    assert.equal(unavailable,2)
    assert.equal(state.event.value,'')
    assert.equal(requests,9,'a denied session must stop all recovery reads')
  } finally { clearTimeout(timeout); app.unmount() }
})
