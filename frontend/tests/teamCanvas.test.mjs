import assert from 'node:assert/strict'
import test from 'node:test'
import { marked } from 'marked'
import { answerDraft,editableAnswer } from '../src/teamops/teamCanvas.ts'
import { editedBody,selectPassage } from '../src/domain/assistantCanvas.ts'

const reply={type:'answer',question:'私密问题',text:'## 项目进展\n\n**已交付** 3 项\n\n- 下一步\n- 待复核\n\n|负责人|数量|\n|---|---|\n|王工|3|',
  evidence:[{label:'凭据',summary:'私人资料',sources:[]}]}

test('editable copies include formatted answer body, never private questions, evidence or extra envelope fields',()=>{
  const draft=answerDraft({...reply,token:'私人令牌',continuation:'refs-00000000-0000-0000-0000-000000000001'})
  assert.match(draft,/^# 工作助手草稿/)
  assert.doesNotMatch(draft,/私密问题|凭据|私人资料|私人令牌|refs-000/)
  const html=marked(draft)
  for(const fragment of ['<h3>项目进展</h3>','<strong>已交付</strong> 3 项','<li>待复核</li>','<table>','<td>王工</td>'])
    assert.ok(html.includes(fragment),html)
  assert.ok(editableAnswer({...reply,type:'draft'}))
})
test('pending approvals, follow-up questions and interrupted goals cannot be promoted as completed output',()=>{
  for (const extra of [{type:'ask'},{type:'partial'},{external:[{id:'x'}]},
    {proposals:[{taskId:'y'}]},{text:' '}]) {
    assert.equal(editableAnswer({...reply,...extra}),false)
    assert.throws(()=>answerDraft({...reply,...extra}))
  }
})
test('answer draft keeps raw and hidden URLs, HTML, diagrams and images inert when rendered in a Markdown editor',()=>{
  const text=['[正文](https://hidden.invalid) ![插图](https://hidden-image.invalid) <img src=x>',
    'www.public.invalid https://outside.invalid f@local.invalid <a href="/test">测试</a>',
    '```mermaid','graph TD','```','<script>alert(1)</script>'].join('\n')
  const draft=answerDraft({...reply,text})
  assert.doesNotMatch(draft,/hidden\.invalid|hidden-image\.invalid|```mermaid/)
  const html=marked(draft)
  assert.match(html,/正文/)
  assert.match(html,/graph TD/)
  assert.doesNotMatch(html,/<a\b|<img|<script|<iframe|<object/)
})
test('applying a selection edits only the intended occurrence and rejects suggestions for stale drafts',()=>{
  const draft=answerDraft({...reply,text:'请核对\n\n请核对'})
  const start=draft.lastIndexOf('请核对')
  const edit={selection:selectPassage(draft,start,start+3),original:draft,text:'周四复核'}
  assert.equal(editedBody(draft,edit),draft.slice(0,start)+'周四复核'+draft.slice(start+3))
  assert.throws(()=>editedBody(draft+'改过',edit))
})
