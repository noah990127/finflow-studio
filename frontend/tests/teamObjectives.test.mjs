import test from 'node:test'
import assert from 'node:assert/strict'
import { definitionBody, missingMeasurement, newDefinition, objectiveSummary, quantity, remaining, reportBody, variance } from '../src/teamops/objectives.ts'
import { toLocal } from '../src/teamops/formSupport.ts'

const item = {
  id: 'm', projectId: 'p', name: '响应时长', source: 'MANUAL', unit: '小时',
  baseline: 3.5, target: 1, actual: 2.5, version: 4, reporter: 'peter', canReport: true,
  createdAt: '2023-01-01T00:00:00.000Z', dueAt: '2028-01-01T00:00:33.000Z',
  observedAt: '2024-01-01T12:05:45.000Z', state: 'ON_TRACK', hasReport: true,
}
const future = toLocal('2099-01-01T00:00:00.000Z')

test('missing measurements are separate from results and zero is a valid measurement', () => {
  assert.equal(missingMeasurement({ ...item, hasReport: false }), true)
  assert.equal(missingMeasurement({ ...item, actual: 0 }), false)
  assert.equal(missingMeasurement({ ...item, actual: 0, source: 'ACCEPTED_TASKS', hasReport: false }), false)
  assert.equal(objectiveSummary(3, 1, 1), '有数据的目标 2 · 达标 1 · 待填报 1')
  assert.equal(objectiveSummary(2, 0, 2), '目标待填报 2')
  assert.equal(objectiveSummary(1, 0), '目标达成 0 / 1')
})

const fields = { ...newDefinition(), name: ' 收入 ', unit: '万元', baseline: '-21.1234', target: '0', dueAt: future }

test('increasing and decreasing objectives preserve zero, sign, unit and up to four decimal places', () => {
  assert.deepEqual(definitionBody(fields, null), {
    name: '收入', unit: '万元', baseline: -21.1234, target: 0,
    dueAt: '2099-01-01T00:00:00.000Z', source: 'MANUAL', reporter: '', confirmed: true,
  })
  const target = definitionBody({ ...fields, baseline: '3', target: '.25', reporter: 'neo' }, null)
  assert.equal(target.target, 0.25)
  assert.equal(target.reporter, 'neo')
  for (const invalid of ['3', '1.12345', '12e2', '', ' ', '-', 'NaN', '3元', '-1000000000']) {
    assert.throws(() => definitionBody({ ...fields, baseline: '3', target: invalid }, 100), /目标值/)
  }
  assert.throws(() => definitionBody({ ...fields, dueAt: '2010-01-01T01:01' }, 0), /日期/)
})

test('automated task counts use the accepted baseline and omit any prior manual reporter', () => {
  const auto = { ...fields, source: 'ACCEPTED_TASKS', target: '13', reporter: 'neo' }
  assert.deepEqual(definitionBody(auto, 12), {
    name: '收入', unit: '项', baseline: 12, target: 13, source: 'ACCEPTED_TASKS',
    reporter: '', dueAt: '2099-01-01T00:00:00.000Z', confirmed: true,
  })
  for (const target of ['12', '11', '13.01']) assert.throws(() => definitionBody({ ...auto, target }, 12))
  assert.throws(() => definitionBody(auto, null))
})

test('edits preserve version, exact timestamp, original baseline, unit and source', () => {
  const edit = { ...newDefinition(item), baseline: '0', target: '2', unit: '天', source: 'ACCEPTED_TASKS' }
  assert.deepEqual(definitionBody(edit, 12, item), {
    version: 4, confirmed: true, name: item.name, target: 2, dueAt: item.dueAt, reporter: 'peter',
  })
  assert.throws(() => definitionBody({ ...edit, target: '3.5' }, 12, item))
  assert.throws(() => definitionBody({ ...edit, dueAt: '2020-01-01T12:00' }, 12, item))
})

test('reporting checks access, provenance, measurement precision and time while preserving the displayed version', () => {
  const form = { actual: '1.01', evidence: ' 工单统计 ', observedAt: toLocal(item.observedAt) }
  assert.deepEqual(reportBody(item, form), {
    actual: 1.01, observedAt: item.observedAt, evidence: '工单统计', version: 4, confirmed: true,
  })
  for (const change of [{ canReport: false }, { source: 'ACCEPTED_TASKS' }, { state: 'ARCHIVED' }])
    assert.throws(() => reportBody({ ...item, ...change }, form))
  for (const change of [{ actual: '' }, { evidence: '  ' }, { evidence: '甲'.repeat(1001) }, { observedAt: future }])
    assert.throws(() => reportBody(item, { ...form, ...change }))
  const historical = { ...form, observedAt: '2020-01-01T12:00' }
  assert.throws(() => reportBody(item, historical))
  assert.equal(reportBody({ ...item, hasReport: false }, historical).actual, 1.01)
})

test('target gaps retain direction, excess and percentage-point units separately from time-based deviation', () => {
  assert.equal(quantity(1.2345, '%'), '1.2345%')
  assert.equal(remaining({ ...item, gap: 1.5 }), '还需降低 1.5 小时')
  assert.equal(remaining({ ...item, baseline: 0, unit: '%', gap: 0.1 }), '还需提高 0.1 个百分点')
  assert.equal(remaining({ ...item, gap: -1 }), '超出目标 1 小时')
  assert.equal(remaining({ ...item, gap: 0 }), '达到目标值')
  assert.equal(variance(-12.5), '落后 12.5 个百分点')
  assert.equal(variance(0), '与计划持平')
})
