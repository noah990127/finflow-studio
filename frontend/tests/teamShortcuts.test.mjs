import test from 'node:test'
import assert from 'node:assert/strict'
import { actionsFor, canAssignTasks, canLead, choicesFor, landingTenant, managementScopeKey, personalTeamEntry, personalTeamFilter,
  shortcutFor, teamLanding, withoutWorkloadEntry } from '../src/teamops/teamShortcuts.ts'
import { taskQuery } from '../src/teamops/explorer.ts'

const root = { id: 'org', name: '北区', role: 'ADMIN' }
const member = { username: 'chen', displayName: '陈静', unitId: 'sales', enabled: true }
const directory = {
  tenant: root, managedProjects: ['one'], managedUnits: [''],
  units: [{ id: 'sales', name: '销售组' }],
  members: [member, { ...member, username: 'chen2' }, { ...member, username: 'archived', enabled: false }],
  projects: [{ id: 'one', name: '一期预算', owner: 'chen', unitId: 'sales' },
    { id: 'two', name: '二期预算', owner: 'chen2', unitId: 'sales' }],
}

test('short explicit navigation can open a form, but descriptions and questions remain work', () => {
  const list = actionsFor(directory, true)
  for (const text of ['请帮我绑定例会', '  绑定 WeTask ', '我要绑定周期会议', '绑定周期性会议', 'wetask', '打开项目连接', '绑定周会！'])
    assert.equal(shortcutFor(text, list)?.action, 'connect')
  assert.equal(shortcutFor('批量添加成员', list)?.action, 'batch')
  for (const text of ['请陈静明天绑定会议', '能帮我绑定会议吗？', '周会情况怎么样', '不要绑定例会', '已经添加成员', ''])
    assert.equal(shortcutFor(text, list), undefined)
})

test('manager and platform capabilities remain independent', () => {
  const plain = { ...directory, tenant: { ...root, role: 'MEMBER' }, managedProjects: [], managedUnits: [] }
  const actions = (d, platform = false) => actionsFor(d, platform).map(a => a.action)
  for (const key of ['task', 'goal', 'connect', 'batch', 'invite', 'capture', 'project']) assert.ok(!actions(plain, true).includes(key))
  assert.ok(actions(plain).includes('mine'))
  assert.equal(choicesFor(plain, false, '我的周报')[0].target.action, 'myWeek')
  assert.equal(choicesFor(plain, false, '团队周报')[0].target.action, 'tasks')
  assert.equal(choicesFor(directory, false, '生成团队周报')[0].target.action, 'teamWeek')
  assert.equal(choicesFor(directory, false, '生成我的周报')[0].target.action, 'myWeek')
  assert.equal(shortcutFor('生成周报', actionsFor(directory, false)), undefined)
  assert.ok(actions({ ...plain, managedProjects: ['one'] }).includes('connect'))
  assert.ok(!actions({ ...plain, managedProjects: ['one'] }).includes('project'))
  assert.ok(actions(directory).includes('batch'))
  assert.ok(!actions(directory).includes('invite'))
  assert.ok(actions(directory, true).includes('invite'))
})

test('project picker never lists an unmanaged project. Matching names do not cause implicit selection', () => {
  const options = choicesFor(directory, true, '预算', true)
  assert.deepEqual(options.map(o => o.target), [{ action: 'connectProject', id: 'one' }])
  const users = choicesFor(directory, false, '陈静').filter(o => o.type === 'person')
  assert.deepEqual(users.map(u => u.target.scope.owner), ['chen','chen2'])
  assert.match(users[1].label, /chen2/)
  assert.equal(choicesFor(directory, true, '销售组').find(r => r.type === 'unit').target.scope.unitId, 'sales')
  assert.equal(choicesFor(directory, true, '绑定WeTask')[0].target.action, 'connect')
  assert.equal(choicesFor(directory, true, '预算')[0].target.query, '预算')
})

test('a starter team can create a project on the way to connecting a recurring meeting', () => {
  const fresh = { ...directory, members: [member], projects: [], managedProjects: [] }
  assert.equal(choicesFor(fresh, true, '')[0].target.action, 'member')
  assert.equal(choicesFor(fresh, true, '绑定例会')[0].target.action, 'connect')
})

test('implicit landing revalidates the last tenant, explicit denied links never fall through to another tenant', () => {
  const teams = [root, { ...root, id: 'other' }]
  assert.equal(landingTenant(teams, '', 'other'), 'other')
  assert.equal(landingTenant(teams, '', 'deleted'), 'org')
  assert.equal(landingTenant(teams, 'org', 'other'), 'org')
  assert.equal(landingTenant(teams, 'deleted', 'org'), '')
  assert.equal(landingTenant([], '', 'other'), '')
})

