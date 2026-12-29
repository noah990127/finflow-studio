import test from 'node:test'
import assert from 'node:assert/strict'
import {selectPassage,renderedPassage,editedBody} from '../src/domain/assistantCanvas.ts'

test('only the selected instance changes, including emoji, pipes and repeated text',()=>{
  const original='# 汇报 ✨\n|任务|进度|\n|---|---|\n|调研|45%|\n|交付|45%|'
  assert.equal(renderedPassage(original,'45%'),undefined)
  const start=original.lastIndexOf('45%')
  const selection=selectPassage(original,start,start+3)
  assert.equal(editedBody(original,{original,selection,text:'65%'}),original.replace('交付|45%','交付|65%'))
  const heading=renderedPassage(original,'汇报 ✨')
  assert.equal(editedBody(original,{original,selection:heading,text:'发版'}),original.replace('汇报 ✨','发版'))
})

test('late, incorrect and oversized edits cannot overwrite the draft',()=>{
  const original='根据原文 4 份报告。'
  const selection=renderedPassage(original,'4 份')
  const edit={original,selection,text:'四份'}
  assert.throws(()=>editedBody(original+'新内容',edit),/变化/)
  assert.throws(()=>editedBody(original,{...edit,selection:{...selection,start:4}}),/变化/)
  assert.throws(()=>editedBody(original,{...edit,text:'字'.repeat(700000)}),/2 MiB/)
  assert.equal(renderedPassage(original,'不存在'),undefined)
  assert.equal(selectPassage(original,2,2),undefined)
  assert.equal(selectPassage(original,-1,4),undefined)
  assert.equal(selectPassage(original,0,100),undefined)
})
