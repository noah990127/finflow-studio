import { test } from 'node:test'
import assert from 'node:assert/strict'
import { actionBody, newAction } from '../src/teamops/formSupport.ts'
import { attachmentLabel, canAssist, eligibleOutputs, evidenceFiles, evidencePath, personalTaskPath } from '../src/teamops/personalEvidence.ts'

const resource = {
  projectId: 'private', id: 'result-1', currentVersion: 3, resourceType: 'DELIVERABLE', group: 'OUTPUT', status: 'READY',
}
const candidate = {
  resourceId: resource.id, projectId: resource.projectId, version: 3, checksum: 'sha256:checked',
  projectName: '个人项目', name: '季度报告.pdf', format: 'pdf', sizeBytes: 128 * 1024,
}
const task = { owner: 'self', collaborators: ['partner'], status: 'IN_PROGRESS', version: 11 }

test('personal handoff is available only for work the user is actively carrying out', () => {
  for (const status of ['IN_PROGRESS', 'RETURNED_FOR_REVISION', 'BLOCKED']) {
    assert.ok(canAssist({ ...task, status }, 'self'))
    assert.ok(canAssist({ ...task, status }, 'partner'))
  }
  for (const status of ['DRAFT', 'PENDING_CLAIM', 'SUBMITTED', 'ACCEPTED', 'CANCELLED']) {
    assert.equal(canAssist({ ...task, status }, 'self'), false)
  }
  assert.equal(canAssist(task, 'reviewer'), false)
  assert.equal(personalTaskPath('organization', 'id#1&2'), '#/personal?tenant=organization&task=id%231%262')
})

test('output choices intersect the active workspace and the task API at a specific version', () => {
  assert.deepEqual(eligibleOutputs('private', [resource], [candidate]), [candidate])
  const book = { ...candidate, name: '一季度核算', format: 'xlsx' }
  assert.equal(attachmentLabel(book), '一季度核算.xlsx · 第 3 版 · 128.0 KiB')
  assert.deepEqual(eligibleOutputs('private', [resource], [book]), [book])
  assert.deepEqual(eligibleOutputs('private', [], [candidate]), [])
  assert.deepEqual(eligibleOutputs('private', [resource], []), [])
  for (const diff of [{ projectId: 'another' }, { currentVersion: 4 }, { group: 'KNOWLEDGE' },
    { resourceType: 'DATA_FILE' }, { status: 'DELETED' }]) {
    assert.deepEqual(eligibleOutputs('private', [{ ...resource, ...diff }], [candidate]), [])
  }
  for (const diff of [{ projectId: 'another' }, { version: 2 }, { checksum: '' }, { resourceId: 'result-2' },
    { format: 'html' }, { sizeBytes: 0 }, { sizeBytes: 10485761 }]) {
    assert.deepEqual(eligibleOutputs('private', [resource], [{ ...candidate, ...diff }]), [])
  }
})

test('sharing requires fresh consent and sends only the immutable selection for progress or submission', () => {
  const fields = { ...newAction(80), note: '成果已核对', evidenceUrl: 'https://example.org/private', noEvidenceReason: '原说明' }
  for (const action of ['PROGRESS', 'SUBMIT']) {
    assert.throws(() => actionBody(action, task, fields, candidate), /确认共享/)
    assert.throws(() => actionBody(action, task, fields, { ...candidate, consent: false }), /确认共享/)
    assert.throws(() => actionBody(action, task, fields, { ...candidate, consent: true, checksum: '' }), /有效/)
    const body = actionBody(action, task, fields, { ...candidate, consent: true })
    assert.equal(body.version, task.version)
    assert.equal(body.confirmed, true)
    assert.deepEqual(body.output, {
      projectId: 'private', resourceId: 'result-1', version: 3, checksum: 'sha256:checked', consent: true,
    })
    assert.equal(body.evidenceUrl, undefined)
    assert.equal(body.noEvidenceReason, undefined)
  }
  assert.throws(() => actionBody('ACCEPT', task, fields, { ...candidate, consent: true }), /进展或提交/)
})

test('home picker cannot reuse an output from another project with a matching file name and version', () => {
  const another = { ...resource, projectId:'second' }
  const sameName = { ...candidate, projectId:'second', projectName:candidate.projectName }
  assert.deepEqual(eligibleOutputs('', [resource, another], [candidate, sameName]), [])
  assert.deepEqual(eligibleOutputs('second', [resource], [sameName]), [])
  assert.deepEqual(eligibleOutputs('second', [another], [candidate]), [])
  assert.deepEqual(eligibleOutputs('second', [resource, another], [candidate, sameName]), [sameName])
  const fields = { ...newAction(80), note:'已核对选中的版本' }
  assert.throws(() => actionBody('SUBMIT', task, fields, sameName), /确认共享/)
  const selected = actionBody('SUBMIT', task, fields, { ...sameName, consent:true })
  assert.equal(selected.output.projectId, 'second')
  assert.equal('projectName' in selected.output, false)
})

test('download points to the authorized task activity and never a private resource URL', () => {
  assert.equal(evidencePath('org', 'task-1', 12), '/api/teamops/org/tasks/task-1/evidence/12')
  assert.equal(evidencePath('org', 'task-1', -1), '')
  const base = '/api/teamops/org/tasks/task-1/evidence/12'
  const attachment = candidate
  const second = { ...attachment, format: 'xlsx', name: '季度报告.xlsx' }
  assert.deepEqual(evidenceFiles('org','task-1',{ version: 12, attachment }), [{ file: attachment, href: base }])
  assert.deepEqual(evidenceFiles('org','task-1',{ version: 12, attachment, attachments: [attachment, second] }),
    [{ file: attachment, href: base + '?index=0' }, { file: second, href: base + '?index=1' }])
  assert.deepEqual(evidenceFiles('org','task-1',{ version: 0, attachment }), [])
  assert.equal(attachmentLabel(candidate), '季度报告.pdf · 第 3 版 · 128.0 KiB')
})
