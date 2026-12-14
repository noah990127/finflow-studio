import assert from 'node:assert/strict'
import test from 'node:test'
import { setImmediate } from 'node:timers/promises'
import { fileURLToPath } from 'node:url'
import { createRenderer, shallowReactive, ssrContextKey } from 'vue'
import { createServer } from 'vite'
import vue from '@vitejs/plugin-vue'

test('composer pages eligible tasks, retains the query and rechecks access on scope changes', async t => {
  // Run the actual Vue watchers and HTTP client without a browser or network.
  const server = await createServer({
    root: fileURLToPath(new URL('..', import.meta.url)), configFile: false, plugins: [vue()],
    server: { middlewareMode: true, watch: null, hmr: false }, optimizeDeps: { noDiscovery: true },
  })
  t.after(() => server.close())
  const { default: composer } = await server.ssrLoadModule('/src/teamops/DecisionComposer.vue')
  const props = shallowReactive({ directory: { tenant: { id: 'org' } }, actor: 'lee' })
  const requests = []
  let allowed = true
  const slow = Promise.withResolvers()
  t.mock.method(globalThis, 'fetch', async path => {
    const url = new URL(path, 'http://localhost')
    if (url.pathname.endsWith('/decision-brief-config')) return Response.json({ enabled: false })
    if (url.pathname.endsWith('/tasks')) {
      const params = Object.fromEntries(url.searchParams)
      requests.push(params)
      if (params.q === '旧查询') return slow.promise
      const total = !allowed ? 0 : params.q === '复盘' ? 1 : 65
      const items = (params.page - 1) * params.size < total ? [{ id: 'task' }] : []
      return Response.json({ total, items })
    }
    if (!allowed) return Response.json({ message: '权限已变化' }, { status: 403 })
    if (url.pathname.endsWith('/decisions/candidates')) return Response.json({ canCreate: true, deciders: [{ username: 'boss' }] })
    return Response.json({ task: { id: 'task' } })
  })
  let state
  const app = createRenderer({ createComment: () => ({}), insert() {}, remove() {} }).createApp({
    setup(_, context) {
      state = composer.setup(props, context)
      return () => null
    },
  })
  app.provide(ssrContextKey, {}).mount({})
  t.after(() => app.unmount())
  state.search('  对账  ')
  await setImmediate()
  state.changePage(2)
  await setImmediate()
  assert.deepEqual(requests.at(-1), { filter: 'DECISION_ELIGIBLE', q: '对账', page: '2', size: String(state.size) })
  state.search('旧查询')
  await setImmediate()
  state.search('复盘')
  await setImmediate()
  assert.equal(requests.at(-1).page, '1')
  slow.resolve(Response.json({ total: 100, items: [{ id: 'stale' }] }))
  await setImmediate()
  assert.equal(state.results.value.total, 1)
  state.search('对账')
  await setImmediate()
  state.changePage(2)
  await setImmediate()
  state.draft.value.taskId = 'task'
  await setImmediate()
  assert.equal(state.candidates.value.canCreate, true)
  state.draft.value.question = '是否试点？'
  allowed = false
  props.directory = { ...props.directory }
  await setImmediate()
  assert.equal(requests.at(-1).page, '1')
  assert.equal(requests.at(-1).q, '对账')
  assert.equal(state.results.value.total, 0)
  assert.equal(state.task.value, undefined)
  assert.equal(state.candidates.value, undefined)
  assert.equal(state.candidateIssue.value, '权限已变化')
  allowed = true
  state.retry.value++
  await setImmediate()
  assert.equal(state.candidates.value.canCreate, true)
  assert.equal(state.draft.value.question, '是否试点？')
})
