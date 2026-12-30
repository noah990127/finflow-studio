import assert from 'node:assert/strict'
import test from 'node:test'
import { allowedWork, automaticReview, takeOverCommand, retryAutomationCommand, workKey, workCommand, workActionPath, workFeedback, workLocked, selectedArtifact,
  pendingWorkRequest, pendingWork, workBody, workFileIssue } from '../src/teamops/weTaskWork.ts'
import { prepareCrewRun } from '../src/domain/agentCrewRun.ts'

const identity = { tenantId: 'A', projectKey: 'outside', externalId: 'WT-1' }
const item = { ...identity, title: '个人任务', description: '仅本人可见', version: 8, actions: ['PROGRESS', 'BLOCK', 'SUBMIT'] }
const progress = { version: 8, action: 'PROGRESS', progress: 0, note: ' 已核对 ' }
const submit = { version: 8, action: 'SUBMIT', note: '' }
const artifact = { sessionId: 'personal', runId: 'run', version: 2, name: 'result.docx' }

test('the site-wide personal inbox never treats upstream versions or actions as team grants', () => {
  const standalone = { ...item, tenantId: 'personal', automation: { state: 'REVIEW' } }
  assert.deepEqual(allowedWork(standalone), [])
  assert.equal(workCommand(standalone, progress), undefined)
  assert.equal(takeOverCommand(standalone), undefined)
  assert.notEqual(workKey(standalone), workKey(item))
})

test('taking over stops only the displayed automation before submission and sends no AI data', () => {
  for (const state of ['ROUTING', 'GATHERING', 'QUEUED', 'RUNNING', 'REVIEW']) {
    const automation = { state, memberName: '私人助手', runId: 'r' }
    assert.deepEqual(takeOverCommand({ ...item, automation }), { ...identity, version: 8, confirmed: true })
    assert.equal(takeOverCommand({ ...item, version: 0, automation }), undefined)
  }
  for (const state of ['MANUAL', 'STOPPED', 'SUBMITTING', 'SUBMITTED', 'UNKNOWN'])
    assert.equal(takeOverCommand({ ...item, automation: { state } }), undefined)
})

test('only a server-designated, unstarted job can be matched again after authorization', () => {
  const automation = { state: 'MANUAL', retryable: true, sources: ['MAIL'] }
  const allowed = { ...item, automation }
  assert.deepEqual(retryAutomationCommand(allowed), { ...identity, version: 8, confirmed: true })
  for (const change of [{ retryable: false }, { retryable: 1 }, { state: 'STOPPED' }, { state: 'GATHERING' }, { runId: 'active' }])
    assert.equal(retryAutomationCommand({ ...item, automation: { ...automation, ...change } }), undefined)
  assert.equal(retryAutomationCommand({ ...allowed, actions: ['SUBMIT'] }), undefined)
  assert.equal(retryAutomationCommand({ ...allowed, version: 0 }), undefined)
})

test('a review keeps the server-issued file format, checks it against the job and sends only pinned identifiers', () => {
  for (const format of ['docx','xlsx','pptx','pdf']) {
    const automation = { format, state: 'REVIEW', sessionId: 'personal', runId: 'run', sources: ['BROWSER'] }
    const current = { ...item, automation }
    const run = { id: 'run', status: 'SUCCEEDED', completed: 1, total: 1, outputs: ['内部文稿'], crew: { roles: [{}] },
      work: { wetaskVersion: 7, output: { name: 'review', format, version: 2 } } }
    const review = automaticReview(current, run)
    assert.deepEqual(review.file, { ...artifact, name: 'review.' + format })
    assert.deepEqual(workCommand(current, { ...submit, artifact: review.file }),
      { ...identity, version: 8, action: 'SUBMIT', confirmed: true, sessionId: 'personal', runId: 'run' })
    assert.equal(automaticReview({ ...current, automation: { ...automation, format: 'different' } }, run), undefined)
  }
})

