import assert from 'node:assert/strict'
import test from 'node:test'
import { bindingCommand, importCommand, importProjects, meetingOptions } from '../src/teamops/welink.ts'

const device = { id: 'pc', state: 'ACTIVE', capabilities: ['LIST', 'IMPORT'] }
const budget = { id: 'budget', unitId: 'a', status: 'ACTIVE' }
const audit = { id: 'audit', unitId: 'b', status: 'ACTIVE' }
const directory = {
  projects: [budget, audit, { ...budget, id: 'hidden' }, { ...audit, id: 'past', status: 'ARCHIVED' }],
  managedProjects: ['budget', 'audit', 'past'],
}
const projects = importProjects(directory)
const source = { id: 'review', title: '周会', heldAt: '2026-05-15T01:00:00Z', seriesId: 'weekly' }
const list = {
  id: 'list', deviceId: device.id, kind: 'LIST', state: 'SUCCEEDED', expiresAt: '2099-05-15T01:00:00Z',
  meetings: [source],
}
const series = { id: 'all', deviceId: device.id, scope: 'SERIES', projectId: 'budget', unitId: 'a' }
const single = { id: 'one', deviceId: device.id, scope: 'OCCURRENCE', projectId: 'audit', unitId: 'b' }
const inherited = { ...source, bindingId: series.id, seriesBindingId: series.id }
const exception = { ...inherited, bindingId: single.id }
const bindings = [single, series]

test('binding uses an active owned listing and sends only the selection and project, never transcript consent', () => {
  const bind = (scope, job = list, target = 'budget', pc = device) =>
    bindingCommand(pc, [job], directory, 'list', 'review', target, scope, bindings)
  for (const scope of ['SERIES', 'OCCURRENCE']) {
    assert.deepEqual(bind(scope), {
      confirmed: true, listJobId: 'list', meetingId: 'review', projectId: 'budget', unitId: 'a', scope,
    })
    for (const change of [
      { deviceId: 'other' }, { id: 'different' }, { state: 'RUNNING' }, { expiresAt: '2000-01-01T00:00:00Z' },
      { meetings: [] }, { meetings: [exception] },
    ]) assert.throws(() => bind(scope, { ...list, ...change }))
    for (const target of ['', 'past', 'hidden']) assert.throws(() => bind(scope, list, target))
    assert.throws(() => bind(scope, list, 'budget', { ...device, state: 'REVOKED' }))
  }
  const oneOff = { ...list, meetings: [{ ...source, seriesId: undefined }] }
  assert.throws(() => bind('SERIES', oneOff))
  assert.equal(bind('OCCURRENCE', oneOff).scope, 'OCCURRENCE')
  assert.throws(() => bind('UNKNOWN'))
})

test('only a resolved binding preselects the ordinary assistant, while the project picker stays pinned', () => {
  const options = (meeting, pinned) => meetingOptions(meeting, 'pc', projects, bindings, pinned)
  assert.equal(options(source).project, undefined)
  assert.equal(options(source, 'audit').project, audit)
  assert.equal(options(inherited).project, budget)
  assert.equal(options(inherited, 'audit').canImport, false)
  assert.equal(options(inherited, 'audit').canBindOccurrence, true)
  assert.equal(options(inherited, 'audit').canBindSeries, false)
  assert.equal(options(exception).project, audit)
  assert.equal(options(exception).series, budget)
  assert.equal(options(exception, 'budget').canImport, false)
  assert.equal(options(exception, 'audit').canImport, true)
  assert.equal(options(source, 'hidden').canImport, false)
})

test('lost access to an exception never falls back to the series or the only project', () => {
  const unavailable = { ...inherited, bindingId: undefined, bindingUnavailable: true }
  for (const meeting of [exception, unavailable]) {
    const result = meetingOptions(meeting, 'pc', [budget], [series])
    assert.equal(result.canImport, false)
    assert.equal(result.project, undefined)
    assert.equal(result.unavailable, true)
  }
  const replacement = meetingOptions(unavailable, 'pc', [budget], [series], 'budget')
  assert.equal(replacement.canBindOccurrence, true)
  assert.equal(replacement.canBindSeries, false)
  assert.equal(replacement.canImport, false)
  assert.equal(meetingOptions(inherited, 'other', [budget], bindings).canImport, false)
  assert.equal(meetingOptions(inherited, 'pc', [{ ...budget, unitId: 'new' }], bindings).canImport, false)
})

test('import requires separate permission and the exact binding reviewed before polling', () => {
  const capture = (meeting, reviewedId, project = 'budget', consent = true) =>
    importCommand(device, [{ ...list, meetings: [meeting] }], directory, 'list', 'review', project, consent, false,
      bindings, reviewedId)
  assert.deepEqual(capture(inherited, series.id), {
    confirmed: true, kind: 'IMPORT', listJobId: 'list', meetingId: 'review', projectId: 'budget',
    unitId: 'a', consent: true, allowModel: false, bindingId: series.id,
  })
  assert.throws(() => capture(inherited, series.id, 'budget', false))
  assert.throws(() => capture(inherited, series.id, 'audit'))
  assert.throws(() => capture(inherited, ''))
  assert.throws(() => capture(source, series.id))
  assert.throws(() => capture(exception, series.id, 'audit'))
  assert.throws(() => capture({ ...source, bindingUnavailable: true }, ''))
})
