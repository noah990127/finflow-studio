import assert from 'node:assert/strict'
import test from 'node:test'
import { calendarCommand, canAssociate, canDeliver, deliveryCommand, linkCommand, ruleCommand, weTaskOrigin } from '../src/teamops/connectors.ts'

const preview = {
  version: 2, state: 'READY', canSend: true, fingerprint: 'preview-v2',
  recipients: ['guest@example.invalid'], body: '纪要正文', subject: '已发布的会议',
}
const link = { linked: false, canLink: true, needsReconciliation: false }

test('WeTask receipts describe only the current inbound revision, not remote convergence', () => {
  const linked = { ...link, canLink: false, linked: true, source: 'LOCAL', taskVersion: 4, syncedAt: null }
  assert.equal(weTaskOrigin(linked, 4).label, '已关联')
  assert.equal(weTaskOrigin(linked, 4).received, false)
  const inbound = { ...linked, source: 'WETASK', taskVersion: 5, syncedAt: '2026-06-18T16:00:00Z' }
  assert.equal(weTaskOrigin(inbound, 5).label, '已回传')
  assert.equal(weTaskOrigin(inbound, 5).received, true)
  const local = { ...inbound, source: 'LOCAL', taskVersion: 6 }
  assert.equal(weTaskOrigin(local, 6).label, '工作台有更新')
  assert.equal(weTaskOrigin(local, 6).received, false)
  assert.equal(weTaskOrigin(inbound, 6).label, '状态待刷新')
  assert.equal(weTaskOrigin({ ...inbound, needsReconciliation: true }, 5).label, '待核对')
  for (const item of [undefined, { ...inbound, needsReconciliation: true }, { ...inbound, source: undefined },
    { ...inbound, syncedAt: null }, { ...inbound, taskVersion: undefined }, { ...inbound, taskVersion: 4 }]) {
    assert.equal(weTaskOrigin(item, 5).received, false)
  }
})

test('approval sends only the server preview reference and the exact version reviewed', () => {
  assert.deepEqual(deliveryCommand(preview, { ...preview }, 2), {
    version: 2, fingerprint: 'preview-v2', confirmed: true,
  })
  assert.throws(() => deliveryCommand(preview, { ...preview, fingerprint: 'new-address' }, 2))
  assert.throws(() => deliveryCommand(preview, { ...preview, version: 3 }, 3))
  assert.throws(() => deliveryCommand(preview, preview, 1))
  assert.throws(() => deliveryCommand(preview, { ...preview, canSend: false }, 2))
  assert.equal(canDeliver({ ...preview, fingerprint: '' }, 2), false)
})

test('queued, in-flight, uncertain, linked and delivered items never offer another action', () => {
  for (const state of ['QUEUED', 'LEASED', 'SENT', 'UNCERTAIN', 'LINKED', 'UNKNOWN']) {
    const next = { ...preview, state }
    assert.throws(() => deliveryCommand(preview, next, 2))
    assert.equal(canAssociate(next, link), false)
  }
  for (const state of ['FAILED', 'CANCELLED']) {
    assert.equal(canDeliver({ ...preview, state }, 2), true)
    assert.equal(canDeliver({ ...preview, state, canSend: false }, 2), false)
  }
  assert.equal(canDeliver({ ...preview, state: 'UNAVAILABLE' }, 2), false)
})

test('a manual link requires server permission, an unlinked task and an unambiguous ID', () => {
  assert.equal(canAssociate(preview, link), true)
  assert.equal(canAssociate(preview), false)
  for (const flag of [{ linked: true }, { canLink: false }, { needsReconciliation: true }]) {
    assert.equal(canAssociate(preview, { ...link, ...flag }), false)
  }
  assert.deepEqual(linkCommand('  WT-987:team/project_1.2@A ', 7), {
    externalId: 'WT-987:team/project_1.2@A', version: 7, confirmed: true,
  })
  assert.equal(linkCommand('a'.repeat(160), 1).externalId.length, 160)
  for (const id of ['', ' ', 'abc def', 'wt?task=1', 'abc\u0000def', 'a'.repeat(161)]) assert.throws(() => linkCommand(id, 7))
})

