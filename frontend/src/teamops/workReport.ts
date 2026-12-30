import { statusLabels } from './labels.ts'
import { plainField } from './teamCanvas.ts'
import type { Brief } from './types'

export type ReportRow = {
  id:string; title:string; owner:string; project:string; status:string; priority:string
  progress:number; due:string; change:string; note:string; next:string; reason:string
}
export type WorkReport = {
  heading:string; scope:string; period:string; zone:string; through:string; highlight:string
  updated:number; added:number; progressed:number; submitted:number; accepted:number; returned:number
  open:number; overdue:number; blocked:number; reviewing:number
  sections:{ kind:'DONE'|'HELP'|'REVIEW'|'DUE'|'ADVANCED'; title:string; total:number; items:ReportRow[] }[]
}

// A simple request uses the verified workbench projection even with a configured model.
// Mixed goals (including sending, sources, recipients, and assignment) stay with the agent.
export function reportIntent(text:string) {
  const q = text.normalize('NFKC').replace(/\s+/g,'')
  return /^(?:请|麻烦)?(?:帮我|给我|为我)?(?:生成|写|做|准备|起草|查看|整理|汇总|来|出|看|看看)?(?:一份|一篇|一个|下|一下)?(?:今天|今日|这周|本周|最近七天|近七天)?(?:的)?(?:工作|工作进展|工作总结|项目|任务)?(?:周报|日报)[?。!]*$/.test(q)
    || /^(?:查看|生成|总结|汇总|看看)?(?:本周|这周|近七天|最近七天)(?:的)?(?:工作)?进展[?。!]*$/.test(q)
}
export function metrics(report:WorkReport) {
  return [['有更新',report.updated],['新发布',report.added],['更新进度',report.progressed],
    ['已提交',report.submitted],['验收通过',report.accepted],['被退回',report.returned]] as const
}
export function snapshot(report:WorkReport) {
  return '当前未结 ' + report.open + ' 项，其中待验收 ' + report.reviewing + ' 项、阻塞 ' + report.blocked
    + ' 项、逾期 ' + report.overdue + ' 项。状态可能重叠。'
}
export function sectionTitle(section:WorkReport['sections'][number], report:WorkReport) {
  return section.title + (section.kind === 'DUE' ? ' · 截至 ' + report.through : '')
}
export function previewTotal(total:number, length:number) {
  return total > length ? '列出 ' + length + ' / ' + total + ' 项' : total + ' 项'
}
export function rowMeta(row:ReportRow) {
  return [row.project, row.owner, row.priority, statusLabels[row.status] || row.status, row.progress+'%',
    row.due ? '截止 ' + row.due : '', '更新 ' + row.change].filter(Boolean).join(' · ')
}
function clean(value:string) { return value.replace(/[\p{Cc}\p{Cf}\p{Z}]+/gu,' ').trim() }
export function taskLink(href:string, tenant:string,id:string) {
  const base = new URL(href)
  if (!['https:','http:'].includes(base.protocol)) throw new Error('请在工作台中导出简报。')
  return base.origin + base.pathname + '#/team?' + new URLSearchParams({tenant, task:id})
}
function escape(value:string) {
  return value.replaceAll('&','&amp;').replaceAll('<','&lt;').replaceAll('>','&gt;').replaceAll('"','&quot;').replaceAll("'",'&#39;')
}

