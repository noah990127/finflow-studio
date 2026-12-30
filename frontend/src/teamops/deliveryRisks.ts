import { dateTime } from './labels.ts'
import { taskLink } from './workReport.ts'
import { plainField } from './teamCanvas.ts'
import type { TaskIntent } from './workload'

export type Blocker = {
  id:string; title:string; owner:string; reviewer:string; status:string; version:number
  dueAt?:string; activeOwner:boolean; waiting:number; firstId:string; firstTitle:string; firstDue:string; reason:string
}
export type Blockers = {items:Blocker[];total:number}

// An intent can open an existing editor. The fresh task response must still
// authorize the action and match the task version. Never copy downstream data
// into an upstream task's shared activity.
export function coordination(row:Blocker, actor:string):{label:string;intent?:TaskIntent} {
  const {id, version, status, owner} = row
  if(status==='CANCELLED') return { label:'核对取消原因' }
  if(status==='SUBMITTED') return { label:row.reviewer===actor?'核对成果':'查看验收进展' }
  if(!row.activeOwner || !owner || status==='REJECTED_CLAIM') return { label:'核对分工' }
  if(status==='EXTENSION_REQUESTED') return { label:'核对延期' }
  if(owner===actor) return { label:'查看我的任务' }
  if(status==='BLOCKED') return { label:'回复求助', intent:{id,version,action:'GUIDANCE'} }
  return {label:'准备催办',intent:{id,version,action:'REMIND',dependency:true}}
}

export function contact(row:Blocker, person:(id:string)=>string) {
  if(row.status==='SUBMITTED') return '验收人 '+person(row.reviewer)
  if(row.status==='CANCELLED') return '需调整后续安排'
  return row.activeOwner ? '负责人 '+person(row.owner) : '待重新分派'
}

export function coordinationDraft(data:Blockers, page:number, time:string, person:(id:string)=>string,
                                  tenant:string, href:string) {
  if(!data.items.length) throw new Error('前置任务已更新，请刷新后再试。')
  const plain = (value:string) => plainField(value.replace(/[\p{Cc}\p{Cf}\p{Z}]+/gu,' ').trim())
  // A Markdown parser can re-parse an escaped image inside a link label.
  // Keep user text outside the link and use a constant, inert link label.
  const link = (title:string,id:string) => plain(title)+' · [核对原任务]('+
    taskLink(href,tenant,id).replaceAll('(','%28').replaceAll(')','%29')+')'
  const lines=['# 交付协调简报', '管理范围内截至 '+dateTime(time)+' 的前置风险 · 第 '+page+' 页，共 '+data.total+' 项',
    '仅统计已逾期或未来 14 天内到期的直接后续任务。每组只列最早的一项，不同组可能影响同一任务。']
  for(const row of data.items){
    lines.push('## '+plain(row.title), plain(row.reason)+'。'+plain(contact(row,person))+'，影响 '+row.waiting+' 项。',
      '前置任务　'+link(row.title,row.id)+' · 截止 '+dateTime(row.dueAt),
      '最早受影响　'+link(row.firstTitle,row.firstId)+' · 截止 '+dateTime(row.firstDue))
    const prompt = row.status==='CANCELLED' ? '确认替代交付和新的先后顺序。'
      : row.status==='SUBMITTED' ? '核对交付物与验收标准，确认能否验收。'
      : !row.activeOwner || row.status==='REJECTED_CLAIM' ? '确认新的责任人和可交付时间。'
      : row.status==='BLOCKED' ? '确认缺少的资源、协调人和解除时间。'
      : '核实预计可验收时间，决定是否调整后续交付日。'
    lines.push('建议下一步　'+prompt)
  }
  return lines.join('\n\n')+'\n'
}