test('automatic assignment changes keep the reviewed scope, version and enabled state', () => {
  const rule = { enabled: true, days: 1, criteria: '  提交明细\n并核对差异  ', version: 0 }
  assert.deepEqual(ruleCommand('finance', 'budget', rule), {
    unitId: 'finance', projectId: 'budget', enabled: true, days: 1, criteria: '提交明细\n并核对差异', version: 0, confirmed: true,
  })
  const disabled = { enabled: false, days: 30, criteria: '反馈处理结果', version: 7 }
  assert.deepEqual(ruleCommand('finance', '', disabled), {
    unitId: 'finance', projectId: '', enabled: false, days: 30, criteria: '反馈处理结果', version: 7, confirmed: true,
  })
})

test('meeting rules require 1–30 whole days and 1–240 characters after trimming', () => {
  const rule = { enabled: true, days: 3, criteria: '核', version: 1 }
  for (const days of [0, -1, 1.5, 31, NaN, Infinity, '', '3']) {
    assert.throws(() => ruleCommand('finance', '', { ...rule, days }), /默认期限/)
  }
  for (const criteria of ['', ' \n\t ', '核'.repeat(241)]) {
    assert.throws(() => ruleCommand('finance', '', { ...rule, criteria }), /验收标准/)
  }
  for (const criteria of ['核', '核'.repeat(240)]) {
    assert.equal(ruleCommand('finance', '', { ...rule, criteria: ' ' + criteria + ' ' }).criteria, criteria)
  }
})

const appointment = {
  externalId: 'event-9', version: 12, seriesId: 'series-2', projectId: 'prior',
  title: '项目例会', startsAt: '2030-01-01T01:00:00Z', endsAt: '2030-01-01T02:00:00Z', timeZone: 'Asia/Shanghai',
  binding: 'SERIES', instanceVersion: 3, seriesVersion: 7,
}

test('calendar changes use the reviewed event and the chosen binding version, including after clearing', () => {
  assert.deepEqual(calendarCommand(appointment, 'INSTANCE', 'budget'), {
    externalId: 'event-9', calendarVersion: 12, kind: 'INSTANCE', projectId: 'budget', version: 3, confirmed: true,
  })
  const cleared = { ...appointment, binding: '', projectId: '' }
  assert.deepEqual(calendarCommand(cleared, 'SERIES', 'forecast'), {
    externalId: 'event-9', calendarVersion: 12, kind: 'SERIES', projectId: 'forecast', version: 7, confirmed: true,
  })
  const first = { ...cleared, version: 1, instanceVersion: 0, seriesVersion: 0 }
  assert.equal(calendarCommand(first, 'INSTANCE', 'budget').version, 0)
  assert.equal(calendarCommand(first, 'SERIES', 'budget').version, 0)
})

test('only the active binding can be cleared, even when its project is no longer visible', () => {
  for (const kind of ['INSTANCE', 'SERIES']) {
    const active = { ...appointment, binding: kind, projectId: '' }
    assert.deepEqual(calendarCommand(active, kind, ''), {
      externalId: 'event-9', calendarVersion: 12, kind, projectId: '', version: kind === 'INSTANCE' ? 3 : 7, confirmed: true,
    })
    assert.throws(() => calendarCommand(active, kind === 'INSTANCE' ? 'SERIES' : 'INSTANCE', ''))
    assert.throws(() => calendarCommand({ ...active, binding: '' }, kind, ''))
  }
})

test('calendar commands reject unknown kinds, missing series and invalid versions', () => {
  assert.throws(() => calendarCommand(appointment, 'ALL', 'budget'))
  for (const seriesId of [undefined, '']) {
    const single = { ...appointment, binding: '', projectId: '', seriesId }
    assert.throws(() => calendarCommand(single, 'SERIES', 'budget'))
    assert.equal(calendarCommand(single, 'INSTANCE', 'budget').kind, 'INSTANCE')
  }
  assert.throws(() => calendarCommand({ ...appointment, version: 0 }, 'INSTANCE', 'budget'))
  for (const version of [-1, 1.5, Number.MAX_SAFE_INTEGER + 1, NaN, Infinity, undefined, '1']) {
    assert.throws(() => calendarCommand({ ...appointment, version }, 'SERIES', 'budget'))
    assert.throws(() => calendarCommand({ ...appointment, instanceVersion: version }, 'INSTANCE', 'budget'))
    assert.throws(() => calendarCommand({ ...appointment, seriesVersion: version }, 'SERIES', 'budget'))
  }
})
