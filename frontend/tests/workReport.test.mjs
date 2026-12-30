import assert from 'node:assert/strict'
import test from 'node:test'
import { reportDocument, metrics, previewTotal, reportIntent, snapshot } from '../src/teamops/workReport.ts'
import { directQuestion, contextOf } from '../src/teamops/teamAgent.ts'
import { briefText } from '../src/teamops/brief.ts'
import { agentMarkdown } from '../src/teamops/agentText.ts'

const brief = {
  asOf:'2026-08-11T01:02:03Z', filter:'THIS_WEEK', answer:'简要回答',
  method:'状态按当前快照', sources:[{id:'task&1',title:'已经列出'}, {id:'t2',title:'其他工作'}],
  report: {
    heading:'周报草稿 · 本周更新（周一至今）', scope:'张三 · 我可见的团队任务',
    period:'2026-08-10 至 2026-08-11', zone:'Asia/Shanghai', through:'2026-08-18',
    highlight:'请先核对交付日期。', updated:17,added:4,progressed:10,submitted:1,accepted:1,returned:2,
    open:12,overdue:1,blocked:2,reviewing:3,sections:[{
      kind:'DUE',title:'近期交付安排',total:9,items:[{
        id:'task&1',title:'研发 <script>bad()</script>',owner:'张三',project:'数据迁移',status:'IN_PROGRESS',priority:'P1',
        progress:42,due:'2026-08-13 12:00',change:'2026-08-11 09:00',reason:'即将到期',note:'已核对\n两批数据',next:'安排复查',
      }]
    }],
  }
}
const href='https://example.org/studio/?access=bad#/team?tenant=other&secret=abc'
test('copy includes period, events, current states, next steps and permission-checked references',()=>{
  const output=briefText(brief,'x&y',href)
  for (const part of ['本周更新（周一至今）','2026-08-10 至 2026-08-11','更新进度 10 项','验收通过 1 项',
    '当前未结 12 项','被退回 2 项','截至 2026-08-18','列出 1 / 9 项','张三','进行中','42%',
    '已核对 两批数据','安排复查','其他工作','https://example.org/studio/#/team?tenant=x%26y&task=task%261'])
    assert.ok(output.includes(part),part)
  assert.doesNotMatch(output,/access=|secret=|tenant=other|已经列出/)
  assert.equal(output.match(/task=task%261/g)?.length,1)
})
test('download escapes task and tenant fields and includes no live content',()=>{
  const output=reportDocument(brief,'x&y',href,true)
  assert.match(output,/&lt;script&gt;bad\(\)&lt;\/script&gt;/)
  assert.match(output,/Content-Security-Policy/)
  assert.match(output,/default-src 'none'/)
  assert.match(output,/tenant=x%26y&amp;task=task%261/)
  assert.doesNotMatch(output,/<script|<img|<iframe|<form|<object|secret=|access=/)
  assert.throws(()=>reportDocument(brief,'t','javascript:alert(1)',true))
  assert.throws(()=>reportDocument({...brief,report:undefined},'t',href,true))
})
test('empty reports have zero totals and no fabricated tasks or links',()=>{
  const report={...brief.report,sections:[],open:0,overdue:0,blocked:0,reviewing:0,updated:0,added:0,progressed:0,submitted:0,accepted:0,returned:0}
  assert.ok(metrics(report).every(([,v])=>v===0))
  assert.match(snapshot(report),/当前未结 0 项/)
  assert.equal(previewTotal(1,1),'1 项')
  assert.equal(previewTotal(21,6),'列出 6 \/ 21 项')
  assert.doesNotMatch(reportDocument({...brief,report,sources:[]},'t',href),/task=|其他工作/)
})
test('simple drafting stays on real scoping, mixed goals and writes are not intercepted as reports',()=>{
  for (const q of ['生成周报','给我写一份工作周报','请帮我生成本周周报','整理今天的日报','这周进展']) {
    assert.ok(reportIntent(q),q)
    assert.ok(directQuestion(q),q)
  }
  for (const q of ['给我写一份周报并发送给领导','安排张工准备周报','查 WeTask 和邮件汇总周报','先看上周的周报','不要生成周报','评价一下周报质量'])
    assert.equal(reportIntent(q),false,q)
})
test('rich agent output supports reports and code, never generates clickable unverified links or images',()=>{
  const source=['## 建议','**先核对**', '', '|项目|进度|','|---|---|','|账单|80%|','','- 跟进','',
    '[跳转](https://example.org/secret)','![隐私](https://example.org/pixel)',
    '<img src=x onerror="alert(1)">','','~~~','<script>bad()</script>','~~~'].join('\n')
  const output=agentMarkdown(source)
  assert.match(output,/<h2>建议<\/h2>/)
  assert.match(output,/<strong>先核对<\/strong>/)
  assert.match(output,/<table>/)
  assert.match(output,/<li>跟进<\/li>/)
  assert.match(output,/<pre><code>/)
  assert.doesNotMatch(output,/<img|<a\b|<script|href=|https:\/\/example\.org/)
  assert.deepEqual(contextOf([{question:'查看进度',type:'answer',text:'完成一项',evidence:[{reportFilter:'WEEK',summary:'原始记录'}]}]),
    [{question:'查看进度',answer:'完成一项'}])
})

test('editable report snapshot preserves the visible scope, all sections and links without carrying active markup',async()=>{
  const {marked}=await import('marked')
  const source=structuredClone(brief)
  source.report.sections[0].items[0].note='[伪造链接](https://outside.invalid) ![图](file:///x) <img src=x> x@outside.invalid'
  const editable=reportDocument(source,'x&y',href,'canvas')
  assert.ok(editable.startsWith('# 周报草稿'))
  for (const value of ['张三','本周更新','交付安排','2026-08-10 至 2026-08-11',
    '核对原任务','任务','其他工作','状态按当前快照','更新进度 10 项','本期变化','列出 1 / 9 项','42%']) assert.ok(editable.includes(value),value)
  const rendered=marked(editable)
  assert.match(rendered,/<h2>本期变化<\/h2>/)
  assert.match(rendered,/href="https:\/\/example\.org\/studio\/#\/team\?tenant=x%26y&(?:amp;)?task=task%261"/)
  assert.equal(rendered.match(/<a href=/g)?.length,2)
  assert.doesNotMatch(rendered,/<script|<img|<iframe|access=|secret=|tenant=other/)
  assert.equal(source.report.sections[0].items[0].title,'研发 <script>bad()</script>')
})