test('multi-file approval pins every reviewed version without posting private content', () => {
  const formats = ['xlsx','pptx']
  const artifacts = formats.map((format, i) => ({ name: '客户跟进', format, resourceId: 'r' + i, projectId: 'mine',
    version: i + 1, checksum: 'sha256:' + String(i).repeat(64) }))
  const automation = { formats, format: 'xlsx', state: 'REVIEW', sessionId: 'personal', runId: 'run' }
  const current = { ...item, automation }
  const run = { id: 'run', status: 'SUCCEEDED', completed: 1, total: 1, outputs: ['仅本人可见'], crew: { roles: [{}] },
    work: { wetaskVersion: 7, output: artifacts[0], artifacts } }
  const review = automaticReview(current, run)
  assert.deepEqual(review.files.map(file => file.name), ['客户跟进.xlsx','客户跟进.pptx'])
  const command = workCommand(current, { ...submit, artifact: review.file })
  assert.deepEqual(command, { ...identity, version: 8, action: 'SUBMIT', confirmed: true, sessionId: 'personal', runId: 'run',
    reviewedArtifacts: artifacts.map(({ resourceId, version, checksum }) => ({ resourceId, version, checksum })) })
  assert.equal(workActionPath(command), '/actions/files')
  assert.equal(workCommand(current, { ...submit, artifact }), undefined)
  assert.equal(workCommand(current, { ...submit, artifact: { ...review.file, runId: 'new' } }), undefined)
  assert.equal(workCommand(current, { ...submit, note: 'skip' }), undefined)
  assert.equal(workActionPath(workCommand(item, { ...submit, artifact })), '/actions')
  assert.deepEqual(selectedArtifact('personal', run), review.file)
  for (const wrong of [['xlsx'], ['pptx', 'xlsx'], ['xlsx','pdf']])
    assert.equal(automaticReview({ ...current, automation: { ...automation, formats: wrong } }, run), undefined)
  assert.equal(automaticReview(current, { ...run, work: { ...run.work, artifacts: [] } }), undefined)
  assert.equal(workCommand(current, { ...submit, artifact: { ...review.file, files: review.files.slice(0, 1) } }), undefined)
  assert.equal(workCommand(current, { ...submit, artifact: { ...review.file, files: [...review.files].reverse() } }), undefined)
  assert.equal(workCommand(current, { ...submit, artifact: { ...review.file, files: [
    review.files[0], { ...review.files[1], checksum: '' },
  ] } }), undefined)
})

test('a decision list accompanying slides and a workbook must be reviewed and submitted in order', () => {
  const formats = ['pptx', 'xlsx', 'docx']
  const artifacts = formats.map((format, i) => ({ format, name: ['领导汇报', '任务明细', '待决策事项清单'][i],
    projectId: 'mine', resourceId: 'r' + i, version: 1, checksum: 'sha256:' + String(i).repeat(64) }))
  const automation = { formats, format: formats[0], state: 'REVIEW', sessionId: 'private', runId: 'run' }
  const current = { ...item, automation }
  const run = { id: 'run', status: 'SUCCEEDED', completed: 1, total: 1, outputs: ['周报'], crew: { roles: [{}] },
    work: { wetaskVersion: 7, output: artifacts[0], artifacts } }
  const review = automaticReview(current, run)
  assert.deepEqual(review.files.map(file => file.name), ['领导汇报.pptx', '任务明细.xlsx', '待决策事项清单.docx'])
  const command = workCommand(current, { ...submit, artifact: review.file })
  assert.equal(workActionPath(command), '/actions/files')
  assert.deepEqual(command.reviewedArtifacts, artifacts.map(({ resourceId, version, checksum }) => ({ resourceId, version, checksum })))
  for (const files of [review.files.slice(0, 2), [review.files[0], review.files[2], review.files[1]]])
    assert.equal(workCommand(current, { ...submit, artifact: { ...review.file, files } }), undefined)
})

