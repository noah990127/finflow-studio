import assert from 'node:assert/strict'
import test from 'node:test'
import { availableMaterials, fillGoal, materialPrompt, personalSpace, suggestions } from '../src/domain/personalStart.ts'

test('quick starts can replace an untouched suggestion but retain personal notes', () => {
  const [report, plan] = suggestions.map(item => item.text)
  assert.equal(fillGoal('', report), report)
  assert.equal(fillGoal(report, plan), plan)
  const note = report + '\n已处理 12 个请求'
  assert.equal(fillGoal(note, plan), note + '\n\n' + plan)
  assert.equal(fillGoal(note, report), note)
  assert.equal(fillGoal('   ', plan), plan)
})

test('only user-visible, ready files from this project can start a draft', () => {
  const item = { id: '1', projectId: 'mine', currentVersion: 3, resourceType: 'DATA_FILE', status: 'READY' }
  const inputs = [item, { ...item, id: '2', resourceType: 'KNOWLEDGE_FILE' }, { ...item, id: '3', resourceType: 'DATASET', status: 'SUCCEEDED' }]
  const resources = [...inputs, { ...item, id: '4' }, { ...item, projectId: 'other' }, { ...item, status: 'FAILED' },
    { ...item, currentVersion: 0 }, { ...item, status: 'PROCESSING' }, { ...item, resourceType: 'WEB_URL' },
    { ...item, resourceType: 'API_CONNECTION' }, { ...item, resourceType: 'DATABASE_CONNECTION' }]
  const available = availableMaterials('mine', resources, new Set(['4']))
  assert.deepEqual(available, inputs)
  const unparsed = resources.filter(item => ['FAILED', 'PROCESSING'].includes(item.status))
  const inProgress = availableMaterials('mine', [...resources,
    { ...item, id: '5', resourceType: 'DATASET', status: 'FAILED' },
    { ...item, id: '6', projectId: 'other', status: 'PROCESSING' }], new Set(['4']), true)
  assert.deepEqual(inProgress, [...inputs, ...unparsed])
  assert.equal(availableMaterials('', resources, new Set()).length, 0)
})

test('a file-based draft contains the reviewed version and quotes the name without injecting new lines', () => {
  const source = { name: '摘要 "A"\n.txt', currentVersion: 5, resourceType: 'KNOWLEDGE_FILE' }
  const prompt = materialPrompt(source)
  assert.ok(prompt.includes(JSON.stringify(source.name)))
  assert.match(prompt, /第 5 版/)
  assert.doesNotMatch(prompt, /\n/)
  assert.match(prompt, /注明出处/)
  assert.match(materialPrompt({ ...source, resourceType: 'DATASET' }), /数据口径/)
  assert.match(materialPrompt({ ...source, resourceType: 'DELIVERABLE', name: '销售数据.csv' }), /数据口径/)
  const user = '帮我准备评审中的问题'
  const appended = materialPrompt(source, user)
  assert.ok(appended.startsWith(user))
  assert.ok(appended.includes(JSON.stringify(source.name)))
  assert.equal(materialPrompt(source, appended), appended)
  assert.doesNotMatch(appended, /一页摘要/)
})

test('a fresh home never selects a business project or falls back to a stale tab', t => {
  const other = { id: 'business', name: '研发周会', status: 'ACTIVE' }
  const privateSpace = { id: 'own', name: '我的资料', status: 'ACTIVE', personalSpace: true }
  const old = Object.getOwnPropertyDescriptor(globalThis, 'sessionStorage')
  Object.defineProperty(globalThis, 'sessionStorage', { configurable: true, value: {
    getItem: () => other.id,
  } })
  t.after(() => {
    if (old) Object.defineProperty(globalThis, 'sessionStorage', old)
    else delete globalThis.sessionStorage
  })
  assert.equal(personalSpace([]), null)
  assert.equal(personalSpace([other]), null)
  assert.equal(personalSpace([other, privateSpace]), privateSpace)
  assert.equal(personalSpace([{ ...privateSpace, status: 'DELETED' }, other]), null)
})

test('a same-name project cannot receive implicit drafts, including after renaming the private space', () => {
  const custom = { id: 'work', name: '个人空间', status: 'ACTIVE', personalSpace: false }
  const own = { id: 'own', name: '新名称', status: 'ACTIVE', personalSpace: true }
  assert.equal(personalSpace([custom]), null)
  assert.equal(personalSpace([custom, own]), own)
})
