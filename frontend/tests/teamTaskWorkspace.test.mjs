import {test} from 'node:test'
import assert from 'node:assert/strict'
import {previewPath, resultVersions, versionLabel, workBrief} from '../src/teamops/taskWorkspace.ts'
import {reception} from '../src/teamops/taskReception.ts'

const task={id:'t',version:7,owner:'bo',reviewer:'qi',collaborators:[],criteria:'复核一季度差额',progress:60,
  actions:['CLAIM'],status:'PENDING_CLAIM', risks:[]}
const history=[
  {version:1,action:'CONFIRM',criteria:task.criteria},
  {version:2,action:'PROGRESS',progress:60,note:'原任期未选中的记录',evidenceUrl:'https://example.org'},
  {version:3,action:'REQUEST_TRANSFER',reason:'原负责人轮岗',note:'已删减的个人内容'},
  {version:4,action:'APPROVE_TRANSFER',owner:'bo',note:'只带公开结论'},
]
test('recipient gets three lines and cited records without resurrecting omitted or private text',()=>{
  const brief=workBrief(task,history,reception(task,history,'bo'),'','')
  assert.match(brief.state,/60%/)
  assert.match(brief.fact,/原负责人轮岗/)
  assert.match(brief.decision,/认领/)
  assert.deepEqual(brief.references.map(i=>i.version),[4,2,3])
  assert.doesNotMatch(JSON.stringify(brief),/https:|原任期|已删减/)
})

test('sender sees a decision appropriate to the authorized edit, not automatic reallocation',()=>{
  const ongoing={...task,status:'IN_PROGRESS'}
  const updates=[...history,{version:5,action:'PROGRESS',progress:60,note:'已核对两项差额'},
    {version:8,action:'PROGRESS',progress:60,note:'尚不可见'}]
  const brief=workBrief(ongoing,updates,undefined,'','REQUEST_TRANSFER')
  assert.match(brief.state,/已核对两项/)
  assert.match(brief.fact,/一季度/)
  assert.doesNotMatch(JSON.stringify(brief),/尚不可见|原任期/)
  assert.match(brief.decision,/批准前仍由原负责人/)
  assert.deepEqual(brief.references.map(item=>item.version),[5,1])
  assert.match(workBrief(ongoing,updates,undefined,'','HANDOVER').decision,/负责人不变/)
  assert.match(workBrief(ongoing,updates,undefined,'','APPROVE_TRANSFER').decision,/新负责人认领/)
})

test('re-review retains return reason, current and previous version and dependency block',()=>{
  const pending={...task,status:'SUBMITTED',actions:['ACCEPT','RETURN']}
  const review=[...history,{version:5,action:'SUBMIT',note:'A'},{version:6,action:'RETURN',reason:'欠缺三月'},
    {version:7,action:'SUBMIT',note:'B'}]
  const brief=workBrief(pending,review,reception(pending,review,'qi'),'先验收前置任务。','')
  assert.match(brief.fact,/欠缺三月/)
  assert.match(brief.decision,/先验收前置任务/)
  assert.deepEqual(brief.references.map(item=>item.version),[5,7,6])
  const versions=resultVersions(pending,review)
  assert.deepEqual(versions.map(item=>item.version),[7,5,2])
  assert.deepEqual(versions.map(item=>versionLabel(pending,item,review)),['本次交付','已退回','进展附件'])
  assert.equal(versionLabel({...pending,version:8,status:'ACCEPTED'},versions[0], [...review,{version:8,action:'ACCEPT'}]),'已验收')
})

test('preview paths use only the shared event version with a bounded file index',()=>{
  assert.equal(previewPath('tenant/a','t#',3,2),'/api/teamops/tenant%2Fa/tasks/t%23/evidence/3/rendered-preview?index=2')
  for (const index of [-1,4,0.5,NaN]) assert.equal(previewPath('a','t',1,index),'')
  assert.equal(previewPath('a','t',0,1),'')
  const events=[{version:2,action:'PROGRESS',evidenceUrl:'javascript:void(0)'},{version:3,action:'PROGRESS',attachments:[{}]},
    {version:4,action:'CLAIM',attachment:{}},{version:9,action:'SUBMIT'}]
  assert.deepEqual(resultVersions(task,events).map(i=>i.version),[3])
})