test('a one-click approval pins the exact auto run and complete Word output, never the latest manual run', () => {
  const automation = { state: 'REVIEW', sessionId: 'personal', runId: 'run', reason: '选择原因' }
  const current = { ...item, automation }
  const run = { id: 'run', status: 'SUCCEEDED', completed: 1, total: 1, outputs: ['敏感正文'], crew: { roles: [{}] },
    work: { wetaskVersion: 7, output: { name: 'result.docx', version: 2 } } }
  const review = automaticReview(current, run)
  assert.deepEqual(review.file, artifact)
  assert.deepEqual(review.files.map(file => file.name), ['result.docx'])
  assert.equal(review.text, '敏感正文')
  assert.deepEqual(workCommand(current, { ...submit, artifact: review.file }),
    { ...identity, version: 8, action: 'SUBMIT', confirmed: true, sessionId: 'personal', runId: 'run' })
  for (const changed of [{ state: 'SUBMITTING' }, { runId: 'other' }, { sessionId: '' }])
    assert.equal(automaticReview({ ...current, automation: { ...automation, ...changed } }, run), undefined)
  for (const changed of [{ wetaskVersion: 9 }, { target: {} }, { report: {} }, { source: {} }, { submitted: true }, { output: null }])
    assert.equal(automaticReview(current, { ...run, work: { ...run.work, ...changed } }), undefined)
  for (const changed of [{ status: 'RUNNING' }, { outputs: [] }, { completed: 0 }, { id: 'manual' }])
    assert.equal(automaticReview(current, { ...run, ...changed }), undefined)
})

test('only the active project, stable version and permitted actions can be used', () => {
  assert.notEqual(workKey(item), workKey({ ...item, tenantId: 'B' }))
  assert.notEqual(workKey(item), workKey({ ...item, projectKey: 'other' }))
  assert.deepEqual(allowedWork({ ...item, version: 0 }), [])
  assert.deepEqual(allowedWork({ ...item, actions: ['delete','SUBMIT','SUBMIT'] }), ['SUBMIT'])
  assert.deepEqual(allowedWork({ ...item, actions: undefined }), [])
  assert.equal(workCommand(item, { ...progress, version: 7 }), undefined)
  assert.equal(workCommand(item, { ...progress, action: 'CLAIM' }), undefined)
  for (const action of ['CLAIM','RESUME']) {
    assert.deepEqual(workCommand({ ...item, actions: [action] }, { ...submit, action }),
      { ...identity, action, confirmed: true, version: 8 })
  }
})

test('progress and blockers send only the explicitly reviewed fields', () => {
  assert.deepEqual(workCommand(item, progress), { ...identity, action: 'PROGRESS', version: 8, progress: 0, note: '已核对', confirmed: true })
  assert.equal(workCommand(item, { ...progress, progress: 100 }).progress, 100)
  for (const bad of [101, -1, 32.1, NaN, '', '10', undefined]) assert.equal(workCommand(item, { ...progress, progress: bad }), undefined)
  assert.equal(workCommand(item, { ...progress, artifact }), undefined)
  assert.equal(workCommand(item, { ...progress, action: 'BLOCK', note: '  ' }), undefined)
  assert.deepEqual(workCommand(item, { ...progress, action: 'BLOCK' }),
    { ...identity, version: 8, action: 'BLOCK', note: '已核对', confirmed: true })
})

test('submission requires text or one file and never sends AI context, team targets or unreviewed data', () => {
  const file = new File(['abc'], 'result.csv')
  const agent = { ...submit, artifact }
  assert.equal(workCommand(item, submit), undefined)
  assert.equal(workCommand(item, { ...submit, note: '  ' }), undefined)
  assert.equal(workCommand(item, { ...submit, note: 'x'.repeat(4001) }), undefined)
  assert.equal(workCommand(item, { ...agent, file }), undefined)
  const text = workCommand(item, { ...submit, note: '本次成果' })
  assert.deepEqual(text, { ...identity, version: 8, action: 'SUBMIT', note: '本次成果', confirmed: true })
  const attachment = workCommand(item, agent)
  assert.deepEqual(attachment, { ...identity, version: 8, action: 'SUBMIT', sessionId: 'personal', runId: 'run', confirmed: true })
  assert.deepEqual(JSON.parse(workBody(attachment,'once')), { ...attachment, requestId: 'once' })
  const run = { id: artifact.runId, status: 'SUCCEEDED', work: { wetaskVersion: 8, output: { ...artifact, checksum: 'private' } } }
  assert.deepEqual(selectedArtifact(artifact.sessionId, run), artifact)
  for (const candidate of [{ ...run, status: 'RUNNING' }, { ...run, work: { ...run.work, target: {} } },
    { ...run, work: { ...run.work, wetaskVersion: undefined } }]) assert.equal(selectedArtifact('personal', candidate), undefined)
})