test('a management overview alone cannot grant task or goal creation', () => {
  const viewer = { ...directory, tenant: { ...root, role: 'LEADER' }, managedProjects: [], managedUnits: [] }
  assert.ok(canLead(viewer))
  assert.equal(canAssignTasks(viewer), false)
  assert.ok(!actionsFor(viewer, true).some(a => a.action === 'task' || a.action === 'goal'))
  assert.ok(canAssignTasks({ ...viewer, managedUnits: [''] }))
  assert.ok(canAssignTasks({ ...viewer, managedProjects: ['one'] }))
})

test('navigation, deep links and quick actions require a current team management scope', () => {
  const plain = { ...directory, tenant: { ...root, role: 'MEMBER' }, managedProjects: [], managedUnits: [] }
  const owner = { ...plain, managedProjects: ['one'] }
  const viewer = { ...plain, tenant: { ...root, role: 'LEADER' } }
  const unitManager = { ...plain, tenant: { ...root, role: 'MANAGER' }, managedUnits: ['sales'] }
  for (const d of [plain, owner, plain, viewer, unitManager, directory]) {
    const hasScope = [owner, unitManager, directory].includes(d)
    assert.equal(teamLanding(d), d === plain ? 'tasks' : 'overview')
    assert.equal(teamLanding(d, 'workload'), hasScope ? 'workload' : teamLanding(d))
    assert.equal(choicesFor(d, true, '团队分工').some(c => c.target.action === 'workload'), hasScope)
    assert.equal(shortcutFor('打开团队分工', actionsFor(d, true))?.action, hasScope ? 'workload' : undefined)
  }
})

test('team tasks are the employee home and personal bookmarks are filters for both roles', () => {
  const staff = { ...directory, tenant: { ...root, role: 'MEMBER' }, managedProjects: [], managedUnits: [] }
  for (const d of [staff, directory]) {
    for (const entry of ['mine', 'myWeek']) {
      assert.equal(teamLanding(d, entry), 'tasks')
      assert.equal(personalTeamEntry(entry), true)
    }
    for (const entry of [undefined, 'tasks', 'workload', 'meetings', 'unknown']) {
      assert.equal(personalTeamEntry(entry), false)
    }
    assert.equal(teamLanding(d, 'tasks'), 'tasks')
  }
  assert.equal(teamLanding(staff, 'workload'), 'tasks')
  assert.deepEqual(taskQuery({}, false), {})
  assert.deepEqual(taskQuery({ projectId: 'p' }, true), { projectId: 'p', mine: 'true' })
})

test('my weekly report includes collaboration while progress and claim shortcuts stay owner-only', () => {
  const actor = 'chen'
  for (const action of ['claim', 'mine', 'myWeek']) {
    const { scope, status } = personalTeamFilter(action, actor)
    assert.equal(status, action === 'claim' ? 'PENDING_CLAIM' : 'OPEN')
    assert.deepEqual(taskQuery(scope, true), action === 'myWeek' ? { mine: 'true' } : { mine: 'true', owner: actor })
  }
})

test('fallback keeps the selected tenant and task without rewriting unrelated links', () => {
  assert.equal(withoutWorkloadEntry('#/team?tenant=t&entry=workload', 't'), '#/team?tenant=t')
  assert.equal(withoutWorkloadEntry('#/team?entry=workload', 't'), '#/team?tenant=t')
  assert.equal(withoutWorkloadEntry('#/team?tenant=t&entry=workload&task=a%26b', 't'), '#/team?tenant=t&task=a%26b')
  for (const hash of ['#/', '#/other?entry=workload', '#/team?tenant=other&entry=workload', '#/team?tenant=t&entry=meetings'])
    assert.equal(withoutWorkloadEntry(hash, 't'), undefined)
})

test('reset the management view on a partial revocation, not an unrelated directory update', () => {
  const full = { ...directory, managedProjects: ['two', 'one'] }
  const key = managementScopeKey(full)
  assert.equal(key, managementScopeKey({ ...full, members: [], managedProjects: ['one', 'two'] }))
  assert.deepEqual(full.managedProjects, ['two', 'one'])
  assert.notEqual(key, managementScopeKey(directory))
  assert.notEqual(key, managementScopeKey({ ...full, managedUnits: [] }))
  assert.notEqual(key, managementScopeKey({ ...full, tenant: { ...root, id: 'elsewhere' } }))
})
