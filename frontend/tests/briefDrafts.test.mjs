import assert from 'node:assert/strict'
import test from 'node:test'
import { briefDrafts } from '../src/teamops/briefDrafts.ts'

test('an unsent team message can reappear only for its own user, organization and view',()=>{
  const drafts=briefDrafts()
  drafts.reset('alice')
  const key=(actor='alice',company='A',scope={})=>drafts.key(actor,company,scope)
  drafts.save(key(),'今天需要准备的材料','query')
  assert.deepEqual(drafts.read(key()),{mode:'query',text:'今天需要准备的材料'})
  for (const another of [key('bob'),key('alice','B'),...[{mine:'true'},{unitId:'3'},{owner:'bob'},{projectId:'会计'}].map(scope=>key('alice','A',scope))])
    assert.equal(drafts.read(another),undefined)
  drafts.save(key(),'','query')
  assert.equal(drafts.read(key()),undefined)
})
test('sign-out discards content including late writes and cannot restore it in the next session',()=>{
  const drafts=briefDrafts()
  drafts.reset('alice')
  const key=drafts.key('alice','A',{})
  drafts.save(key,'审批草稿','draft')
  drafts.reset('')
  drafts.save(key,'延迟的请求','agent')
  drafts.reset('bob')
  drafts.save(key,'延迟的输入','query')
  assert.equal(drafts.read(key),undefined)
  drafts.reset('alice')
  assert.equal(drafts.read(key),undefined)
})
test('identifiers are distinct even with delimiter characters and the cache is bounded',()=>{
  const drafts=briefDrafts()
  drafts.reset('用户')
  const key=(projectId,owner)=>drafts.key('用户','A',{projectId,owner})
  drafts.save(key('a/b','c'),'确认发货','draft')
  assert.equal(drafts.read(key('a','b/c')),undefined)
  for(let i=0;i<24;i++)drafts.save(key('a',String(i)),'项目草稿','auto')
  assert.equal(drafts.read(key('a/b','c')),undefined)
})
