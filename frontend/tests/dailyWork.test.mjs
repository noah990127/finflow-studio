import assert from 'node:assert/strict'
import test from 'node:test'
import { evidenceParts, classify, slash, dailyRecipe, dailyRequest, readPreferences } from '../src/domain/dailyWork.ts'
import { uploadSelectionError } from '../src/domain/fileUpload.ts'

test('daily launch handles IME slash commands without rewriting ordinary instructions',()=>{
  assert.deepEqual(slash('／会议  第一次会议\n已结项'),{scene:1,notes:'第一次会议\n已结项'})
  assert.equal(slash('/审合同')?.scene,2)
  assert.equal(slash('请查看 /周报'),undefined)
  assert.equal(slash('/周报表'),undefined)
  assert.equal(classify(['未命名.wav']),1)
  assert.equal(classify(['预算.xlsx','清单.csv']),3)
  assert.equal(classify(['采购合同.pdf']),2)
})
test('grounding and independent review are separate stages without write capabilities',()=>{
  const refs=Array.from({length:50},(_,i)=>({id:'r'+i,version:4,name:'private name'}))
  const prefs=readPreferences({style:'先写结论',avoid:'敏感词',role:'接手人'})
  const plan=dailyRequest(1,'',prefs,true,refs)
  assert.equal(plan.members.length,4)
  assert.deepEqual(plan.work.sources[49],{id:'r49',version:4})
  assert.deepEqual(Object.keys(plan.work),['sources'])
  assert.ok(plan.input.includes('先写结论') && !JSON.stringify(plan).includes('private name'))
  assert.throws(()=>dailyRequest(1,'',prefs,true,refs.concat(refs[0])))
  assert.throws(()=>dailyRequest(1,'',prefs,true,[]))
  assert.equal(dailyRequest(0,'报告',readPreferences(),false,[]).members.length,2)
  assert.equal(uploadSelectionError(refs,50),'')
  assert.ok(uploadSelectionError(refs))
})

test('only references from the verified file list become versioned links',()=>{
  const parts=evidenceParts('资料 1 的第 3 页，对照资料2和资料55。https://example.org',[{id:'abc-1',version:3},{id:'../../bad',version:2}])
  assert.deepEqual(parts.filter(p=>p.url),[{part:'资料 1',url:'/api/files/abc-1/download?version=3'}])
  assert.equal(parts.map(p=>p.part).join(''),'资料 1 的第 3 页，对照资料2和资料55。https://example.org')
})

test('recipe restores the scene without keeping confidential notes, names, or personal preferences',()=>{
  const plan=dailyRequest(0,'本周敏感记录',readPreferences({role:'私人职务'}),true,[{id:'secret',version:4}])
  const template=dailyRecipe(plan.input,4)
  assert.equal(slash(template.instructions).scene,0)
  assert.match(template.instructions,/独立核查/)
  assert.doesNotMatch(template.instructions,/本周敏感|私人职务|secret/)
  assert.doesNotMatch(dailyRecipe(plan.input,2).instructions,/独立核查/)
  assert.equal(dailyRecipe('转述\n'+plan.input,4),undefined)
})
