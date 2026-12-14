import assert from 'node:assert/strict'
import test from 'node:test'
import { acceptance, indexUnits, invitationNames, parseRoster, projectChoices, splitSkills } from '../src/teamops/directory.ts'

const units = [
  { id: 'east', name: '华东', parentId: '' }, { id: 'north', name: '华北', parentId: '' },
  { id: 'a', name: '市场', parentId: 'east' }, { id: 'b', name: '市场', parentId: 'north' },
  { id: 'teams', name: '投放', parentId: 'a' },
]
const account = (username, unitId, teamIds = [], role = 'MEMBER') => ({ username, unitId, teamIds, role, enabled: true })
const members = [
  account('one', 'teams', ['a', 'east', 'b']),
  account('two', 'b'),
  account('boss', 'east', [], 'MANAGER'),
]
const index = indexUnits(units, members)

test('hierarchy aggregates primary and secondary affiliations once, preserving full paths', () => {
  assert.deepEqual([...index.roster.get('east')], ['one', 'boss'])
  assert.deepEqual([...index.roster.get('north')], ['one', 'two'])
  assert.equal(index.roster.get('').size, 3)
  assert.equal(index.labels.get('teams'), '华东 / 市场 / 投放')
  assert.deepEqual(index.rows.find(r => r.id === 'teams').ancestors, ['east', 'a'])
})

test('batch onboarding reads spreadsheet columns, supports reports before managers, and never infers privilege', () => {
  const input = 'e01\t姓名甲\t企业负责人\t华东 / 市场\t分析、统计;分析\te02\r\ne02'
  const preview = parseRoster(input, index, 'b')
  assert.deepEqual(preview.errors, [])
  assert.equal(preview.inputs.length, 2)
  assert.equal(preview.inputs[0].unitId, 'a')
  assert.equal(preview.inputs[0].role, 'MEMBER')
  assert.equal(preview.inputs[0].manager, 'e02')
  assert.equal(preview.inputs[1].unitId, 'b')
  assert.deepEqual(preview.inputs[0].skills, ['分析', '统计'])
  assert.deepEqual(splitSkills(' A,B，开发；C++、B'), ['A', 'B', '开发', 'C++'])
})

test('batch preview catches ambiguous names, duplicates, missing managers and unsupported input before writing', () => {
  const rows = ['new\t新人\t\t市场', 'one', 'new2', 'new2', 'bad@name', 'new3\t\t\t\t\tunknown']
  const { errors } = parseRoster(rows.join('\n'), index, '')
  assert.equal(errors.length, 5)
  assert.match(errors[0], /同名/)
  assert.match(errors[1], /已在组织/)
  assert.match(errors[2], /重复/)
  assert.match(errors[3], /有效账号/)
  assert.match(errors[4], /上级账号/)
  assert.match(parseRoster('new\n'.repeat(101), index, '').errors[0], /100/)
})

test('project choices scope managers to the chosen subtree and retain explicit cross-department members', () => {
  const directory = { members, projects: [], tenant: { role: 'MANAGER' } }
  const values = options => options.map(option => option.value)
  const initial = projectChoices(directory, index, 'a', '')
  assert.deepEqual(values(initial.owners), ['one', 'boss'])
  assert.deepEqual(values(initial.people), ['one', 'boss'])
  directory.projects.push({ id: 'p', memberIds: ['one', 'two'] })
  assert.deepEqual(values(projectChoices(directory, index, 'a', 'p').people), ['one', 'two', 'boss'])
  directory.tenant.role = 'LEADER'
  assert.deepEqual(values(projectChoices(directory, index, 'a', '').people), ['one', 'two', 'boss'])
})

test('acceptance excludes draft and cancelled tasks and distinguishes no denominator from zero accepted', () => {
  assert.equal(acceptance({ total: 10, formal: 3, accepted: 2 }), 67)
  assert.equal(acceptance({ total: 5, formal: 1, accepted: 0 }), 0)
  assert.equal(acceptance({ total: 5, formal: 0, accepted: 0 }), null)
  assert.equal(acceptance(), null)
})

test('thousand-member directory stays deduplicated across overlapping branches', () => {
  const people = Array.from({ length: 1000 }, (_, n) => account('user' + n, n % 2 ? 'teams' : 'a', ['east']))
  const tree = indexUnits(units, people)
  assert.equal(tree.roster.get('east').size, 1000)
  assert.equal(tree.roster.get('teams').size, 500)
})


test('platform invitation review rejects active, disabled, invalid and duplicate accounts before writes', () => {
  const checked = invitationNames('join1\nJOIN1\nactive\ndisabled\n~test\nname\t姓名', [
    { username: 'active', enabled: true }, { username: 'disabled', enabled: false },
  ])
  assert.equal(checked.errors.length, 5)
  assert.match(checked.errors[0], /重复/)
  assert.match(checked.errors[1], /已有平台账号/)
  assert.match(checked.errors[2], /已有平台账号/)
  assert.match(checked.errors[3], /格式有误/)
  assert.match(checked.errors[4], /格式有误/)
})

test('invitation review preserves spelling and order, accepts up to fifty names', () => {
  const names = Array.from({ length: 50 }, (_, i) => 'Person-' + i)
  assert.deepEqual(invitationNames(names.join(' \r\n')), { names, errors: [] })
  assert.equal(invitationNames(names.concat('Extra').join('\n')).names.length, 0)
  assert.equal(invitationNames('\n').errors.length, 1)
})
