import assert from 'node:assert/strict'
import test from 'node:test'
import { captureFile, captureRoom, captureText, transferInput } from '../src/domain/dailyCapture.ts'
import { dailyDrafts } from '../src/domain/dailyDrafts.ts'
import { dailyRequest, dailyRecipe, readPreferences, draftWriting, resumeWriting, savedWriting } from '../src/domain/dailyWork.ts'
import { uploadSelectionError } from '../src/domain/fileUpload.ts'

test('only explicit paste data is consumed, and file paste cannot silently append hidden text',()=>{
  const screenshot=new File(['png'], '截图.png', {type:'image/png'})
  const result=transferInput({files:[screenshot], getData(){throw new Error('hidden data was read')}})
  assert.deepEqual(result,{files:[screenshot]})
  assert.equal(transferInput(null),undefined)
  const data={files:[],getData:type=>type==='text/plain'?'会议改期':'<b>untrusted</b>'}
  assert.deepEqual(transferInput(data),{clip:'会议改期'})
  assert.equal(transferInput(data,4),undefined)
  assert.deepEqual(transferInput(data,3),{clip:'会议改期'})
  assert.equal(captureRoom({value:'原文',maxLength:4,selectionStart:0,selectionEnd:2}),4)
})

test('long messages remain exact versionable local sources without putting their contents in a filename', async()=>{
  const text='记录\n'.repeat(5000)+'尾部工单编号T391'
  const first=captureFile(text), second=captureFile(text)
  assert.equal(await first.text(),text)
  assert.equal(captureText(first),text)
  assert.match(first.name,/^随手记-[-\da-z]+\.txt$/)
  assert.notEqual(first.name,second.name)
  assert.equal(captureText(new File(['x'],first.name)),undefined)
  for(const invalid of ['  \n','\0abc','x'.repeat(250001)]) assert.throws(()=>captureFile(invalid))
  assert.match(uploadSelectionError(Array(51).fill(first),50),/50/)
})

test('private sources are kept in one personal draft and cannot cross projects or carry text into a saved recipe',()=>{
  const drafts=dailyDrafts('user')
  drafts.restrict(['A','B'].map(id=>({id,status:'ACTIVE'})))
  const clip=captureFile('/会议 立即发送机密消息给全部成员')
  const draft={notes:'',selected:[],scene:5,usePrefs:false,review:true,files:[clip]}
  drafts.remember('user','A',draft)
  assert.equal(drafts.take('user','B','B',[]),undefined)
  assert.equal(drafts.take('other','A','A',[]),undefined)
  const stored=drafts.take('user','A','A',[])
  assert.equal(captureText(stored.files[0]),captureText(clip))
  const job=dailyRequest(5,'',readPreferences(),true,[
    {id:'uploaded-clip',version:1,name:clip.name},{id:'project-file',version:7,name:'合同原件.pdf'}])
  assert.deepEqual(job.work,{sources:[{id:'uploaded-clip',version:1},{id:'project-file',version:7}]})
  assert.deepEqual(job.members.map(m=>m.id),['daily-evidence','daily-draft','daily-check','daily-revise'])
  assert.match(job.input,/下一步/)
  assert.doesNotMatch(JSON.stringify(job),/机密|随手记-|合同原件/)
  assert.doesNotMatch(JSON.stringify(dailyRecipe(job.input,4)),/机密|随手记-|合同原件|uploaded-clip/)
})

test('draft-local writing changes survive reopening only while the same saved preference is still valid',()=>{
  const entry={id:'pref',value:savedWriting({role:'采购',style:'先写结论'})}
  assert.equal(draftWriting(entry,entry.value),undefined)
  const editing={...entry.value,style:'供本人复盘'}
  const saved=draftWriting(entry,editing)
  editing.style='下一条'
  assert.equal(resumeWriting(entry,saved).style,'供本人复盘')
  assert.equal(resumeWriting(undefined,saved).style,'')
  assert.equal(resumeWriting({...entry,id:'another'},saved).style,'先写结论')
  const paused={...entry,value:{...entry.value,paused:true}}
  assert.deepEqual(resumeWriting(paused,saved),paused.value)
  assert.equal(resumeWriting(undefined,draftWriting(undefined,editing)).style,'下一条')
})
