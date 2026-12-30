import test from 'node:test'
import assert from 'node:assert/strict'
import { activeGuides, guideRows, markKey, readMarks } from '../src/teamops/taskGuide.ts'

const content={title:'回款核对',scenario:'季度',steps:'核对金额；核对单位\n核对金额',checks:'若币种不同需重新核算',pitfalls:'仅限本部门'}
const guide={id:'m',content,projectId:'p',version:2,original:true,expiresAt:'2030-01-01T00:00:00Z'}
const scope={actor:'alice',tenant:'delivery',task:{id:'t',version:2,projectId:'p'}}

test('only live editions for this project remain in the supplied relevance order',()=>{
  const now=Date.parse('2029-11-03T00:00:00Z')
  const entries=[{...guide,projectId:'not-visible'},{...guide,version:0},
    {...guide,expiresAt:'unparseable'},{...guide,expiresAt:new Date(now).toISOString()},guide,
    ...['b','c','d'].map(id=>({...guide,id}))]
  assert.deepEqual(activeGuides(entries,'p',now).map(g=>g.id),['m','b','c'])
  assert.deepEqual(activeGuides(entries,'p',Date.parse(guide.expiresAt)),[])
  assert.deepEqual(activeGuides(entries,'',now),[])
})

test('never merges repeated checks or cuts off long conditions',()=>{
  assert.deepEqual(guideRows(content),[
    {kind:'步骤',text:'核对金额'},{kind:'步骤',text:'核对单位'},{kind:'步骤',text:'核对金额'},
    {kind:'核对',text:content.checks},
  ])
  const long='每一项都要保留\n'.repeat(31)+'例外条件'
  assert.deepEqual(guideRows({...content,steps:long})[0],{kind:'步骤',text:long})
})

test('personal checks cannot follow another account, team, project, task or changed version',()=>{
  const key=markKey(scope,guide)
  assert.doesNotMatch(key,/回款核对|季度|仅限本部门|若币种不同/)
  for (const patch of [{actor:'bob'},{tenant:'other'},{task:{...scope.task,id:'u'}},
    {task:{...scope.task,version:3}}]) assert.notEqual(markKey({...scope,...patch},guide),key)
  for (const patch of [{id:'other'},{version:3}]) assert.notEqual(markKey(scope,{...guide,...patch}),key)
  assert.throws(()=>markKey({...scope,actor:''},guide))
  assert.throws(()=>markKey(scope,{...guide,projectId:'other'}))
})

test('only a bounded set of checkbox indices can be restored from tab storage',()=>{
  assert.deepEqual(readMarks('[0,2,2]',3),[0,2])
  for (const raw of [null,'','{}','broken','[0,-1]','[1.2]','[0,3]','[false]','["task-text"]','[0,1,2,2]',' '.repeat(514)+'[1]'])
    assert.deepEqual(readMarks(raw,3),[])
})
