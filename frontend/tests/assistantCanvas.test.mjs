import test from 'node:test'
import assert from 'node:assert/strict'
import {selectPassage,renderedPassage,editedBody,reviewExcerpt,reviewNote} from '../src/domain/assistantCanvas.ts'
import {compareCanvasFigures} from '../src/domain/agentCrewRun.ts'

test('a rewrite warns on exchanged amounts, changed counts and selected deadlines',()=>{
  const swapped=compareCanvasFigures('预算 500 元，实收 300 元','预算 300 元，实收 500 元')
  assert.deepEqual(swapped,{added:[],omitted:[],repeated:[],reordered:true})
  assert.deepEqual(compareCanvasFigures('甲 25% 乙 25%','甲 25%').repeated,['25%（2次变为1次）'])
  assert.deepEqual(compareCanvasFigures('甲 80元','甲 80元 乙 80元').repeated,['80元（1次变为2次）'])
  assert.deepEqual(compareCanvasFigures('甲 8万元','甲 8亿元').added,['8亿元'])
  assert.ok(compareCanvasFigures('截止时间 2026-12-16T12:30Z','截止时间 2026-12-17T12:30Z'))
  assert.equal(compareCanvasFigures('1. 合计 ３,２００ 元\n2. 增幅 4.5％','合计3200元，增幅4.5%'),undefined)
  assert.equal(compareCanvasFigures('原文','改写后'),undefined)
})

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

test('review excerpt never widens a stale selection or truncates text, including surrogate boundaries',()=>{
  const doc='私人🔑\n交付 42 件\n其他'
  const selection=renderedPassage(doc,'交付 42 件')
  assert.deepEqual(reviewExcerpt(doc,selection),selection)
  assert.equal(reviewExcerpt(doc.slice(1),selection),undefined)
  assert.equal(reviewExcerpt(doc,{start:2,end:3,text:doc.slice(2,3)}),undefined)
  assert.equal(reviewExcerpt(doc,{start:3,end:4,text:doc.slice(3,4)}),undefined)
  assert.equal(reviewExcerpt(doc)?.text,doc)
  assert.equal(reviewExcerpt('A'.repeat(8001)),undefined)
  assert.equal(reviewExcerpt('  '),undefined)
  assert.equal(reviewNote('A\r\n<img>\n# 标题',3),'第 3 版评审意见\n\n    A\n    <img>\n    # 标题')
})
