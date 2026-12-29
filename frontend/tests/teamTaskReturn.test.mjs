import { test } from 'node:test'
import assert from 'node:assert/strict'
import { effectScope, shallowRef } from 'vue'
import { useTaskReturn } from '../src/teamops/taskReturn.ts'

const own = { actor: 'alice', projectId: 'project', sessionId: 'session' }
const target = { tenantId: 'group', id: 'work' }
const tick = () => new Promise(resolve => setImmediate(resolve))

function setup(t, read, save = async () => target) {
  const context = shallowRef(own)
  const scope = effectScope()
  t.after(() => scope.stop())
  const warnings = [], opened = []
  const link = scope.run(() => useTaskReturn(() => context.value, {
    read, save, warn: text => warnings.push(text), open: task => opened.push(task),
  }))
  return { context, warnings, opened, ...link }
}

test('old identity and shared views never reuse an outstanding shortcut', async t => {
  const first = Promise.withResolvers()
  let attempts = 0
  const ui = setup(t, async () => ++attempts === 1 ? first.promise : undefined)
  ui.context.value = { ...own, actor: 'ben' }
  first.resolve(target)
  await tick()
  assert.equal(ui.related.value, undefined)
  ui.context.value = undefined
  await ui.returnToTask()
  assert.equal(attempts, 2)
  assert.deepEqual(ui.opened, [])
})

test('a save survives a fast session switch, does not send private fields and rechecks revocation', async t => {
  const saved = Promise.withResolvers()
  const requests = []
  const ui = setup(t, async () => undefined, async command => {
    requests.push(command)
    return saved.promise
  })
  ui.save(own, { ...target, description: 'private' }, 3)
  ui.context.value = { ...own, sessionId: 'other' }
  ui.context.value = own
  saved.resolve(target)
  await tick()
  assert.deepEqual(requests, [{ projectId: 'project', sessionId: 'session', ...target, version: 3 }])
  assert.deepEqual(ui.related.value, target)
  await ui.returnToTask()
  assert.equal(ui.related.value, undefined)
  assert.equal(ui.warnings.length, 1)
  assert.deepEqual(ui.opened, [])
})

test('failed save leaves no apparent shortcut and does not block the editor', async t => {
  const ui = setup(t, async () => undefined, async () => { throw new Error('offline') })
  assert.equal(ui.save(own, target, 3), undefined)
  await tick()
  assert.equal(ui.related.value, undefined)
  assert.match(ui.warnings[0], /草稿可继续使用/)
})

test('click checks scope again and a delayed click cannot open a different project', async t => {
  const recheck = Promise.withResolvers()
  let reads = 0
  const ui = setup(t, async () => ++reads === 2 ? recheck.promise : target)
  await tick()
  const click = ui.returnToTask()
  ui.context.value = { ...own, projectId: 'p2' }
  recheck.resolve(target)
  await click
  assert.deepEqual(ui.opened, [])
  await ui.returnToTask()
  assert.deepEqual(ui.opened, [target])
})