test('a local upload uses a bounded multipart request and a stable key for exact retries only', async () => {
  const limit = 20 * 1024 * 1024
  for (const name of ['a.CSV', 'a.pdf', 'c.DoCx', '文件.pptx', '静态表格.XLSX']) assert.equal(workFileIssue({ name, size: limit }), '')
  for (const size of [0, limit + 1]) assert.ok(workFileIssue({ name: 'a.pdf', size }))
  for (const name of ['macros.xlsm','../bad.xlsx','link.xlsx.exe']) assert.ok(workFileIssue({ name, size: 1024 }))
  const file = new File(['abc'], 'result.csv')
  const request = workCommand(item, { ...submit, file })
  assert.equal(workCommand(item, { ...submit, file: new File(['abc'], 'file.exe') }), undefined)
  const form = workBody(request, 'same', file)
  assert.equal(form.get('file'), file)
  assert.equal(form.get('command').type, 'application/json')
  assert.deepEqual(JSON.parse(await form.get('command').text()), { ...identity, action: 'SUBMIT', version: 8, requestId: 'same', confirmed: true })
  let sequence = 0
  const ids = pendingWorkRequest(() => String(++sequence))
  assert.equal(ids.id(request, file), ids.id({ ...request }, file))
  assert.equal(ids.id(request, new File(['xyz'], 'result.csv')), '2')
  assert.equal(ids.id(request), '3')
  ids.clear()
  assert.equal(ids.id(request), '4')
})

test('pending work and unsynchronized versions lock the edit until the authoritative snapshot catches up', () => {
  assert.equal(workLocked(item), true)
  for (const state of ['QUEUED','LEASED','UNCERTAIN','VERIFYING']) {
    assert.ok(pendingWork(state))
    assert.ok(workLocked(item, { state }))
    assert.ok(workFeedback(item, { state }))
  }
  for (const state of ['REVOKED','CONFLICT']) {
    assert.ok(workLocked(item, { state, version: 8 }))
    assert.equal(workLocked(item, { state, version: 7 }), false)
  }
  const denied = { state: 'REVOKED', version: 8, updatedAt: '2026-12-18T01:01:00Z' }
  assert.ok(workLocked(item, denied, '2026-12-18T01:00:59Z'))
  assert.equal(workLocked(item, denied, '2026-12-18T01:01:01Z'), false)
  for (const state of ['NONE','FAILED']) assert.equal(workLocked(item, { state }), false)
  assert.ok(workLocked(item, { state: 'UNKNOWN' }))
  assert.ok(workLocked(item, { state: 'SENT', remoteVersion: 9 }))
  assert.equal(workLocked(item, { state: 'SENT', remoteVersion: 8 }), false)
})

test('private WeTask AI jobs can use selected versions only and never grant team rights or automatic delivery', () => {
  const members = [{ id: 'm', version: 1 }]
  const submit = options => prepareCrewRun(members, '完成工作', { wetaskVersion: 8, ...options })
  assert.deepEqual(submit({}).work, { wetaskVersion: 8 })
  assert.deepEqual(submit({ sources: [{ id: 'file', version: 3, name: 'private' }] }).work,
    { wetaskVersion: 8, source: { id: 'file', version: 3 } })
  for (const invalid of [{ target: { tenantId: 'A', taskId: 't', version: 3 } }, { autoSubmit: true },
    { report: { access: 'MANAGE', tenantId: 'A', projectId: 'p', version: 1, tool: 'team.get_overview' } },
    { wetaskVersion: 0 }, { wetaskVersion: NaN }]) assert.equal(submit(invalid), undefined)
})
