import test from 'node:test'
import assert from 'node:assert/strict'
import { browserProgressSteps, businessProgressSteps, progressStepState } from '../src/domain/progressSteps.ts'

test('successful submission never implies verified delivery', () => {
  const steps = browserProgressSteps([
    { id: 'submit', title: '提交操作', status: 'SUCCEEDED', detail: '结果仍需核验', completed: 1, total: 1 },
    { id: 'verify', title: '核验结果', status: 'CANCELED', completed: 0, total: 1 },
  ])
  assert.equal(progressStepState(steps[0]).label, '动作已执行')
  assert.equal(steps[0].detail, '结果仍需核验')
  assert.equal(progressStepState(steps[1]).label, '已停止')
  assert.notEqual(progressStepState(steps[1]).tone, 'succeeded')
})

test('both sources use the same completion and running states', () => {
  for (const status of ['SUCCEEDED', 'RUNNING', 'WAITING_INPUT', 'FAILED', 'PENDING']) {
    const [business] = businessProgressSteps([{ id: 'read', title: '读取资料', status, inputs: [], outputs: [] }])
    const [browser] = browserProgressSteps([{ id: 'read', title: '读取资料', status, completed: 0, total: 1 }])
    assert.deepEqual(progressStepState(business), progressStepState(browser))
  }
})

test('unknown status is explicit and cannot appear completed or running', () => {
  assert.deepEqual(progressStepState({ id: 'x', title: '未知步骤', status: 'NEW_STATE' }), { label: '状态待核验', tone: 'pending', marker: '?' })
})


test('running step has a dedicated non-error marker and label', async () => {
  const {readFileSync} = await import('node:fs')
  assert.equal(progressStepState({id:'s',title:'分析',status:'RUNNING'}).label, '正在执行')
  assert.equal(progressStepState({id:'s',title:'分析',status:'RUNNING'}).tone, 'running')
  const source=readFileSync(new URL('../src/components/ProgressSteps.vue',import.meta.url),'utf8')
  assert.match(source, /<LoaderCircle v-if="item.state.tone === 'running'"/)
})