// One projection for copy, private editing and print. The task content is always plain text.
// Only the current Studio origin and its permission-checked task routes become hyperlinks.
export function reportDocument(brief:Brief, tenant:string, href:string, html:boolean|'canvas'=false) {
  const report=brief.report
  if (!report) throw new Error('请重新生成简报。')
  const text:string[]=[]
  const body:string[]=[]
  function line(tag:'h1'|'h2'|'h3'|'p'|'small'|'strong',value:string) {
    if(html==='canvas'){
      const field=plainField(clean(value))
      const heading={ h1:'# ', h2:'## ', h3:'### ', p:'', small:'', strong:'' }[tag]
      if(tag==='h1') text.unshift(heading+field)
      else text.push(heading+field)
      return
    }
    text.push((tag === 'h2' ? '\n' : '')+clean(value))
    body.push('<'+tag+'>'+escape(clean(value))+'</'+tag+'>')
  }
  function source(id:string,title:string) {
    const url=taskLink(href,tenant,id)
    if(html==='canvas'){
      const encoded=url.replaceAll('(','%28').replaceAll(')','%29')
      const label=title==='核对原任务' ? '' : plainField(clean(title))+' · '
      text.push(label+'[核对原任务]('+encoded+')')
      return
    }
    text.push(clean(title)+' · '+url)
    body.push('<a href="'+escape(url)+'" rel="noopener noreferrer">'+escape(clean(title))+'</a>')
  }
  line('small',report.scope)
  line('h1',report.heading)
  line('p',report.period+' · '+report.zone)
  line('strong',report.highlight)
  line('h2','本期变化')
  line('p',metrics(report).map(([key,value])=>key+' '+value+' 项').join(' · '))
  line('p',snapshot(report))
  const cited=new Set<string>()
  for (const section of report.sections) {
    line('h2',sectionTitle(section,report)+' · '+previewTotal(section.total,section.items.length))
    for (const [i,row] of section.items.entries()) {
      cited.add(row.id)
      body.push('<section>')
      line('h3',(i+1)+'. '+row.title+(row.reason?'（'+row.reason+'）':''))
      line('p',rowMeta(row))
      if (row.note) line('p',row.note)
      if (row.next) line('p','下一步　'+row.next)
      source(row.id,'核对原任务')
      body.push('</section>')
    }
  }
  const additional=brief.sources.filter(t=>!cited.has(t.id))
  if (additional.length) {
    line('h2','其他本期更新引用')
    additional.forEach(t=>source(t.id,t.title))
  }
  line('h2','统计说明')
  line('p',brief.method)
  line('small','统计时间 '+brief.asOf+' · 仅供授权范围内核对')
  if (html==='canvas') return text.join('\n\n')+'\n'
  if (!html) return text.join('\n')
  return '<!doctype html><html lang="zh-CN"><head><meta charset="utf-8">'
    + '<meta http-equiv="Content-Security-Policy" content="default-src \'none\'; style-src \'unsafe-inline\'; base-uri \'none\'; form-action \'none\'">'
    + '<meta name="viewport" content="width=device-width,initial-scale=1"><meta name="referrer" content="no-referrer">'
    + '<title>'+escape(report.heading)+'</title><style>'
    + 'body{max-width:780px;margin:4% auto;padding:0 5%;font:15px/1.65 system-ui,sans-serif;color:#29415d;overflow-wrap:anywhere}'
    + 'h1,h2,h3{color:#182e4c;break-after:avoid;line-height:1.4}h1{font-size:26px}h2{margin-top:1.6em;padding-bottom:.45em;font-size:19px;border-bottom:1px solid #d7e2ee}'
    + 'h3{font-size:16px;margin:14px 0 4px}p{margin:4px 0}a{display:block;color:#145baa}strong{display:block;padding:.5em 1em;margin-top:1em;border-left:4px solid #2361bd;background:#eef5fd}'
    + 'section{break-inside:avoid;padding-bottom:10px}small{color:#576d87}@media print{body{font-size:11pt;margin:0;padding:0}@page{size:A4;margin:18mm}}'
    + '</style></head><body>'+body.join('')+'</body></html>'
}

export function downloadReport(brief:Brief,tenant:string) {
  const content=reportDocument(brief,tenant,location.href,true)
  const temporary=URL.createObjectURL(new Blob([content],{type:'text/html;charset=utf-8'}))
  const anchor=document.createElement('a')
  anchor.href=temporary
  anchor.download=(brief.filter==='DAILY'?'日报':'周报')+'-'+brief.report!.period.slice(-10)+'.html'
  anchor.click()
  setTimeout(()=>URL.revokeObjectURL(temporary),30000)
}
