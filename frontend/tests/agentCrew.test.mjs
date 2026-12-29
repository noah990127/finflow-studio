import assert from 'node:assert/strict'
import test from 'node:test'
import {
  availableTemplates, suggestMember, checkMember, draftFor, maxMembers, maxSelected, memberInput, memberTemplates, selectMember, validSelection,
} from '../src/domain/agentCrew.ts'

const role = { name: 'Analyst', instructions: '从原文逐项提取事实。' }
const stored = { id: 'stored', version: 2, name: role.name, roles: [role] }
const another = { ...stored, id: 'other', name: 'B', roles: [{ ...role, name: 'B' }] }

test('a personal AI member needs only a name and assignment. The payload contains one matching role', () => {
  const draft = draftFor()
  assert.match(checkMember(draft, []), /成员名称/)
  draft.name = ' 研究员 '
  draft.instructions = '  '
  assert.match(checkMember(draft, []), /职责/)
  draft.instructions = ' 逐项检查\n保留出处。 '
  assert.equal(checkMember(draft, []), '')
  assert.deepEqual(memberInput({ ...draft, key: 3, task: 'private draft', roles: [role] }), {
    name: '研究员', version: 0, roles: [{ name: '研究员', instructions: '逐项检查\n保留出处。' }],
  })
})

test('preset members become editable copies. Already saved names cannot be added twice', () => {
  assert.equal(availableTemplates([]).length, memberTemplates.length)
  for (const template of memberTemplates) {
    const draft = { ...template, version: 0 }
    assert.equal(checkMember(draft, []), '')
    const input = memberInput(draft)
    assert.deepEqual(input.roles, [{ name: template.name, instructions: template.instructions }])
    const saved = { ...input, id: 'private', version: 1 }
    assert.ok(!availableTemplates([saved]).includes(template))
    draft.instructions = ''
    assert.ok(template.instructions)
  }
})

test('edits preserve identity and version. Rename the selected member and its role together', () => {
  const draft = draftFor(stored)
  assert.equal(checkMember(draft, [stored]), '')
  assert.deepEqual(memberInput(draft), stored)
  draft.name = '审阅'
  assert.equal(role.name, 'Analyst')
  assert.equal(memberInput(draft).roles[0].name, '审阅')
  assert.match(checkMember({ ...draft, name: ' b ' }, [stored, another]), /同名/)
})

test('selection order is explicit. A saved edit retains position. Remote changes need reselection', () => {
  const selected = selectMember(selectMember([], another), stored)
  assert.deepEqual(selected, [another, stored])
  const newVersion = { ...another, version: 3 }
  assert.deepEqual(selectMember(selected, newVersion), [newVersion, stored])
  assert.deepEqual(validSelection(selected, [stored, another]), [another, stored])
  assert.deepEqual(validSelection(selected, [newVersion, stored]), [stored])
  assert.deepEqual(validSelection(selected, [another]), [another])
  const full = Array.from({ length: maxSelected }, (_, index) => ({ ...stored, id: String(index) }))
  assert.deepEqual(selectMember(full, another), full)
})

test('field and storage limits are checked without blocking updates at capacity', () => {
  const full = Array.from({ length: maxMembers }, (_, index) => ({ ...stored, id: String(index), name: String(index) }))
  assert.match(checkMember({ ...role, version: 0 }, full), /50/)
  assert.equal(checkMember(draftFor(full[0]), full), '')
  assert.equal(checkMember({ version: 0, name: 'a'.repeat(32), instructions: 'a'.repeat(1200) }, []), '')
  assert.ok(checkMember({ version: 0, ...role, name: 'a'.repeat(33) }, []))
  assert.ok(checkMember({ version: 0, ...role, instructions: 'a'.repeat(1201) }, []))
})

test('delivery and human acceptance are versioned member fields, never implied permission', () => {
  const member = { ...stored, roles: [{ ...role, deliverable: ' 明细表 ', acceptance: ' 核对编号 ' }] }
  const draft = draftFor(member)
  assert.deepEqual(memberInput({ ...draft, connections: ['outlook'] }).roles, [{ ...role, deliverable: '明细表', acceptance: '核对编号' }])
  assert.match(checkMember({ ...draft, acceptance: 'a'.repeat(601) }, []), /600/)
  assert.deepEqual(memberInput({ ...draft, deliverable: '', acceptance: ' ' }).roles, [role])
})

test('local matching uses the goal and private skills, defers ties and does not modify the selection', () => {
  const analyst = { ...stored, name: '数据分析', roles: [{ ...role, deliverable: '数据明细表' }] }
  const pool = [analyst, another]
  assert.equal(suggestMember('分析数据，生成明细表', pool), analyst)
  assert.equal(suggestMember('帮我完成这份任务', pool), undefined)
  assert.equal(suggestMember('分析数据', [analyst, { ...analyst, id: 'copy' }]), undefined)
  assert.deepEqual(pool, [analyst, another])
})
