import assert from 'node:assert/strict'
import test from 'node:test'
import { automationCommand, meetingOptions, seriesDraft, seriesGrant, seriesResult, upcomingRecap } from '../src/teamops/welink.ts'

const device = { id: 'workstation', state: 'ACTIVE', meetingSource: 'CLI', capabilities: ['LIST', 'IMPORT'] }
const project = { id: 'audit', unitId: 'east' }
const otherProject = { id: 'other', unitId: 'east' }
const automation = {
  enabled: false, version: 0, allowModel: false, autoAssign: false,
  assignmentAvailable: true, days: 7, criteria: '提供测试记录', assigned: 0,
}
const series = { id: 'weekly', deviceId: device.id, scope: 'SERIES', projectId: project.id, unitId: project.unitId, automation }
const enabled = { ...automation, enabled: true, version: 3, allowModel: true, autoAssign: true }
const source = { id: 'instance', seriesId: 'private-id', bindingId: series.id, seriesBindingId: series.id }

test('only show the exact CLI series grant on its original device and in its own project', () => {
  const options = (meeting, projectId, bindings = [series]) =>
    meetingOptions(meeting, device.id, [project, otherProject], bindings, projectId)
  assert.equal(options(source, project.id).seriesBinding, series)
  assert.equal(options(source).seriesBinding, series)
  assert.equal(options(source, otherProject.id).seriesBinding, undefined)
  assert.equal(options({ ...source, bindingUnavailable: true }).seriesBinding, undefined)
  assert.equal(options({ ...source, seriesId: undefined }).seriesBinding, undefined)
  for (const change of [{ scope: 'OCCURRENCE' }, { automation: null }, { deviceId: 'other' }]) {
    assert.equal(seriesGrant(device, { ...series, ...change }), undefined)
  }
  for (const change of [{ state: 'REVOKED' }, { capabilities: ['LIST'] }, { meetingSource: 'EXPORT' },
    { meetingSource: 'UNKNOWN' }, { meetingSource: undefined }, { id: 'other' }]) {
    const another = { ...device, ...change }
    assert.equal(seriesGrant(another, series), undefined)
    assert.throws(() => automationCommand(another, series, 0, true, seriesDraft(automation)))
  }
})

test('series authorization is opt-in and independent of the current meeting and receipt metadata', () => {
  const paused = { ...enabled, enabled: false, meetingId: 'secret', title: 'text' }
  const draft = seriesDraft(paused)
  assert.deepEqual(draft, { recover: false, allowModel: false, autoAssign: false, days: 7, criteria: '提供测试记录' })
  const request = automationCommand(device, { ...series, automation: paused }, 3, true, draft)
  assert.deepEqual(request, { ...draft, confirmed: true, version: 3, enabled: true })
  assert.throws(() => automationCommand(device, { ...series, automation: paused }, 2, true, draft))
  const custom = { ...draft, days: 2, criteria: ' 完成核对 ', autoAssign: true }
  assert.deepEqual(automationCommand(device, series, 0, true, custom),
    { ...custom, criteria: '完成核对', confirmed: true, version: 0, enabled: true })
})

test('missing attestation capability allows draft generation and pause but blocks automatic assignment', () => {
  const grant = { ...enabled, assignmentAvailable: false }
  const save = (active, values) => automationCommand(device, { ...series, automation: grant }, 3, active, values)
  assert.equal(save(true, seriesDraft(grant)).autoAssign, false)
  assert.throws(() => save(true, seriesDraft(enabled)))
  assert.deepEqual(save(false, { ...seriesDraft(enabled), days: -1, criteria: '' }), {
    enabled: false, recover: false, confirmed: true, version: 3, days: 7, criteria: '提供测试记录', allowModel: false, autoAssign: false,
  })
})

test('a longer catch-up window needs fresh, explicit consent independently of assignment', () => {
  const draft = seriesDraft({ ...enabled, recover: true })
  assert.equal(draft.recover, true)
  assert.equal(automationCommand(device, series, 0, true, draft).recover, true)
  assert.equal(automationCommand(device, series, 0, false, draft).recover, false)
  assert.equal(seriesDraft({ ...enabled, recover: true, enabled: false }).recover, false)
  assert.equal(seriesDraft(enabled).recover, false)
})

test('reject invalid defaults and present trustworthy progress without claiming a task was dispatched', () => {
  const save = change => automationCommand(device, series, 0, true, { ...seriesDraft(enabled), ...change })
  for (const change of [{ days: '' }, { days: 1.5 }, { days: 0 }, { days: 31 }, { criteria: ' ' },
    { criteria: '字'.repeat(241) }]) assert.throws(() => save(change))
  assert.equal(save({ days: 1 }).days, 1)
  assert.equal(save({ days: 30 }).days, 30)
  assert.equal(seriesResult({ ...enabled, lastState: 'ASSIGNED', assigned: 2 }), '已派发 2 项任务')
  assert.match(seriesResult({ ...enabled, lastState: 'REVIEW' }), /待核对/)
  for (const lastState of ['DRAFT', 'CANCELLED', 'QUEUED', 'RUNNING', 'FAILED', 'EXPIRED']) {
    const message = seriesResult({ ...enabled, lastState })
    assert.ok(message)
    assert.doesNotMatch(message, /已派发/)
  }
  assert.equal(seriesResult(enabled), '')
})

test('series receipts distinguish pending suggestions from confirmed assignments and late recovery', () => {
  assert.equal(seriesResult({ lastState: 'ASSIGNED', assigned: 1, pending: 2 }), '已派发 1 项任务，另有 2 条建议待核对')
  assert.match(seriesResult({ lastState: 'REVIEW', review: 'UNVERIFIED' }), /未核实/)
  assert.match(seriesResult({ lastState: 'REVIEW', review: 'HISTORY', pending: 3 }), /未补派任务，另有 3 条建议待核对/)
  assert.match(seriesResult({ lastState: 'REVIEW', review: 'CHECK' }), /核对纪要/)
})

test('only the nearest upcoming enabled, authorized series prepares a reminder in the visible list', () => {
  const now = Date.parse('2026-01-02T03:00:00Z')
  const binding = { ...series, automation: { ...enabled, lastState: 'ASSIGNED' } }
  const row = (id, minutes, b = binding) => {
    const item = { ...source, id, heldAt: new Date(now + minutes * 60000).toISOString() }
    return { source: item, ...meetingOptions(item, device.id, [project], [b]) }
  }
  const later = row('later', 60)
  const next = row('next', 10)
  assert.equal(upcomingRecap([later, next, row('earlier', -1)], device, now), 'next')
  assert.equal(upcomingRecap([later], device, now), 'later')
  assert.equal(upcomingRecap([later], device, now - 1), undefined)
  for (const excluded of [
    { ...next, occurrence: otherProject }, { ...next, unavailable: true }, { ...next, canImport: false },
    { ...next, source: { ...next.source, bindingId: 'elsewhere' } },
    { ...next, source: { ...next.source, heldAt: 'unknown' } }, row('missing', 3, series),
    row('paused', 3, { ...binding, automation: { ...binding.automation, enabled: false } }),
  ]) assert.equal(upcomingRecap([excluded], device, now), undefined)
  assert.equal(upcomingRecap([next], { ...device, state: 'REVOKED' }, now), undefined)
})
