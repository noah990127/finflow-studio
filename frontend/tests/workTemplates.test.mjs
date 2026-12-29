import test from 'node:test'
import {contextOf,personalRoute,directQuestion,workGoal} from '../src/teamops/teamAgent.ts'
import assert from 'node:assert/strict'
import { offerPersonalDraft,takePersonalDraft } from '../src/teamops/agentHandoff.ts'
import { flowFields,fillFlow } from '../src/teamops/workTemplates.ts'

test('each labelled field is asked once and filled literally, even for dollar signs and nested instructions',()=>{
  const input = '【填写：月份】的预期、【填写:月份】的实际数据。负责人为【填写：负责人】。'
  assert.deepEqual(flowFields(input),['月份','负责人'])
  assert.equal(fillFlow(input,new Map([['月份',' $& '],['负责人','【填写:月份】']])),
    '$&的预期、$&的实际数据。负责人为【填写:月份】。')
})
test('malformed fields are preserved and variable names confer no access to language objects',()=>{
  const text = '【填写:__proto__】 【填写：】 【填写：断\n行】'
  assert.deepEqual(flowFields(text),['__proto__'])
  assert.equal(fillFlow(text,new Map()),text)
  assert.equal(fillFlow(text,new Map([['__proto__','纯文本']])), '纯文本 【填写：】 【填写：断\n行】')
})

test('only the workflow handoff accepts long instructions up to the private editor limit',()=>{
  const plan='步骤'.repeat(6000)
  globalThis.location = {hash:'#/team'}
  try {
    offerPersonalDraft('employee',plan)
    assert.equal(location.hash,'#/team')
    offerPersonalDraft('employee',plan+'!',true)
    assert.equal(takePersonalDraft('employee'),'')
    offerPersonalDraft('employee',plan,true)
    assert.equal(location.hash,'/')
    assert.equal(takePersonalDraft('employee'),plan)
    assert.equal(takePersonalDraft('employee'),'')
  } finally { delete globalThis.location }
})

test('knowledge searches enter scoped conversations and an old answer cannot stand in for a current publication',()=>{
  for(const query of ['查团队标准，怎么做发布评审','项目已发布的流程有哪些','搜一下项目方法库','按照团队的规范，会议怎么组织','search team playbooks']) {
    assert.equal(personalRoute(query,false),'goal',query)
    assert.equal(workGoal(query),true,query)
    assert.equal(directQuestion(query),false,query)
  }
  assert.equal(personalRoute('分析当前项目文件中的标准',false),'project')
  for(const kind of ['standard','method']) {
    const history=contextOf([{type:'answer',text:'上一版条款',question:'查项目方法',evidence:[{sources:[{kind}]}]}])
    assert.match(history[0].answer,/重新查询/)
    assert.doesNotMatch(JSON.stringify(history),/上一版条款/)
  }
})
test('old conversation history without evidence or source arrays still reopens',()=>{
  const turns = [{type:'answer',text:'第一条',question:'问题'},
    {type:'answer',text:'第二条',question:'追问',evidence:[{label:'查看依据'}]}]
  assert.deepEqual(contextOf(turns).map(t=>t.answer),['第一条','第二条'])
})
