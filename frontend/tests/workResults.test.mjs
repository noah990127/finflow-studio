import test from 'node:test'
import assert from 'node:assert/strict'
import { workResults, resultTableView } from '../src/domain/workResults.ts'

const output = (id, version = 1) => ({ resourceId: id, version, name: id + '.md', type: 'FILE' })
const run = (id, status, version) => ({ id, definitionId: 'd1', status, createdAt: `2026-11-${version + 10}T00:00:00Z`, stages: [{ id: 'report', status: 'SUCCEEDED', inputs: [], output: output(id, version) }] })
const definition = { id: 'd1', implementation: { steps: [{ id: 'report', outputName: 'Report' }], results: [{ stepId: 'report', title: '分析报告', scope: 'PER_RUN' }] } }
const work = { id: 'work', createdAt: '2026-11-01T00:00:00Z', stages: [] }
test('new partial results are visible and previous successful versions remain available', () => {
  for (const status of ['RUNNING', 'FAILED', 'CANCELED', 'WAITING_INPUT']) {
    const results = workResults(work, { definition, runs: [run('new', status, 2), run('old', 'SUCCEEDED', 1)] })
    assert.equal(results[0].key, 'report')
    assert.equal(results[0].versions[0].ref.resourceId, 'new')
    assert.equal(results[0].versions[0].status, 'PARTIAL')
    assert.equal(results[0].versions[1].ref.resourceId, 'old')
    assert.equal(results[0].versions[1].status, 'SUCCEEDED')
  }
})
test('result contracts preserve execution-specific versions and reject foreign definitions', () => {
  const results = workResults(work, { definition, runs: [{ ...run('foreign', 'SUCCEEDED', 3), definitionId: 'd2' }, run('r2', 'SUCCEEDED', 2), run('r1', 'SUCCEEDED', 1)] })
  assert.deepEqual(results[0].versions.map(v => v.ref.version), [2, 1])
  assert.equal(results[0].scope, 'PER_RUN')
})
test('unexecuted definitions show an honest empty slot rather than fabricated output', () => {
  assert.deepEqual(workResults(work, { definition, runs: [] })[0].versions, [])
})
test('legacy maintained resources are detected by versioned input/output identity, never business names', () => {
  const def = { id: 'd1', implementation: { steps: [{ id: 'update', outputName: 'Data' }, { id: 'report', outputName: 'Receipt' }], businessStages: [{ title: 'Work', outcomes: [{ stepId: 'update', role: 'SUPPORTING' }, { stepId: 'report', role: 'PRIMARY' }] }] } }
  const r = run('receipt', 'SUCCEEDED', 1)
  r.stages.unshift({ id: 'update', status: 'SUCCEEDED', inputs: [output('data', 1)], output: output('data', 2) })
  const results = workResults(work, { definition: def, runs: [r] })
  assert.equal(results[0].key, 'report')
  assert.equal(results[1].key, 'update'); assert.equal(results[1].scope, 'CURRENT')
})
test('legacy internal files are never promoted to the main results', () => {
  const results = workResults({ ...work, stages: [{ id: 's1', outputs: [{ ...output('secret'), role: 'INTERNAL' }, { ...output('receipt'), role: 'PRIMARY' }] }] })
  assert.equal(results.length, 1)
  assert.equal(results[0].versions[0].ref.resourceId, 'receipt')
})
test('table presentation uses the tool contract rather than guessing column names', () => {
  const state = { definition: { implementation: { steps: [{ id: 'save', kind: 'TOOL', code: JSON.stringify({ tool: 'table.update', arguments: { sheet: 'Orders', keyColumn: 'record_key', ownerColumn: 'submitted_by' } }) }] } } }
  assert.deepEqual(resultTableView(state, 'save'), { sheet: 'Orders', hiddenColumns: ['record_key', 'submitted_by'] })
  assert.equal(resultTableView(state, 'unknown'), undefined)
  state.definition.implementation.steps[0].code = 'invalid JSON'
  assert.equal(resultTableView(state, 'save'), undefined)
})

