import { test } from 'node:test'
import assert from 'node:assert/strict'
import { deputies, reviewScopes, interval } from '../src/teamops/staffing.ts'
import { actionBody, newAction, nextActions, toLocal } from '../src/teamops/formSupport.ts'

const person = (username, role, unitId, enabled = true) => ({
  username, displayName: username, teamIds: [], role, unitId, enabled,
})
const directory = {
  managedUnits: [],
  members: [
    person('alice', 'MEMBER', 'qa'), person('bob', 'MANAGER', 'platform'), person('carol', 'MANAGER', 'other'),
    person('david', 'MEMBER', 'qa'), person('ceo', 'ADMIN', ''), person('expired', 'LEADER', '', false),
    { ...person('stopped', 'ADMIN', ''), accountEnabled: false },
  ],
  units: [{ id: 'qa', parentId: 'platform' }, { id: 'platform', parentId: '' }, { id: 'other', parentId: '' }],
  projects: [{ id: 'app', unitId: 'qa', owner: 'david' }],
}

test('exact delegation scope excludes peer department managers, disabled accounts and the grantor', () => {
  const scopes = reviewScopes(directory, 'alice')
  assert.deepEqual(scopes.map(s => s.value), ['project/app', 'unit/platform', 'unit/qa', 'unit/'])
  assert.deepEqual(deputies(directory, 'alice', scopes[0]).map(o => o.value), ['bob','david','ceo'])
  assert.deepEqual(deputies(directory, 'alice', scopes[2]).map(o => o.value), ['bob','ceo'])
  assert.deepEqual(deputies(directory, 'bob', scopes[2]).map(o => o.value), ['ceo'])
  assert.equal(deputies(directory, 'ceo', scopes[3]).length, 0)
})

test('availability windows use absolute instants and reject expired or excessive authorizations', () => {
  const start = '2030-01-06T10:00:00.000Z', end = '2030-01-08T10:00:00.000Z'
  const now = Date.parse(start)
  assert.deepEqual(interval(toLocal(start), toLocal(end), now), { startsAt: start, endsAt: end })
  assert.throws(() => interval(toLocal(start), toLocal(start), now))
  assert.throws(() => interval(toLocal(start), toLocal(end), Date.parse(end)))
  assert.throws(() => interval(toLocal(start), toLocal('2030-02-15T10:00:00.000Z'), now))
})

test('transfer approval needs a new owner and cannot assign to the reviewer', () => {
  const task = { version: 13, owner: 'alice', reviewer: 'bob', status: 'BLOCKED' }
  const form = newAction(65)
  for (const action of ['REQUEST_TRANSFER','DENY_TRANSFER']) {
    assert.throws(() => actionBody(action, task, form), /原因/)
  }
  for (const owner of ['', task.owner, task.reviewer]) {
    assert.throws(() => actionBody('APPROVE_TRANSFER', task, { ...form, owner }))
  }
  assert.deepEqual(actionBody('APPROVE_TRANSFER', task, { ...form, owner: 'david' }),
    { action: 'APPROVE_TRANSFER', owner: 'david', version: 13, confirmed: true })
  assert.deepEqual(nextActions({ actions: ['GUIDANCE', 'APPROVE_TRANSFER', 'DENY_TRANSFER'] }),
    ['APPROVE_TRANSFER','DENY_TRANSFER','GUIDANCE'])
  assert.deepEqual(nextActions({ actions: ['PROGRESS','SUBMIT','REQUEST_TRANSFER'] }),
    ['PROGRESS','SUBMIT','REQUEST_TRANSFER'])
})
