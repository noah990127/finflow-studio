import type { CalendarEvent } from './connectors'
import { decisionLabel, type DecisionSummary } from './decisions.ts'
import { dateTime, filterLabels } from './labels.ts'
import { remaining, states, type Objective } from './objectives.ts'
import type { Task } from './types'

type Focus = Pick<Task, 'id' | 'title' | 'priority' | 'owner' | 'status' | 'dueAt'> & { reason: string }
export type Changes = { items: { id: string; title: string; action: string; actor: string; at: string }[]; total: number }
export type Digest = {
  blockers?: import('./deliveryRisks').Blockers
  signals?: {id: string; title: string; owner: string; reason: string}[]; signalCount?: number; signalsTruncated?: boolean
  revision: number; lastReview?: string; since: number; changes: Changes; asOf: string
  queue: { total: number; assigned: number; risks: number; items: Focus[] }
  decisions: DecisionSummary[]; decisionCount: number
  objectives: { items: (Pick<Objective,'id'|'projectId'|'name'|'state'|'unit'|'baseline'|'target'|'gap'|'dueAt'> & { projectName: string })[]
    activeCount: number; metCount: number; behindCount: number; overdueCount: number
    unreportedCount: number
    unreported: (Pick<Objective,'id'|'projectId'|'name'|'reporter'|'canReport'|'dueAt'> & { projectName: string })[] }
}
type Imported = { title: string; status: string; meetingId: string; heldAt: string; assignedCount?: number }
export type MailCheck = { title:string; meetingId:string; version:number; heldAt:string;
  state:'REVIEW'|'UPDATED'|'FAILED'|'UNCERTAIN' }
// A failed or uncertain send needs verification before the next routine draft.
export function mailPriority(checks: MailCheck[] = []) {
  const rank = { UNCERTAIN: 0, FAILED: 1, UPDATED: 2, REVIEW: 3 }
  return [...checks].sort((a,b) => rank[a.state] - rank[b.state])
}

export function primaryQueue(counts?: Record<string,number>) {
  if (!counts || !counts.PRIORITY) return
  const n = counts.PRIORITY
  // A task can need several interventions. Use the server's distinct total.
  const types = ['NEEDS_HELP','MY_APPROVAL','MY_REVIEW','STAGE_REVIEW','REASSIGN']
    .filter(k => counts[k] > 0)
  const label = types.length === 1 && counts[types[0]] === n ? filterLabels[types[0]] : '需要我处理'
  const detail = types.map(k => filterLabels[k] + ' ' + counts[k]).join('、')
  return { label: label + ' ' + n, detail, filter:'PRIORITY' }
}

export type Agenda = {
  upcoming: CalendarEvent[]
  imports: Imported[]
  desktopDrafts?: Imported[]
  mailChecks?: MailCheck[]
}
export function hostedDrafts(agenda?:Agenda) {
  const rows=[...(agenda?.desktopDrafts ?? []),...(agenda?.imports ?? [])]
  return [...new Map(rows.filter(m=>m.status==='DRAFT').map(m=>[m.meetingId,m])).values()]
    .sort((a,b)=>Date.parse(b.heldAt)-Date.parse(a.heldAt))
}
export const mailLabel = {
  REVIEW:'可核对纪要邮件', UPDATED:'纪要已更正，核对新版', FAILED:'邮件发送失败', UNCERTAIN:'发送结果待核实，请勿重发'
} as const
export type TodayAction = {
  target: 'task' | 'decision' | 'project' | 'meeting' | 'brief' | 'agenda'
  id: string; label: string; title: string; detail: string
}

export function explain(t: Focus) {
  if (t.reason === 'MY_NEXT') return t.status === 'PENDING_CLAIM' ? '请认领' : t.status === 'RETURNED_FOR_REVISION' ? '按反馈修改' : '更新进展'
  if (t.reason === 'MY_RESPONSE') return '查看协调意见'
  if (t.reason === 'DELEGATED_RISK') return '跟进交办风险'
  return filterLabels[t.reason] || '查看任务'
}

function deadline(dueAt: string | undefined, now: number) {
  if (!dueAt || !Number.isFinite(Date.parse(dueAt))) return ''
  return (Date.parse(dueAt) < now ? '已逾期 · ' : '截止 ') + dateTime(dueAt)
}

// Use the server's reference time and the current project permissions. If two
// meetings overlap, prefer the next one starting soon over one already in progress.
export function meetingAction(upcoming: CalendarEvent[], managed: string[], now: number) {
  const live = upcoming.filter(event => Date.parse(event.endsAt) > now)
  const future = live.find(event => Date.parse(event.startsAt) >= now)
  const imminent = future && Date.parse(future.startsAt) <= now + 30 * 60_000
  const event = imminent ? future : live[0]
  if (!event) return
  const ongoing = Date.parse(event.startsAt) < now
  const brief = !!event.projectId && managed.includes(event.projectId)
  const action: TodayAction = {
    target: brief ? 'brief' : 'agenda', id: brief ? event.projectId : '',
    title: event.title, label: brief ? '会前简报' : '查看日程',
    detail: (ongoing ? '进行中 · ' : '开始 ') + dateTime(event.startsAt),
  }
  return { action, soon: imminent || ongoing, today: new Date(event.startsAt).toDateString() === new Date(now).toDateString() }
}

