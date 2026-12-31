import assert from 'node:assert/strict'
import test from 'node:test'
import { currentChoice, dayRows, teamKey, workQueues, workRow } from '../src/teamops/dayFocus.ts'

const now = Date.parse('2026-03-05T07:00:00Z')
const task = { id:'14',tenantId:'org',tenantName:'研发',role:'OWNER',version:3,projectName:'订阅',
  title:'复核变更',status:'IN_PROGRESS',progress:45,dueAt:'2026-03-08T00:00:00Z' }
const external = { tenantId:'org', tenantName:'研发',externalId:'14',projectKey:'HW',title:'核对备注',
  status:'正在进行', version:11, automation:{state:'REVIEW'},description:'私人资料' }
const ready = {enabled:true,sources:[{tenantId:'org',state:'READY'}],items:[external]}

test('first action is driven by actual decisions, owner-only AI stages and ready tickets, even without a team',()=>{
  const decisions={items:[{id:'14',tenantId:'org',question:'是否按期上线',status:'PENDING'}]}
  const result=dayRows({items:[task,{...task,id:'16',delegation:'RUNNING'},{...task,id:'17',delegation:'REVIEW'}],decisions},ready,now)
  assert.equal(result.length,5)
  assert.equal(new Set(result.map(r=>r.key)).size,5)
  assert.deepEqual(result.slice(0,3).map(row=>row.why).sort(),['待决策','AI 成果待你确认','AI 成果待你确认'].sort())
  assert.equal(result.at(-1).why,'AI 正在处理')
  assert.equal(dayRows(undefined,ready,now)[0].action,'审核成果')
  assert.equal(JSON.stringify(result).includes('私人资料'),false)
})
test('unknown, unavailable and mismatched WeTask sources never expose old ticket details',()=>{
  for(const s of ['CHECKING','UNAVAILABLE','LOGIN_REQUIRED','MISMATCH','UNMAPPED'])
    assert.deepEqual(dayRows(undefined,{...ready,sources:[{tenantId:'org',state:s}]},now),[])
  assert.deepEqual(dayRows(undefined,{...ready,items:[{...external,tenantId:'outside'}]},now),[])
  assert.deepEqual(dayRows(undefined,{...ready,enabled:false},now),[])
})
test('changing versions, identities and running delegations invalidate quick actions',()=>{
  const choice={key:teamKey(task),version:task.version,action:'progress'}
  const rows=patch=>dayRows({items:[{...task,...patch}]},undefined,now)
  assert.ok(currentChoice(rows({}),choice))
  for(const patch of [{version:4},{tenantId:'other'},{id:'other'},{role:'REVIEWER'},
    {delegation:'RUNNING'},{delegation:'FAILED'},{delegation:'STALE'},{status:'BLOCKED'}])
    assert.equal(currentChoice(rows(patch),choice),undefined)
  assert.ok(currentChoice(rows({}),{...choice,action:'submit'}))
  for(const patch of [{version:4},{tenantId:'other'},{role:'COLLABORATOR'},{status:'BLOCKED'},
      {status:'SUBMITTED'}, {delegation:'RUNNING'}, {delegation:'REVIEW'}, {version:undefined}])
    assert.equal(currentChoice(rows(patch),{...choice,action:'submit'}),undefined)
  assert.equal(currentChoice(rows({}),{...choice,action:'delete'}),undefined)
})
test('manager replies and reminders do not count as progress or invite automatic action',()=>{
  const list=dayRows({items:[{...task,id:'late',dueAt:'2026-03-04T03:00:00Z'},
    {...task,id:'help',status:'BLOCKED',signal:'GUIDANCE'},{...task,id:'asked',signal:'REMIND'},
    {...task,id:'submitted',status:'SUBMITTED'}]},undefined,now)
  assert.deepEqual(list.map(r=>r.why),['收到协调回复','收到催办','进行中'])
  assert.equal(list[0].action,'查看回复')
  assert.equal(list[1].progress,45)
  assert.equal(list[2].overdue,true)
})

test('submission remains visible at home without turning it into a new action or a plan source',()=>{
  const submitted={...task,status:'SUBMITTED',progress:65}
  const page={items:[submitted, {...task,tenantId:'other',status:'RETURNED_FOR_REVISION'}]}
  const home=dayRows(page,undefined,now,true)
  assert.equal(home.length,2)
  assert.equal(home[0].why,'已退回修改')
  assert.equal(home[0].revision,true)
  assert.equal(home[0].action,'看退回意见')
  assert.equal(home[1].action,'查看提交')
  assert.equal(home[1].waiting,true)
  assert.equal(home[1].shortcuts,false)
  assert.equal(home[1].progress,100)
  assert.equal(dayRows(page,undefined,now).length,1)
  assert.equal(workRow({...submitted,role:'REVIEWER'},now).action,'核对成果')
  assert.equal(workRow({...submitted,role:'DEPUTY'},now).waiting,false)
  assert.equal(workRow({...task,status:'EXTENSION_REQUESTED'},now).why,'申请延期')
})

test('home task filters use complete server counts across pages and keep the selected empty queue',()=>{
  const counts={ALL:47,CLAIM:12,IN_PROGRESS:25,SUBMITTED:10,BLOCKED:0}
  assert.deepEqual(workQueues(counts,'FOCUS').map(x=>x.count),[47,12,25,10])
  assert.deepEqual(workQueues(counts,'BLOCKED').map(x=>x.count),[47,12,25,0,10])
  const returned=workQueues({...counts,ALL:50,RETURNED_FOR_REVISION:3},'FOCUS')
  assert.deepEqual(returned.find(x=>x.key==='RETURNED_FOR_REVISION'),{key:'RETURNED_FOR_REVISION',count:3})
  assert.deepEqual(workQueues(undefined,'ALL'),[])
  assert.deepEqual(workQueues({ALL:0},'FOCUS'),[])
})
