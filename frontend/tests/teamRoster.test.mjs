import assert from 'node:assert/strict'
import test from 'node:test'
import { indexUnits, parseRoster } from '../src/teamops/directory.ts'
import { prepareRoster, rosterRows } from '../src/teamops/roster.ts'

const directory = indexUnits([{ id: 'sales', name: '市场部', parentId: '' }],
  [{ username: 'first', unitId: 'sales', teamIds: [], enabled: false }])
const known = directory.roster.get('')

test('paste mixed ordinary names, spreadsheet and comma rows with exact line numbers', () => {
  const sheet = prepareRoster('\n first \nsecond 姓名乙\nthird,姓名丙\nfourth\t姓名丁\nthird,姓名丙\n', known)
  assert.deepEqual(sheet.lines, [3,4,5])
  assert.deepEqual(sheet.errors, [])
  assert.deepEqual(sheet.skipped, ['第 2 行 · first 已在组织中','第 6 行 · third 重复'])
  const { inputs, errors } = parseRoster(sheet.rows.join('\n'), directory, 'sales')
  assert.deepEqual(errors, [])
  assert.equal(inputs[2].displayName, '姓名丁')
  assert.equal(inputs[2].unitId, 'sales')
})

test('spreadsheet headers can reorder columns without granting privileges or altering assignments', () => {
  const sheet = prepareRoster('姓名\t账号\t上级账号\t部门\t岗位\t技能\r\n姓名甲\talice\tbob\t市场部\t主管\t预算、分析\r\n姓名乙\tbob',known)
  const { inputs, errors } = parseRoster(sheet.rows.join('\n'), directory, '')
  assert.deepEqual(errors, [])
  assert.deepEqual(rosterRows(inputs)[0], {
    username: 'alice', displayName: '姓名甲', position: '主管', unitId: 'sales', manager: 'bob', skills: ['预算', '分析'],
  })
  assert.equal('role' in rosterRows(inputs)[0],false)
  assert.equal('version' in rosterRows(inputs)[0],false)
})

test('conflicting duplicates, sensitive or extra headers and invalid columns block preview', () => {
  for (const text of ['账号,密码\nalice,invalid', '姓名\t姓名\t账号', '账号,角色', '账号,姓名\nalice,甲,主管',
    'alice\t甲\nalice\t乙', 'alice\t\t\t\t\t\tadmin', 'alice 甲 主管']) {
    assert.ok(prepareRoster(text, known).errors.length, text)
  }
  assert.equal(prepareRoster('账号\t密码\nalice\tinvalid',known).rows.length,0)
  assert.equal(prepareRoster('账号,姓名\nalice，姓名甲',known).lines[0],2)
})

test('limit includes skipped rows and excludes blank lines and header', () => {
  assert.equal(prepareRoster('账号\n' + 'first\n'.repeat(100),known).errors.length,0)
  assert.match(prepareRoster('账号\n' + 'first\n'.repeat(101),known).errors[0],/100/)
  assert.match(prepareRoster('a'.repeat(100001), known).errors[0],/过长/)
})