// Keep the authoritative order within each work queue. Show distinct actions
// across sources, and never repeat a task just because it also has a signal.
export function todayActions(digest: Digest, calendar: ReturnType<typeof meetingAction>,
                             draft: Agenda['imports'][number] | undefined, person: (id: string) => string, personal = false) {
  const now = Date.parse(digest.asOf)
  const candidates: TodayAction[] = []
  const decision = digest.decisions[0]
  if (decision) candidates.push({
    target: 'decision', id: decision.id, title: decision.question, label: decisionLabel(decision),
    detail: deadline(decision.dueAt, now),
  })
  const tasks = digest.queue.items
  const taskAction = (t: Focus): TodayAction => ({
    target: 'task', id: t.id, title: t.title, label: explain(t),
    detail: [person(t.owner), t.priority, deadline(t.dueAt, now)].filter(Boolean).join(' · '),
  })
  const intervention = tasks.find(t => ['NEEDS_HELP','MY_APPROVAL','MY_REVIEW','STAGE_REVIEW','REASSIGN'].includes(t.reason))
  if (intervention) candidates.push(taskAction(intervention))
  if (calendar?.soon) candidates.push(calendar.action)

  const own = tasks.find(t => t.reason === 'MY_NEXT' || t.reason === 'MY_RESPONSE')
  // Keep a member's own work visible even when decisions and meetings fill all three places.
  if (own && personal) candidates.unshift(taskAction(own))
  else if (own) candidates.push(taskAction(own))
  const risk = digest.objectives.items[0]
  if (risk) candidates.push({
    target: 'project', id: risk.projectId, title: risk.projectName + ' · ' + risk.name, label: states[risk.state],
    detail: remaining(risk) + ' · ' + deadline(risk.dueAt, now),
  })
  const signal = digest.signals?.find(s => !candidates.some(c => c.target === 'task' && c.id === s.id))
  if (signal) candidates.push({
    target: 'task', id: signal.id, label: '需协调', title: signal.title,
    detail: person(signal.owner) + ' · ' + signal.reason,
  })
  const follow = tasks.find(t => t.reason === 'DELEGATED_RISK' || t.reason === 'OVERDUE')
  if (follow && follow.id !== signal?.id) candidates.push(taskAction(follow))
  if (draft) candidates.push({
    target: 'meeting', id: draft.meetingId, title: draft.title, label: '待确认纪要', detail: dateTime(draft.heldAt),
  })
  const missing = digest.objectives.unreported?.find(g => g.canReport && Date.parse(g.dueAt) <= now && g.projectId !== risk?.projectId)
  if (missing) candidates.push({
    target: 'project', id: missing.projectId, title: missing.projectName + ' · ' + missing.name, label: '目标待补报',
    detail: '已到期，尚无实测值' + (missing.reporter ? ' · ' + person(missing.reporter) : ''),
  })
  if (calendar?.today && !calendar.soon) candidates.push(calendar.action)
  // When all choices are from one queue, prefer other actionable items to
  // waiting for someone else's reply.
  for (const task of tasks) {
    if (candidates.length >= 3) break
    if (!candidates.some(c => c.target === 'task' && c.id === task.id)) candidates.push(taskAction(task))
  }
  return candidates.slice(0, 3)
}

// Keep a member's work in the current view. For a single item the daily card
// already opens the task directly, so only add a shortcut for a longer queue.
export function memberQueue(counts?: Record<string,number>) {
  if (!counts) return
  if (counts.MY_RESPONSE > 1) return {
    filter:'MY_RESPONSE', label:'待我确认 ' + counts.MY_RESPONSE,
    detail:'查看收到协调意见、待我确认的阻塞任务',
  }
  if (counts.MY_NEXT > 1) return {
    filter:'MY_NEXT', label:'我能推进 ' + counts.MY_NEXT,
    detail:'查看我可以认领、继续执行或按反馈修改的任务',
  }
}

// A task already visible in the list has its own action. Keep other kinds
// of evidence (e.g. a meeting with the same ID) and off-page work reachable.
export function visibleFocus(items: TodayAction[], shown: Pick<Task,'id'>[] = [], expanded = false) {
  if (expanded) return items.slice(0, 1)
  const visible = new Set(shown.map(t => t.id))
  return items.filter(item => item.target !== 'task' || !visible.has(item.id))
}

export function todayQueues(counts: Record<string,number> | undefined, lead: boolean, immediate?: {label:string}) {
  if (!counts) return []
  // These are drill-downs, not disjoint groups. Never add overlapping totals.
  const filters = lead
    ? ['NEEDS_HELP','MY_APPROVAL','MY_REVIEW','STAGE_REVIEW','REASSIGN','OVERDUE','WAITING_REPLY','TODAY']
    : ['OVERDUE','PENDING_CLAIM','IN_PROGRESS','BLOCKED','SUBMITTED']
  return filters.filter(key => counts[key] > 0 && immediate?.label !== filterLabels[key] + ' ' + counts[key])
    .slice(0,4).map(filter => ({
      filter, count:counts[filter], label:filterLabels[filter],
      warn:['NEEDS_HELP','OVERDUE','BLOCKED'].includes(filter),
    }))
}

// Only omit a duplicate action if the deep link is actually visible. In the
// expanded briefing just the first card remains, so re-evaluate the target.
export function needsDraftLink(drafts: Agenda['imports'], cards: TodayAction[]) {
  return drafts.length > 1 || (drafts.length === 1 &&
    !cards.some(item => item.target === 'meeting' && item.id === drafts[0].meetingId))
}
