import { statusLabels } from './labels.ts'
import { decisionLabel } from './decisions.ts'
import { inboxKey, inboxStep, type Filter, type InboxItem, type InboxPage } from './personal.ts'
import type { WeTaskInboxPage } from './weTaskInbox'
import { workKey } from './weTaskWork.ts'

export type DayAction = 'open' | 'progress' | 'assist' | 'block' | 'submit'
export type WorkQueue = 'FOCUS' | Filter
export const workPageSize = 6

// These counts come from all memberships, never from the eight-row focus sample.
// Keep an active filter even when the last matching task has just moved on.
export function workQueues(counts: InboxPage['counts'] | undefined, current: WorkQueue) {
  const stages: Filter[] = ['CLAIM','IN_PROGRESS','BLOCKED','RETURNED_FOR_REVISION','SUBMITTED']
  if (!counts || (!counts.ALL && current==='FOCUS')) return []
  return (['ALL', ...stages.filter(key=>counts[key] || key===current)] as Filter[])
    .map(key=>({ key, count:counts[key] }))
}
export type DayKey = { key:string; version?:number }
export type DayRow = DayKey & {
  title:string; source:string; due?:string | null; why:string; overdue:boolean; rank:number
  group?:'review'|'work'|'active'
  action:string; claim?:boolean; revision?:boolean; shortcuts?:boolean; progress?:number; waiting?:boolean
}
export type DayChoice = DayKey & { action:DayAction }

export function teamKey(row: InboxItem) { return 'team:' + inboxKey(row) }

function nextStep(row:InboxItem, overdue:boolean): [number,string,string] {
  if (row.role === 'REVIEWER' || row.role === 'DEPUTY')
    return [1,row.status === 'SUBMITTED' ? '等你验收' : '阶段待核验','核对成果']
  if (row.role === 'CREATOR') return [7,'未发布草稿','核对分工']
  if (row.role === 'OWNER') {
    switch (row.delegation) {
      case 'REVIEW': return [0,'AI 成果待你确认','审核成果']
      case 'FAILED': case 'SUBMIT_FAILED': return [0,'AI 执行遇到问题','查看原因']
      case 'STALE': return [0,'委派要求已变化','核对委派']
    }
    if (row.signal === 'GUIDANCE') return [0,'收到协调回复','查看回复']
    if (row.signal === 'REMIND') return [0,'收到催办','查看催办']
    if (row.delegation === 'RUNNING') return [8,'AI 正在处理','查看进度']
  }
  if (!inboxStep(row)) return [9,'等待其他人处理','查看任务']
  if (row.status === 'RETURNED_FOR_REVISION') return [2,'已退回修改','看退回意见']
  if (row.status === 'BLOCKED') return [overdue ? 2:3,'遇到阻塞','核对卡点']
  if (row.status === 'PENDING_CLAIM') return [overdue ? 2:4,'等你认领','核对要求']
  return [overdue ? 2:5,row.role === 'COLLABORATOR' ? '需要协作' : '进行中','查看任务']
}

// A handoff stays visible to the person who submitted it until the reviewer
// accepts it. A reviewer on the same task has a different, actionable row.
export function workRow(item:InboxItem, now:number):DayRow {
  const overdue=item.role!=='CREATOR' && !!item.dueAt && Date.parse(item.dueAt)<now
  const [rank,why,action]=nextStep(item,overdue)
  const waiting=rank===9
  const working=item.role==='OWNER' && !item.delegation && !!item.version &&
    ['IN_PROGRESS','RETURNED_FOR_REVISION'].includes(item.status)
  return {key:teamKey(item),version:item.version,title:item.title,
    source:[item.tenantName,item.projectName || item.unitName].filter(Boolean).join(' · '),
    why:waiting ? statusLabels[item.status] || why : why,
    action:waiting && item.status==='SUBMITTED' ? '查看提交' : action,
    rank,overdue,waiting,
    group:rank===8?'active':(item.role==='DEPUTY' || item.role==='REVIEWER' || !!item.delegation || item.role==='CREATOR')?'review':'work',
    claim:item.role==='OWNER' && item.status==='PENDING_CLAIM' && rank!==0,
    revision:working && item.status==='RETURNED_FOR_REVISION',
    // Use the same delivery indicator as TeamWorkload. Acceptance is still pending.
    shortcuts:working,due:item.dueAt,progress:item.status==='SUBMITTED'?100:item.progress}
}

// An advisory shortlist from authorized snapshots, never a grant or an estimate of effort.
// Rows hold display text and opaque identities only. No prompts, notes, attachments or login data.
export function dayRows(page:InboxPage | undefined, remote:WeTaskInboxPage | undefined, now:number, withWaiting=false): DayRow[] {
  const rows:DayRow[] = []
  const late = (due?:string | null) => !!due && Date.parse(due)<now
  for (const item of page?.decisions?.items ?? []) {
    rows.push({key:'decision:'+inboxKey(item),title:item.question,source:item.tenantName,
      due:item.dueAt,overdue:late(item.dueAt),rank:0,why:decisionLabel(item),action:'查看决策'})
  }
  for (const item of page?.items ?? []) {
    const row = workRow(item,now)
    if (withWaiting || !row.waiting) rows.push(row)
  }
  if (remote?.enabled) for (const item of remote.items) {
    if (!remote.sources.some(s=>s.tenantId===item.tenantId && s.state==='READY')) continue
    const auto=item.automation?.state
    if (auto==='SUBMITTED') continue
    const running=auto && ['ROUTING','GATHERING','QUEUED','RUNNING','SUBMITTING'].includes(auto)
    const review=auto==='REVIEW', stopped=auto==='STOPPED' || auto==='MANUAL'
    const overdue=late(item.dueAt)
    rows.push({key:'wetask:'+workKey(item),title:item.title,version:item.version,
      source:['WeTask',item.tenantName,item.projectName || item.projectKey,item.externalId].filter(Boolean).join(' · '),
      due:item.dueAt,overdue,progress:item.progress ?? undefined,
      rank:review ? 0 : running ? 8 : overdue || stopped ? 2 : 5,
      group:running?'active':review?'review':'work',
      why:review ? 'AI 成果待你确认' : stopped ? '需要手动跟进' : running ? 'AI 正在处理' : item.status,
      action:review ? '审核成果' : running ? '查看进度' : '处理工单'})
  }
  return rankDay(rows,now)
}

export function rankDay(rows:DayRow[], now:number) {
  const deadline=(x:DayRow)=>x.due && Number.isFinite(Date.parse(x.due)) ? Date.parse(x.due) : Infinity
  // Keep decisions, active alerts and reviews first. A deadline before local
  // midnight beats a later claim, but never turns a reminder into a write.
  const end=new Date(now)
  end.setHours(24,0,0,0)
  const priority=(r:DayRow)=>r.rank>=4 && r.rank<=5 && deadline(r)<end.getTime() ? 3.5 : r.rank
  return rows.sort((a,b)=>priority(a)-priority(b) || deadline(a)-deadline(b))
}

export function currentChoice(rows:DayRow[], choice:DayChoice) {
  return rows.find(row=>row.key===choice.key && row.version===choice.version &&
    (choice.action==='open' || row.shortcuts && ['progress','block','assist','submit'].includes(choice.action)))
}
