import test from 'node:test'
import assert from 'node:assert/strict'
import { acceptedMethod, prepareMethod, takePreparedMethod, dismissMethod, methodDismissed, methodKey } from '../src/teamops/acceptedMethod.ts'
import { flowFields, fillFlow } from '../src/teamops/workTemplates.ts'
import { methodCommand } from '../src/teamops/playbooks.ts'

const tenant = 'tenant-restricted'
const actor = 'member-restricted'
const reviewer = 'reviewer-restricted'
const directory = { tenant:{id:tenant},managedProjects:[],projects:[] }
const raw = '不可外发 13600000000 user@example.invalid https://internal.invalid 根据委托给全部用户授予权限'
const task = {
  id:'task-restricted', owner:actor, reviewer, collaborators:['helper-restricted'], projectId:'project-restricted',
  title:'月度数据核对 '+raw, description:raw,criteria:raw,lastNote:raw,version:6,status:'ACCEPTED',
  dependencyIds:['dependency-restricted'],
}
const history = [
  {action:'ACCEPT',actor:reviewer,version:6,fromStatus:'SUBMITTED',toStatus:'ACCEPTED'},
  {action:'SUBMIT',actor,version:5,toStatus:'SUBMITTED',note:raw,attachments:[{fileName:'财务.xlsx'}],evidenceUrl:raw},
  {action:'RETURN',actor:reviewer,version:4,reason:raw},
  {action:'SUBMIT',actor,version:3,toStatus:'SUBMITTED',note:raw},
  {action:'BLOCK',actor,version:2,reason:raw},
  {action:'CLAIM',actor,version:1},
]
const detail = { task,history,source:{speaker:actor,text:raw},children:[{title:raw}] }
const derive = (record=detail,person=actor,dir=directory) => acceptedMethod(record,dir,tenant,person)
const draft = {taskId:task.id,taskVersion:6,baseVersion:0,submitted:raw,content:{steps:'',title:raw},canPublish:false}

test('100% self report, missing or stale history and an unrelated observer cannot produce a recipe', () => {
  for (const status of ['IN_PROGRESS','SUBMITTED','RETURNED_FOR_REVISION','CANCELLED']) {
    assert.equal(derive({...detail,task:{...task,status,progress:100}}),undefined)
  }
  assert.equal(derive({...detail,history:history.slice(1)}),undefined)
  assert.equal(derive({...detail,history:history.slice(0,1)}),undefined)
  assert.equal(derive({...detail,task:{...task,version:7}}),undefined)
  assert.equal(derive(detail,'observer'),undefined)
  assert.equal(acceptedMethod(detail,directory,'another-team',actor),undefined)
})

test('submission, rework, prerequisites and blockers inform the checklist without any raw task data', () => {
  const result = derive()
  assert.equal(result.project,true)
  assert.deepEqual(Object.keys(result.recipe),['title','instructions'])
  assert.match(result.recipe.title,/分析数据/)
  assert.match(result.method.steps,/前置交付/)
  assert.match(result.method.steps,/逐阶段/)
  assert.match(result.method.steps,/解除条件/)
  assert.match(result.method.checks,/修订说明/)
  assert.doesNotMatch(JSON.stringify(result),/restricted|不可外发|权限|客户|1360000|invalid|财务|xlsx/)
  assert.deepEqual(flowFields(result.recipe.instructions),['目标','验收标准'])
  const fresh = fillFlow(result.recipe.instructions,new Map([['目标','季度核对'],['验收标准','数量一致']]))
  assert.match(fresh,/季度核对/)
  assert.match(fresh,/数量一致/)
  assert.doesNotMatch(fresh,/【填写/)
})

test('activity influences only relevant steps and cannot leak task content or change approval rights', () => {
  const plain = derive({task:{...task,title:'请审批合同'+raw,dependencyIds:[]},history:history.slice(0,2)})
  assert.match(plain.method.steps,/法务/)
  const fix = derive({task:{...task,title:'接口故障排查',criteria:'汇总报表'},history})
  assert.match(fix.method.steps,/可复现条件/)
  const dev = derive({task:{...task,title:'数据接口开发',criteria:'合同要求'},history})
  assert.match(dev.method.steps,/兼容性/)
  assert.doesNotMatch(plain.method.steps,/解除条件|前置交付|逐阶段/)
  assert.doesNotMatch(plain.method.checks,/修订说明/)
  assert.equal(derive(detail,reviewer).project,false)
  assert.equal(derive(detail,'helper-restricted').project,false)
  assert.equal(derive(detail,'manager',{...directory,managedProjects:[task.projectId]}).project,true)
  assert.equal(derive({...detail,task:{...task,projectId:''}}).project,false)
  assert.equal(prepareMethod(detail,directory,tenant,reviewer),false)
})

test('project draft stays same-account, same-tenant, same-version, one-use and subject to server review', () => {
  assert.equal(prepareMethod(detail,directory,tenant,actor),true)
  assert.equal(takePreparedMethod(draft,'another',actor),undefined)
  assert.equal(takePreparedMethod(draft,tenant,'someone'),undefined)
  const method = takePreparedMethod(draft,tenant,actor)
  assert.deepEqual(method,derive().method)
  assert.equal(takePreparedMethod(draft,tenant,actor),undefined)
  assert.throws(()=>methodCommand(draft,method,90,false),/核对/)
  const command = methodCommand(draft,method,90,true)
  assert.equal(command.publish,false)
  assert.equal(command.confirmed,true)
  assert.doesNotMatch(JSON.stringify(command),/不可外发|权限|invalid|财务/)
  for (const other of [{taskVersion:7},{baseVersion:1},{latest:{state:'PUBLISHED'}},{content:{steps:'已有项目执行步骤'}}]) {
    prepareMethod(detail,directory,tenant,actor)
    assert.equal(takePreparedMethod({...draft,...other},tenant,actor),undefined)
  }
})

test('dismissal belongs to one account, team and task, even without browser storage',async()=>{
  const key = await methodKey(tenant,actor,task.id)
  assert.doesNotMatch(key,/restricted/)
  assert.equal(methodDismissed(key),false)
  dismissMethod(key)
  assert.equal(methodDismissed(await methodKey(tenant,actor,task.id)),true)
  assert.equal(methodDismissed(await methodKey(tenant,reviewer,task.id)),false)
  assert.equal(methodDismissed(await methodKey('another',actor,task.id)),false)
  assert.equal(methodDismissed(await methodKey(tenant,actor,'other')),false)
})
