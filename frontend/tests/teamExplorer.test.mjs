import test from 'node:test'
import assert from 'node:assert/strict'
import { board, timeline, taskQuery } from '../src/teamops/explorer.ts'
import { dateTime, filterLabels, namesOf, scopeOf, statusLabels } from '../src/teamops/labels.ts'

test('department, project and workload links keep unassigned buckets distinct from no filter', () => {
  for (const [dimension, field] of [['unit', 'unitId'], ['project', 'projectId'], ['owner', 'owner']]) {
    const group = {dimension, unitId:'', projectId:'', owner:''}
    assert.deepEqual(scopeOf(group), {[field]:'~'})
    assert.deepEqual(scopeOf({...group,[field]:'A'}), {[field]:'A'})
  }
  assert.deepEqual(taskQuery({}, false), {})
  assert.deepEqual(taskQuery({unitId:'',projectId:'A',owner:'~'}, true), { projectId:'A', owner:'~', mine:'true' })
  assert.deepEqual(taskQuery({tenantId:'untrusted', actor:'untrusted'}, false), {})
})

test('boards preserve every task once, keeping submission separate from acceptance', () => {
  const tasks = [...Object.keys(statusLabels), 'FUTURE_STATE'].map(status => ({status}))
  const columns = board(tasks)
  const names = status => columns.filter(c => c.items.find(t => t.status === status)).map(c => c.name)
  assert.deepEqual(names('SUBMITTED'), ['验收'])
  assert.deepEqual(names('ACCEPTED'), ['结束'])
  assert.deepEqual(names('RETURNED_FOR_REVISION'), ['执行'])
  assert.deepEqual(names('FUTURE_STATE'), ['其他'])
  assert.deepEqual(columns.flatMap(c => c.items.map(t => t.status)).sort(), tasks.map(t => t.status).sort())
})

test('timeline sorts by instant with undated drafts last and leaves the service order intact', () => {
  const tasks = [{id:1}, {id:2, dueAt:'2026-08-02T00:30:00Z'}, {id:3, dueAt:'2026-08-02T05:30:00+08:00'}]
  const groups = timeline(tasks)
  assert.deepEqual(groups.flatMap(group => group.items.map(t => t.id)), [3, 2, 1])
  assert.equal(groups.at(-1).name, '待定日期')
  assert.deepEqual(tasks.map(t => t.id), [1,2,3])
  assert.equal(dateTime('invalid'), '—')
})

test('restricted directories do not attribute work to a different person when a principal is absent', () => {
  const names = namesOf({ tenant:{name:'Ops'}, members:[{username:'alpha',displayName:'甲'}], units:[], projects:[] })
  assert.equal(names.person('alpha'),'甲')
  assert.equal(names.person('not-returned'),'not-returned')
  assert.equal(names.person(''),'待分派')
  assert.equal(names.group({dimension:'unit', unitId:''}),'Ops')
})

import { asksForMyDecisions, briefText, draftScope, isDraftRequest } from '../src/teamops/brief.ts'

test('only explicit assignments enter the draft flow, questions and non-managers remain read-only', () => {
  for (const order of [
    '请夏林明天下午3点前交付报表，验收标准：数据已复核。',
    '报表整合项目：让夏林跟进财务签字',
    '帮我创建任务：核对源数据',
    '给赵明安排一个任务，周三完成对账',
    '王明负责提交需求说明',
  ]) {
    assert.equal(isDraftRequest(order, 'auto', true), true, order)
    assert.equal(isDraftRequest(order, 'query', true), false)
    assert.equal(isDraftRequest(order, 'draft', false), false)
  }
  for (const query of [
    '请问王明完成任务了吗', '安排给夏林的任务进展', '请给我列出已提交的材料',
    '夏林提交的报表', '让夏林完成这个可以吗？', '请不要安排夏林提交材料',
    '张三负责的项目进展如何', '今天哪些事项需我决策', '生成周报', '明天提交周报',
  ]) assert.equal(isDraftRequest(query, 'auto', true), false, query)
  assert.equal(isDraftRequest('明天提交周报', 'draft', true), true)
})

test('draft scope requires one authorized full name, never overwriting a current selection', () => {
  const directory = {
    projects: [{id:'p', name:'报表整合', unitId:'u'}, {id:'q', name:'Q1', unitId:'v'}],
    units: [{id:'u', name:'数据部'}, {id:'v', name:'运营部'}],
    managedProjects:['p','q'], managedUnits:['u'],
  }
  const infer = (text, selected = {}) => draftScope(directory, text, selected)
  assert.deepEqual(infer('请数据部明天提交资料'), {unitId:'u'})
  assert.deepEqual(infer('请数据部落实报表整合项目'), {unitId:'u',projectId:'p'})
  assert.deepEqual(infer('请完成报表整合', {unitId:'u'}), {})
  assert.deepEqual(infer('请完成报表整合', {projectId:'~'}), {})
  assert.deepEqual(infer('请运营部落实报表整合'), {})
  assert.deepEqual(infer('请运营部明天提交资料'), {})
  assert.deepEqual(infer('请核实报表整合与Q1的依赖'), {})
  assert.deepEqual(infer('Q10项目请确认时间'), {})
  directory.projects.push({id:'other', name:'报表整合',unitId:'v'})
  assert.deepEqual(infer('请完成报表整合'), {})
  directory.managedProjects = []
  assert.deepEqual(infer('Q1项目请确认时间'), {})
})

test('brief clipboard text contains the snapshot and scoped links without carrying private URL parameters or task notes', () => {
  const brief = {
    asOf: '2026-06-05T01:02:03Z', answer:'周报草稿', method:'按可见任务统计',
    sources:[{id:'a/b', title:'账期', lastNote:'private-note'}],
  }
  const text = briefText(brief, 'a&b', 'https://studio.example/app/?token=private#/team?private')
  assert.match(text, /周报草稿[\s\S]*按可见任务统计[\s\S]*统计时间 2026/)
  assert.ok(text.includes('账期 · https://studio.example/app/#/team?tenant=a%26b&task=a%2Fb'))
  assert.doesNotMatch(text, /private/)
})

test('calendar-week reports carry their date range and distinct drill-down label', () => {
  assert.equal(filterLabels.THIS_WEEK, '本周更新')
  assert.equal(filterLabels.WEEK, '近 7 天更新')
  for (const q of ['本周进展', '本周更新', '这周进展', '这周更新'])
    assert.equal(isDraftRequest(q, 'auto', true), false)
  const brief = { answer:'周报草稿 · 本周更新（周一至今） 1 项。\n2026-06-01 至 2026-06-02 新增 1 项。',
    asOf: '2026-06-02T01:02:03Z', method: '按可见任务统计', sources: [{id:'a', title:'报表'}] }
  const text = briefText(brief, 't', 'https://studio.example/')
  assert.ok(text.includes(brief.answer) && text.includes('tenant=t&task=a'))
})

test('explicit personal decision questions route to the pending decision list only', () => {
  for (const input of ['哪些事需要我拍板？','有哪些需要我处理的决策', '我需要做决定的事项', '我的待处理决策', '等我决策', '需要我做决定吗'])
    assert.equal(asksForMyDecisions(input), true, input)
  for (const input of ['今天需要我拍板哪些事','A 项目待决策','谁需要做决定', '明天的会，等我决策', '请张林提交决策建议', '待验收','我交办的风险'])
    assert.equal(asksForMyDecisions(input), false, input)
})
