import type { CalendarEvent } from './connectors'
import { decisionLabel, type DecisionSummary } from './decisions.ts'
import { dateTime, filterLabels } from './labels.ts'
import { remaining, states, type Objective } from './objectives.ts'
import type { Task } from './types'

type Focus = Pick<Task, 'id' | 'title' | 'priority' | 'owner' | 'status' | 'dueAt'> & { reason: string }
export type Changes = { items: { id: string; title: string; action: string; actor: string; at: string }[]; total: number }
export type Digest = {
  signals?: {id: string; title: string; owner: string; reason: string}[]; signalCount?: number; signalsTruncated?: boolean
  revision: number; lastReview?: string; since: number; changes: Changes; asOf: string
  queue: { total: number; assigned: number; risks: number; items: Focus[] }
  decisions: DecisionSummary[]; decisionCount: number
  objectives: { items: (Pick<Objective,'id'|'projectId'|'name'|'state'|'unit'|'baseline'|'target'|'gap'|'dueAt'> & { projectName: string })[]
    activeCount: number; metCount: number; behindCount: number; overdueCount: number
    unreportedCount: number
    unreported: (Pick<Objective,'id'|'projectId'|'name'|'reporter'|'canReport'|'dueAt'> & { projectName: string })[] }
}
export type Agenda = {
  upcoming: CalendarEvent[]
  imports: { title: string; status: string; meetingId: string; heldAt: string }[]
}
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