test('business stage selection scopes results without losing history or maintained resource semantics', () => {
  const def = { id: 'd1', implementation: {
    steps: [{ id: 'collect' }, { id: 'report' }],
    results: [{ stepId: 'collect', title: '资料', scope: 'CURRENT' }, { stepId: 'report', title: '报告', scope: 'PER_RUN' }],
    businessStages: [
      { id: 'prepare', outcomes: [{ stepId: 'collect', role: 'PRIMARY' }] },
      { id: 'write', outcomes: [{ stepId: 'report', role: 'PRIMARY' }, { stepId: 'collect', role: 'INTERNAL' }] },
    ],
  } }
  const runs = [run('r2', 'SUCCEEDED', 2), run('r1', 'SUCCEEDED', 1)]
  for (const r of runs) r.stages.push({ id: 'collect', status: 'SUCCEEDED', inputs: [], output: output('sources', 1) })
  const state = { definition: def, runs }
  assert.deepEqual(workResults(work, state, 'prepare').map(r => r.key), ['collect'])
  const reports = workResults(work, state, 'write')
  assert.deepEqual(reports.map(r => r.key), ['report'])
  assert.deepEqual(reports[0].versions.map(v => v.ref.version), [2, 1])
  assert.equal(workResults(work, state, 'prepare')[0].scope, 'CURRENT')
  assert.deepEqual(workResults(work, state, 'missing'), [])
  assert.equal(workResults(work, state).length, 2)
})

test('legacy stage selection never borrows another stage output', () => {
  const legacy = { ...work, stages: [
    { id: 'first', outputs: [{ ...output('one'), role: 'PRIMARY' }] },
    { id: 'second', outputs: [{ ...output('two'), role: 'PRIMARY' }] },
  ] }
  assert.deepEqual(workResults(legacy, null, 'second').map(r => r.versions[0].ref.resourceId), ['two'])
  assert.deepEqual(workResults(legacy, null, 'unknown'), [])
})

test('primary final business output precedes maintained spreadsheet regardless of declaration order',()=>{
 const d={id:'d',implementation:{steps:[{id:'sheet'},{id:'view'}],results:[{stepId:'sheet',title:'底稿',scope:'CURRENT'},{stepId:'view',title:'WBS',scope:'PER_RUN'}],businessStages:[{id:'tasks',outcomes:[{stepId:'sheet',role:'SUPPORTING'},{stepId:'view',role:'PRIMARY'}]}]}}
 assert.deepEqual(workResults(work,{definition:d,runs:[]},'tasks').map(r=>r.key),['view','sheet'])
})


test('publishing without replay preserves source-run artifacts and original execution identity', () => {
  const source = { ...work, status: 'SUCCEEDED', stages: [{ id: 'browser', outputs: [{ resourceId: 'source-report', version: 1, role: 'PRIMARY' }, { resourceId: 'script', version: 1, role: 'INTERNAL' }] }] }
  const state = { definition: { id: 'published', implementation: { steps: [{ id: 'browser' }], businessStages: [{ id: 'browser', outcomes: [{ stepId: 'browser', role: 'PRIMARY' }] }] } }, runs: [] }
  const results = workResults(source, state, 'browser')
  assert.equal(results.length, 1)
  assert.equal(results[0].versions[0].ref.resourceId, 'source-report')
  assert.equal(results[0].versions[0].runId, source.id)
  assert.equal(state.runs.length, 0)
})

