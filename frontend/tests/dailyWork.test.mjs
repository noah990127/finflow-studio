import assert from 'node:assert/strict'
import test from 'node:test'
import { evidenceParts, evidenceCoverage, citations, classify, slash, dailyRecipe, dailyRequest, readPreferences, savedWriting } from '../src/domain/dailyWork.ts'
import { uploadSelectionError } from '../src/domain/fileUpload.ts'
import { dailyDrafts } from '../src/domain/dailyDrafts.ts'

test('existing writing settings opt in to no other scope and cannot supply tools or template contents',()=>{
  assert.deepEqual(savedWriting({role:' 主管 ',chat:'true',crew:1}),{role:'主管',style:'',avoid:'',chat:false,crew:false,paused:false})
  const writing=savedWriting({role:'私有岗位',chat:true,crew:true,paused:true,other:'忽略'})
  assert.equal(writing.paused,true)
  const plan=dailyRequest(0,'本周报告',writing,true,[])
  assert.doesNotMatch(plan.input,/chat|crew|paused|忽略|私有岗位/)
  assert.doesNotMatch(dailyRecipe(plan.input,4).instructions,/私有岗位/)
})

test('coverage separates prepared files, extraction, summaries, invalid numbers and uncited drafts',()=>{
  const refs=Array.from({length:50},(_,i)=>({id:'r'+i,version:7}))
  const pending=evidenceCoverage(refs,['第一份'],'资料 1')
  assert.equal(pending.final,undefined)
  assert.equal(pending.prepared,1)
  const result=evidenceCoverage(refs,['第一份','【分段摘要，须核对原文】'],'资料1至资料50',
    '资料 ２、资料 2、资料 5-7。资料 0，资料 8-1，资料51，2026 年')
  assert.equal(result.extracted,50)
  assert.equal(result.final,4)
  assert.equal(result.rows[1].summary,true)
  assert.equal(result.rows[1].url,'/api/files/r1/download?version=7')
  assert.equal(result.rows[0].cited,false)
  assert.deepEqual(result.invalid,['资料 0','资料 8-1','资料51'])
  assert.equal(citations('资料1-999999999999999999999',50).cited.size,0)
  assert.equal(evidenceParts('资料　２',refs)[0].url,result.rows[1].url)
  assert.equal(evidenceCoverage(refs,['资料 1 · 第 7 版\n【分段摘要，须核对原文】'],'').rows[0].summary,true)
  assert.equal(evidenceCoverage(refs,['原文片段\n【分段摘要，须核对原文】'],'').rows[0].summary,false)
  assert.deepEqual(evidenceCoverage([],[],'','资料 2').invalid,['资料 2'])
})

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

test('unsent text, local files and pending IDs stay in one account and project until explicitly reopened',()=>{
  const drafts=dailyDrafts('alice')
  const grant=id=>({id,status:'ACTIVE'})
  drafts.restrict([grant('A'),grant('B')])
  const file=new File(['private'],'备注.txt')
  const pending={project:'A',session:'session',requestId:'key',body:'request'}
  const draft={scene:1,notes:'项目甲',files:[file],selected:[],review:false,usePrefs:false,pending}
  drafts.remember('alice','A',draft)
  draft.files.length=0
  assert.equal(drafts.uploads.has(file),false)
  assert.equal(drafts.has('bob','A'),false)
  assert.equal(drafts.take('bob','A','A',[]),undefined)
  assert.equal(drafts.take('alice','B','B',[]),undefined)
  assert.equal(drafts.take('alice','A','B',[]),undefined)
  assert.equal(drafts.take('alice','A',undefined,[]),undefined)
  drafts.remember('alice','B',{...draft,notes:'项目乙'})
  assert.equal(drafts.has('alice','A'),true)
  assert.deepEqual(drafts.take('alice','A','A',[]),{...draft,files:[file],removed:0})
  assert.equal(drafts.take('alice','A','A',[]),undefined)
  const second=drafts.take('alice','B','B',[])
  assert.equal(second.notes,'项目乙')
  assert.equal(second.pending,undefined)
  assert.equal(drafts.uploads.has(file),false)
})

test('drafts revalidate each source against the active workspace without upgrading to a new version',()=>{
  const drafts=dailyDrafts('alice')
  drafts.restrict([{id:'A',status:'ACTIVE'}])
  const selected=['ready','updated','other','deleted','unready','renamed','internal'].map(id=>({id,version:4,name:id}))
  const draft={scene:3,notes:'汇总',files:[],selected,review:true,usePrefs:true}
  drafts.remember('alice','A',draft)
  const resource=(id,patch={})=>({id,name:id,projectId:'A',status:'READY',resourceType:'DATA_FILE',currentVersion:4,...patch})
  const actual=drafts.take('alice','A','A',[resource('ready'),resource('updated',{currentVersion:5}),
    resource('other',{projectId:'B'}),resource('unready',{status:'PROCESSING'}),resource('renamed',{name:'更名'}),
    resource('internal',{resourceType:'DELIVERABLE'})])
  assert.deepEqual(actual.selected,[selected[0]])
  assert.equal(actual.removed,6)
  drafts.remember('alice','A',draft)
  drafts.restrict([{id:'A',status:'ARCHIVED'}])
  drafts.remember('alice','A',draft)
  drafts.restrict([{id:'A',status:'ACTIVE'}])
  assert.equal(drafts.has('alice','A'),false)
})

test('a page without projects keeps its own local draft and never sends it to a different session',()=>{
  const drafts=dailyDrafts('alice')
  drafts.restrict([])
  const draft={scene:1,notes:'草稿',files:[],selected:[],review:true,usePrefs:true}
  drafts.remember('alice','',draft)
  assert.equal(drafts.has('alice',''),true)
  assert.equal(dailyDrafts('alice').has('alice',''),false)
  drafts.restrict([{id:'A',status:'ACTIVE'}])
  assert.equal(drafts.has('alice',''),true)
  assert.equal(drafts.has('alice','A'),false)
  const file = new File(['private'],'私人资料.txt')
  drafts.remember('alice','',{...draft, files:[file]})
  drafts.restrict([{id:'A',status:'ACTIVE'}, {id:'P',status:'ACTIVE',personalSpace:true}])
  assert.equal(drafts.has('alice',''),false)
  assert.equal(drafts.has('alice','A'),false)
  assert.equal(drafts.take('alice','P','A',[]),undefined)
  assert.equal(drafts.take('bob','P','P',[]),undefined)
  const restored = drafts.take('alice','P','P',[])
  assert.equal(restored.notes,'草稿')
  assert.equal(restored.files[0],file)
})

test('daily formats are optional, pinned in selection order, isolated from later user edits',()=>{
  const selected=['xlsx','pptx','docx','pdf']
  const request=dailyRequest(0,'工作周报',readPreferences(),true,[],selected)
  selected.reverse()
  assert.deepEqual(request.dailyFormats,['xlsx','pptx','docx','pdf'])
  assert.equal('dailyFormats' in dailyRequest(0,'工作周报',readPreferences(),true,[]),false)
  for(const invalid of [['docx','docx'],['zip'],['xlsx','xlsm']])
    assert.throws(()=>dailyRequest(0,'工作周报',readPreferences(),true,[],invalid))
})
