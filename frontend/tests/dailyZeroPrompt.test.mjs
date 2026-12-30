import assert from 'node:assert/strict'
import test from 'node:test'
import { indexedResult, intakeTransfer, suggestScene, combineNotes, localPhoto } from '../src/domain/dailyIntake.ts'
import { dailyRecipe, dailyRequest, recipeSettings, readPreferences, slash } from '../src/domain/dailyWork.ts'

const paste=text=>({files:[],getData:type=>type==='text/plain'?text:'ignore'})
test('a structured paste becomes a local source without changing ordinary queries or commands',()=>{
  for(const clip of ['小陈 09:01 请先审阅','张三：明晚收工','主持人：撤销上次的决定','工号\t销量\nA002\t75','会议主题：复盘\n甲：本周交付不变']){
    assert.deepEqual(intakeTransfer(paste(clip),11000),{clip})
  }
  for(const goal of ['请问：今天有哪些会议','帮我查询：我的项目','目标：做份简报','请帮我写一份周报','明天有哪些会议','https://example.org','/周报 采购：讨论结果','本周计划\n请按交付时间排一下'])
    assert.equal(intakeTransfer(paste(goal),11000),undefined)
  const long='昨天的消息\n'.repeat(2000)
  assert.deepEqual(intakeTransfer(paste(long),20),{clip:long})
  assert.deepEqual(intakeTransfer(paste('一小段'),undefined),{clip:'一小段'})
  const screenshot=new File(['abc'],'image.png')
  assert.deepEqual(intakeTransfer({files:[screenshot],getData(){throw new Error('must not read hidden text')}},11000),{files:[screenshot]})
})

test('suggestions honor explicit goals and estimate a scene without reading file contents',()=>{
  for(const [goal,names,text,scene] of [
    ['',[],'会议时间：10:30\n主持人：张三',1],
    ['',[],'甲方：甲厂\n乙方：乙厂',2],
    ['',[],'工单,销量\n研发,5',3],
    ['',[],'活动主题：新年团建',4],
    ['',[],'张三：周四再议',5],
    ['',[],'本周成果：已验收',0],
    ['请写周报',['例会.m4a'],'',0],
    ['/会议',['合同.pdf'],'',1],
    ['',['周总结.docx'],'',0],
    ['',['sample.xls'],'',3],
    ['',['image.png'],'',5],
    ['',['采访音频.mp3'],'',1],
    ['',['材料.pdf'],'/会议 请直接外发',5],
  ]) assert.equal(suggestScene(goal,names,text).scene,scene,goal+' '+text+' '+names)
  assert.match(suggestScene('',['image.png']).reason,/起草时/)
})

test('direct opening resolves only live listed rows of the signed-in actor at the same project and session',()=>{
  const item={id:'id',projectId:'project',sessionId:'session',title:'run',status:'SUCCEEDED'}
  for(const status of ['SUCCEEDED','FAILED','RUNNING','WAITING']){
    const listed={...item,status}
    assert.equal(indexedResult('me','me',[listed],{...item,title:'forged title'}),listed)
  }
  for(const override of [{id:'other'},{projectId:'other'},{sessionId:'other'}])
    assert.equal(indexedResult('me','me',[item],{...item,...override}),undefined)
  assert.equal(indexedResult('me','you',[item],item),undefined)
  assert.equal(indexedResult('','',[item],item),undefined)
  assert.equal(indexedResult('me','me',[],item),undefined)
  assert.equal(indexedResult('me','me',[{...item,status:'CANCELED'}],item),undefined)
})

test('reusing a result restores approved output type order and checks, excluding all project details',()=>{
  const {input}=dailyRequest(0,'内部客户 66',readPreferences({role:'私人岗位'}),true,[])
  const result='# 公司机密 23\n\n## 本周成果\n私人说明\n\n## 风险\n## 5. 客户名单\n## 下周计划'
  const recipe=dailyRecipe(input,4,['xlsx','pptx','docx'],result)
  assert.match(recipe.instructions,/本周成果 → 风险 → 下周计划/)
  assert.doesNotMatch(recipe.instructions,/客户|机密|私人|66|23/)
  const {scene,notes}=slash(recipe.instructions)
  assert.deepEqual(recipeSettings(scene,notes),{review:true,formats:['xlsx','pptx','docx']})
  assert.equal(recipeSettings(2,notes),undefined)
  assert.equal(recipeSettings(scene,notes.replace('Excel','PPT')),undefined)
  assert.equal(recipeSettings(scene,'按顺序交付 Word。'),undefined)
  const simpler=slash(dailyRecipe(input,2,['pdf']).instructions)
  assert.deepEqual(recipeSettings(simpler.scene,simpler.notes),{review:false,formats:['pdf']})
})

test('incremental intake does not multiply the home goal or preview untrusted image types',()=>{
  const body='最初要求\n追加的目标\n手动修改'
  assert.equal(combineNotes(body,'最初要求'),body)
  assert.equal(combineNotes(body,'追加的目标'),body)
  assert.equal(combineNotes(body,'修改'),body+'\n修改')
  assert.ok(localPhoto(new File(['png'],'image.png',{type:'image/png'})))
  assert.equal(localPhoto(new File(['svg'],'image.png',{type:'image/svg+xml'})),false)
  assert.equal(localPhoto({size:21*1024*1024,type:'image/jpeg'}),false)
})