test('partially completed workflow retains all accepted first-stage files after publication', () => {
  const source = { ...work, status: 'FAILED', result: { workStatus: 'MIXED_PARTIAL' }, stages: [
    { id: 'model', status: 'SUCCEEDED', outputs: [output('flow', 3), output('gaps', 3), output('report', 3), { ...output('private'), role: 'INTERNAL' }] },
    { id: 'delivery', status: 'FAILED', outputs: [] },
  ] }
  const def = { id: 'published', implementation: {
    steps: ['flow', 'gaps', 'report', 'send'].map(id => ({ id, outputName: id })),
    businessStages: [
      { id: 'model', outcomes: ['flow', 'gaps', 'report'].map(stepId => ({ stepId, role: 'PRIMARY' })) },
      { id: 'delivery', outcomes: [{ stepId: 'send', role: 'PRIMARY' }] },
    ],
  } }
  const state = { definition: def, runs: [], preparation: { state: 'NEEDS_VERIFICATION' } }
  const results = workResults(source, state, 'model')
  assert.deepEqual(results.map(r => r.versions[0].ref.resourceId).sort(), ['flow', 'gaps', 'report'])
  assert.ok(results.every(r => r.scope === 'PER_RUN' && r.versions[0].ref.version === 3 && r.versions[0].status === 'SUCCEEDED' && r.versions[0].runId === source.id))
  assert.ok(workResults(source, state, 'delivery').every(r => r.versions.length === 0))
  const unrelated = { ...run('delivery-attempt', 'FAILED', 1), definitionId: def.id, stages: [{ id: 'send', output: output('delivery-receipt'), status: 'FAILED', inputs: [] }] }
  assert.deepEqual(workResults(source, { ...state, runs: [unrelated] }, 'model'), results)
  const replay = { ...run('replay', 'SUCCEEDED', 4), definitionId: def.id, stages: ['flow', 'gaps', 'report'].map(id => ({ id, output: output(`new-${id}`, 4), status: 'SUCCEEDED', inputs: [] })) }
  assert.deepEqual(workResults(source, { ...state, runs: [replay] }, 'model').map(r => r.versions[0].ref.resourceId).sort(), ['new-flow', 'new-gaps', 'new-report'])
})

test('browser replay displays actual delivered files and preserves their execution versions', () => {
  const recent = run('log2', 'SUCCEEDED', 2)
  recent.stages[0].output.deliverables = [output('hot_list_today'), output('table_today')]
  const old = run('log1', 'SUCCEEDED', 1)
  old.stages[0].output.deliverables = [output('hot_list_yesterday'), output('table_yesterday')]
  const results = workResults(work, { definition, runs: [recent, old] })
  assert.equal(results.length, 2)
  assert.equal(results[0].title, 'hot_list_today.md')
  assert.deepEqual(results[0].versions.map(v => v.ref.resourceId), ['hot_list_today', 'hot_list_yesterday'])
  assert.deepEqual(results[1].versions.map(v => v.ref.resourceId), ['table_today', 'table_yesterday'])
  assert.ok(results.flatMap(r => r.versions).every(v => !v.ref.resourceId.startsWith('log')))
})

test('successful browser action without files never promotes its execution log to a deliverable', () => {
  const current = run('log', 'SUCCEEDED', 2)
  current.stages[0].output.deliverables = []
  assert.deepEqual(workResults(work, { definition, runs: [current] }), [])
})
test('unfinished generation shows its committed files rather than old fixed run files', () => {
  const current={...work,id:'generation-run',stages:[{id:'model',status:'FAILED',outputs:[{...output('saved-report'),role:'PRIMARY'},{...output('shared-facts'),role:'INTERNAL'}]}]}
  const result=workResults(current,{definition,runs:[run('old','SUCCEEDED',1)],preparation:{state:'RESUME_GENERATION'}})
  assert.equal(result.length,1)
  assert.equal(result[0].versions[0].ref.resourceId,'saved-report')
  assert.equal(result[0].versions[0].status,'PARTIAL')
})

test('successful retries of the same immutable file do not duplicate the version picker', () => {
  const retry = run('retry','SUCCEEDED',2)
  const earlier = run('earlier','SUCCEEDED',2)
  retry.stages[0].output = earlier.stages[0].output
  const other = run('different-file','SUCCEEDED',2)
  const results = workResults(work, { definition, runs: [retry, earlier, other] })
  assert.deepEqual(results[0].versions.map(v => v.runId), ['retry','different-file'])
})
