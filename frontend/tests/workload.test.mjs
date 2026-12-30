import test from 'node:test'
import assert from 'node:assert/strict'
import { loadIntent, peopleFor, assignmentFor, followActions, reminderText, keyOf } from '../src/teamops/workload.ts'
import { actionsFor, shortcutFor } from '../src/teamops/teamShortcuts.ts'

const member = (username,displayName,unitId='u') => ({username,displayName,unitId,teamIds:[],skills:['数据治理'],position:'项目交付',enabled:true})
const directory = {tenant:{id:'t',role:'MANAGER'}, units:[{id:'u',name:'开发部',parentId:''}],managedUnits:['u'],
  members:[member('bob','陈静'),member('amy','徐颖'),member('max','徐颖'),member('off','外部','other')],
  managedProjects:['p'],projects:[{id:'p',unitId:'u',name:'统计平台',owner:'amy',memberIds:['bob']},
    {id:'q',unitId:'other',name:'采购协作',owner:'off',memberIds:[]}]}
const base = {open:0,submitted:0,overdue:0,blocked:0,due:0,stale:0,unassigned:0,ai:0,feedback:0,risk:0}
const report = { members:[
  {...base,username:'bob',displayName:'陈静',open:3,risk:1,feedback:1},
  {...base,username:'amy',displayName:'徐颖',open:9,submitted:8},
  {...base,username:'max',displayName:'徐颖',unavailable:true},
  {...base,username:'off',displayName:'外部',inactive:true}],
  agents:[{...base,name:'评审员',username:'amy',open:1},{...base,name:'评审员',username:'bob',open:1}]}
test('focus, most work and handoff comparison stay distinct, immutable and searchable',()=>{
  assert.equal(peopleFor(report,'focus','',directory)[0].username,'bob')
  assert.equal(peopleFor(report,'most','',directory)[0].username,'amy')
  assert.deepEqual(peopleFor(report,'less','',directory).map(p=>p.username),['amy','bob'])
  assert.deepEqual(peopleFor(report,'focus','BOB 数据治理',directory).map(p=>p.username),['bob'])
  assert.equal(peopleFor(report,'focus','徐颖',directory).length,2)
  assert.equal(new Set(peopleFor(report,'ai','评审员',directory).map(keyOf)).size,2)
  assert.equal(report.members[0].username,'bob')
})
test('roster handoff cannot select unavailable staff, agents or a project outside the current management range',()=>{
  assert.deepEqual(assignmentFor(report.members[0],directory,{projectId:'p'}),{unitId:'u',projectId:'p',owner:'bob'})
  assert.deepEqual(assignmentFor(report.members[0],directory,{}),{unitId:'u',owner:'bob'})
  for (const row of [report.members[2],report.members[3],report.agents[0]]) assert.equal(assignmentFor(row,directory,{}),undefined)
  assert.equal(assignmentFor(report.members[0],directory,{projectId:'q'}),undefined)
  const restricted={...directory,managedUnits:[],managedProjects:['p','second'],projects:[...directory.projects,{...directory.projects[0],id:'second'}]}
  assert.equal(assignmentFor(report.members[0],restricted,{}),undefined)
})
test('quick find and conversational member comparisons respect scope and do not swallow compound goals',()=>{
  assert.equal(shortcutFor('打开团队分工',actionsFor(directory,false)).action,'workload')
  assert.equal(shortcutFor('工作量',actionsFor({...directory,managedUnits:[],managedProjects:[]},false)),undefined)
  assert.equal(loadIntent('帮我看看团队里谁最忙',directory).order,'most')
  assert.equal(loadIntent('谁有空接手？',directory).order,'less')
  assert.equal(loadIntent('统计平台的每个人有多少任务',directory).projectId,'p')
  assert.equal(loadIntent('陈静工作量',directory).owner,'bob')
  assert.equal(loadIntent('徐颖的工作量',directory).search,'徐颖')
  assert.equal(loadIntent('AI 成员在做什么',directory).order,'ai')
  assert.equal(loadIntent('谁需要协调',directory).filter,'NEEDS_HELP')
  for (const q of ['谁最忙，帮我发邮件','生成一份工作量周报','看工作量然后派给陈静','不要分析工作量','催办工作量最大的人','采购协作项目工作量'])
    assert.equal(loadIntent(q,directory),undefined,q)
})
test('follow-up actions use the server grant list and target the actual owner, not an AI delegate',()=>{
  const work={owner:'bob',actions:['REMIND','ASSIGN'],risks:['OVERDUE'],status:'IN_PROGRESS'}
  assert.deepEqual(followActions(work,'amy'),['REMIND','ASSIGN'])
  assert.deepEqual(followActions(work,'bob'),['ASSIGN'])
  assert.deepEqual(followActions({...work,actions:[]},'amy'),[])
  assert.deepEqual(followActions({...work,status:'SUBMITTED',actions:['REMIND']},'amy'),[])
  assert.deepEqual(followActions({...work,risks:['OWNER_INACTIVE']},'amy'),['ASSIGN'])
  assert.match(reminderText(work),/逾期/)
  assert.match(reminderText({...work,status:'BLOCKED'}),/协调/)
})
