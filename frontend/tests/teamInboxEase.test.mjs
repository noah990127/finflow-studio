import assert from 'node:assert/strict'
import test from 'node:test'
import { filters, inboxHint, inboxFilters, inboxStep, inboxKey, nextInboxTask } from '../src/teamops/personal.ts'

const counts = Object.fromEntries(Object.keys(filters).map(k => [k, 0]))
const claim = Object.freeze({ tenantId: 'A', id: 'first', role: 'OWNER', status: 'PENDING_CLAIM' })

test('the closed toolbar only sees a count and category, never titles or organization data', () => {
  const page = { counts: { ...counts, ALL: 3, CLAIM: 2, OVERDUE: 1 }, items: [{ tenantName: '私人组织', title: '机密工作' }] }
  assert.equal(inboxHint(page), '2 项待认领')
  assert.equal(inboxHint({ ...page, decisions: { total: 1, items: [] } }), '1 项决策')
  assert.equal(inboxHint({ counts: { ...page.counts, REVIEW: 1 } }), '1 项待核验')
  assert.equal(inboxHint({ counts: { ...counts, TODAY: 2, OVERDUE: 1 } }), '1 项已逾期')
  assert.equal(inboxHint({ counts }), '')
})

test('the drawer keeps the active filter, including when its last item leaves the queue', () => {
  const full = { ...Object.fromEntries(Object.keys(counts).map(k => [k, 4])), AI_ATTENTION: 0, RETURNED_FOR_REVISION: 0 }
  assert.deepEqual(inboxFilters(full, 'ALL', false), { visible: ['ALL', 'REVIEW', 'CLAIM'], canExpand: true })
  assert.deepEqual(inboxFilters({ ...full, DRAFT: 0 }, 'DRAFT', false).visible, ['ALL', 'REVIEW', 'CLAIM', 'DRAFT'])
  assert.deepEqual(inboxFilters(counts, 'CLAIM', false), { visible: ['ALL', 'CLAIM'], canExpand: false })
  assert.deepEqual(new Set(inboxFilters({ ...full, AI_ATTENTION: 1, RETURNED_FOR_REVISION: 2 }, 'ALL', true).visible), new Set(Object.keys(counts)))
  assert.deepEqual(inboxFilters({ ...counts, CLAIM: 1, OWNED: 1 }, 'CLAIM', false),
    { visible: ['ALL', 'CLAIM', 'OWNED'], canExpand: false })
})

test('revisions surface ahead of new claims and never displace an active selection', () => {
  const mixed = { ...counts, ALL: 9, REVIEW: 1, RETURNED_FOR_REVISION: 2, CLAIM: 4, IN_PROGRESS: 2 }
  assert.deepEqual(inboxFilters(mixed, 'ALL', false).visible, ['ALL', 'REVIEW', 'RETURNED_FOR_REVISION'])
  assert.deepEqual(inboxFilters(mixed, 'CLAIM', false).visible, ['ALL', 'REVIEW', 'RETURNED_FOR_REVISION', 'CLAIM'])
  assert.equal(inboxHint({ counts: { ...mixed, REVIEW: 0 } }), '2 项待修改')
  assert.deepEqual(inboxFilters(counts, 'RETURNED_FOR_REVISION', false).visible, ['ALL', 'RETURNED_FOR_REVISION'])
})

test('private AI attention is a subset of existing tasks, independently filterable even once empty', () => {
  const page = { counts: { ...counts, ALL: 5, AI_ATTENTION: 2, CLAIM: 2, IN_PROGRESS: 3, OWNED: 5 },
    items: [{ tenantName: '内部组织', title: '私有材料' }] }
  assert.equal(inboxHint(page), '2 项 AI 待处理')
  assert.equal(inboxHint({ ...page, decisions: { total: 1 } }), '1 项决策')
  assert.equal(inboxHint({ counts: { ...page.counts, REVIEW: 3 } }), '3 项待核验')
  assert.ok(inboxFilters(page.counts, 'ALL', false).visible.includes('AI_ATTENTION'))
  assert.ok(inboxFilters({ ...page.counts, AI_ATTENTION: 0 }, 'AI_ATTENTION', false).visible.includes('AI_ATTENTION'))
  assert.ok(!inboxFilters(counts, 'ALL', false).visible.includes('AI_ATTENTION'))
})

test('only the owner sees delegation outcomes and running work is never suggested for handling', () => {
  const work = { ...claim, status: 'IN_PROGRESS' }
  const active = { ...work, delegation: 'RUNNING' }
  const attention = { ...work, id: 'second', delegation: 'REVIEW' }
  assert.match(inboxStep(active), /AI 执行中/)
  assert.equal(nextInboxTask([active], new Set()), undefined)
  assert.equal(nextInboxTask([active, attention], new Set()), attention)
  for (const [delegation, expected] of Object.entries({
    REVIEW: /AI 成果待核对/, SUBMIT_FAILED: /AI 提交未完成/, FAILED: /AI 执行中断/, STALE: /任务已变更/,
  })) {
    assert.match(inboxStep({ ...work, delegation }), expected)
    for (const role of ['COLLABORATOR','REVIEWER','DEPUTY','CREATOR']) {
      assert.equal(inboxStep({ ...work, role, delegation }), inboxStep({ ...work, role }))
    }
  }
  for (const delegation of [null, '', undefined]) assert.equal(inboxStep({ ...work, delegation }), inboxStep(work))
})

test('role and state determine the next step, including stage review and resubmission', () => {
  const step = (role, status) => inboxStep({ role, status })
  assert.match(step('REVIEWER', 'SUBMITTED'), /验收/)
  assert.match(step('DEPUTY', 'BLOCKED'), /核验.+阶段/)
  assert.match(step('CREATOR', 'PENDING_CONFIRMATION'), /草稿/)
  assert.match(step('OWNER', 'RETURNED_FOR_REVISION'), /修改/)
  assert.match(step('OWNER', 'BLOCKED'), /协调/)
  assert.match(step('OWNER', 'PENDING_CLAIM'), /认领/)
  assert.match(step('COLLABORATOR', 'IN_PROGRESS'), /协作进展/)
  for (const state of ['SUBMITTED', 'UNASSIGNED', 'EXTENSION_REQUESTED', 'REJECTED_CLAIM', 'UNKNOWN']) {
    assert.equal(step('OWNER', state), '')
    assert.equal(step('COLLABORATOR', state), '')
  }
  assert.equal(step('COLLABORATOR', 'PENDING_CLAIM'), '')
  assert.equal(step('UNKNOWN', 'IN_PROGRESS'), '')
})

test('next item follows the live server page, skips waiting and handled items and respects tenant identity', () => {
  const outside = { ...claim, tenantId: 'B' }
  const original = { ...claim, status: 'IN_PROGRESS' }
  const waiting = { ...claim, id: 'waiting', status: 'SUBMITTED' }
  const later = { ...claim, id: 'later' }
  const handled = new Set()
  assert.equal(nextInboxTask([claim, later], handled), claim)
  handled.add(inboxKey(claim))
  assert.equal(nextInboxTask([original, waiting, outside, later], handled), outside)
  assert.equal(nextInboxTask([original, waiting, later], handled), later)
  handled.add(inboxKey(later))
  assert.equal(nextInboxTask([waiting, later, original], handled), undefined)
  assert.equal(nextInboxTask([], handled), undefined)
})
