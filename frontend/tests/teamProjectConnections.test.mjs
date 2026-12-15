import test from 'node:test'
import assert from 'node:assert/strict'
import { availableScopes, removeCalendarLink, selectWeTask, subscribeTo } from '../src/teamops/projectConnections.ts'

test('meeting choices honor explicit identities and never overwrite either existing scope', () => {
  const row = { event: { title: '每周部门例会' }, instanceBound: false, seriesBound: false }
  assert.deepEqual(availableScopes(row), ['INSTANCE'])
  const series = { ...row, event: { ...row.event, seriesId: 's1' } }
  assert.deepEqual(availableScopes(series), ['INSTANCE', 'SERIES'])
  assert.deepEqual(availableScopes({ ...series, seriesBound: true }), ['INSTANCE'])
  assert.deepEqual(availableScopes({ ...series, instanceBound: true }), ['SERIES'])
  assert.deepEqual(availableScopes({ ...series, instanceBound: true, seriesBound: true }), [])
})

test('an expired calendar series can be unbound without retransmitting any private titles', () => {
  const row = { targetId: 's1', kind: 'SERIES', version: 2, title: 'private', nextAt: null }
  assert.deepEqual(removeCalendarLink(row), { targetId: 's1', kind: 'SERIES', version: 2, confirmed: true })
  for (const patch of [{ targetId: '' }, { kind: 'unknown' }, { version: 0 }, { version: 1.1 }])
    assert.throws(() => removeCalendarLink({ ...row, ...patch }))
})

test('WeTask changes require a reviewed key in the editable pool or explicit removal of an existing selection', () => {
  const state = { enabled: true, editable: true, source: 'NONE', projectKey: '', version: 0,
    options: [{ projectKey: 'W-10', projectName: '预算' }, { projectKey: 'W-20', projectName: '计划' }] }
  assert.deepEqual(selectWeTask(state, 'W-10'), { projectKey: 'W-10', version: 0, confirmed: true })
  for (const key of ['预算', 'unknown', 'W-1', '']) assert.throws(() => selectWeTask(state, key))
  for (const patch of [{ source: 'STATIC' }, { enabled: false }, { editable: false }, { version: -1 }])
    assert.throws(() => selectWeTask({ ...state, ...patch }, 'W-10'))
  const existing = { ...state, source: 'SELECTED', projectKey: 'W-10', version: 3 }
  assert.throws(() => selectWeTask(existing, 'W-10'))
  assert.deepEqual(selectWeTask(existing, 'W-20'), { projectKey: 'W-20', version: 3, confirmed: true })
  assert.deepEqual(selectWeTask(existing, ''), { projectKey: '', version: 3, confirmed: true })
})

test('switches retain the other two preferences, without posting recipient or project identity', () => {
  const current = Object.freeze({ progress: false, brief: true, risk: false, version: 5, username: 'another-user' })
  assert.deepEqual(subscribeTo(current, 'risk', true),
    { progress: false, brief: true, risk: true, version: 5, confirmed: true })
  assert.throws(() => subscribeTo({ ...current, version: NaN }, 'brief', false))
})
