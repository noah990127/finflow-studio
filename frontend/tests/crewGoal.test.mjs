import assert from 'node:assert/strict'
import test from 'node:test'
import { proposedSources, proposedTopic, crewReadable } from '../src/domain/crewGoal.ts'
import { prepareCrewRun } from '../src/domain/agentCrewRun.ts'

const members = [{ id: 'm1', version: 2, roles:[{name:'采购员',instructions:'整理明细'}] }]
const options = [
  { id: 'outlook', sources: ['MAIL'] }, { id: 'wetask', sources: ['ISSUES'] },
  { id: 'notes', sources: ['MINUTES'] }, { id: 'device/old/1', sources: ['MESSAGE'] },
  { id: 'device/dev/2', sources: ['WELINK', 'DESKTOP_NOTES'] },
]
const goal = '核对上周采购团队的邮件、会议记录与 WeTask 工单'
const connections = { tenantId: 'north', keyword: '采购', revision: 'a'.repeat(64), confirmed: true,
  selected: ['outlook','wetask','notes','device/dev/2'] }

test('suggestions are local and only match readable sources, never a sending device', () => {
  assert.deepEqual(proposedSources(goal,options), connections.selected)
  assert.equal(crewReadable(options[3]), false)
  assert.deepEqual(proposedSources(goal + '，不要查邮件',options), [])
  assert.equal(proposedTopic(goal), '采购')
  assert.equal(proposedTopic('查《预算跟踪》项目最近的纪要'), '预算跟踪')
  assert.equal(proposedTopic('交给成员做'), '')
  assert.equal(prepareCrewRun(members,goal,{}).work.connections, undefined)
})

test('one approved query binds to one organization, never inherits write or browser permission', () => {
  const target = { tenantId:'north',taskId:'task1',version:1,title:'预算' }
  const approved = prepareCrewRun(members, goal, {target,connections:{...connections, action:'SEND_MAIL'}})
  assert.deepEqual(approved.work.connections,connections)
  assert.equal(approved.work.target.mode,'REVIEW')
  for (const patch of [
    { connections:null }, { browser:null }, { autoSubmit:true }, { target:{...target,tenantId:'south'} },
    { wetaskVersion:2 }, { wetaskVersion:2,wetaskTenantId:'south' },
    ...[{confirmed:false},{keyword:'全部邮件'},{keyword:'a@example.org'},{selected:['outlook','outlook']},
      {selected:['device/dev/2','device/dev/3']},{revision:'once-abcd'},{selected:['SEND_MAIL']}]
      .map(fields=>({connections:{...connections,...fields}})),
  ]) assert.equal(prepareCrewRun(members,goal,{connections,...patch}), undefined)
})

test('manual tool limits intersect across every member, including device selections', ()=>{
  const restricted = { ...members[0], id:'m2', roles:[{...members[0].roles[0],queryTools:['device','wetask']}] }
  assert.equal(prepareCrewRun([...members,restricted],goal,{connections}), undefined)
  const narrowed = { ...connections, selected:['wetask','device/dev/2'] }
  assert.deepEqual(prepareCrewRun([...members,restricted],goal,{connections:narrowed}).work.connections,narrowed)
  assert.equal(prepareCrewRun([{...restricted,roles:[{queryTools:[]}]}],goal,{connections:narrowed}), undefined)
})
