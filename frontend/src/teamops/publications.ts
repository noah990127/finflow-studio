import { decisionStatus } from './decisions.ts'
import { statusLabels } from './labels.ts'

export const sections = { TASK: '任务', MEETING: '会议纪要', DECISION: '决策', OBJECTIVE: '项目目标' }
export const folders = { SEARCH: '汇总与搜索', REVIEW: '我审核的', RECEIVED: '收件箱', SENT: '我提交的' }
export const states = { PENDING: '待审核', PUBLISHED: '已发布', REJECTED: '已退回', WITHDRAWN: '已撤回' }
export const actions = { PUBLISH: '核准并发布', REJECT: '退回', WITHDRAW: '撤回', READ: '标为已读' }
export type Folder = keyof typeof folders
export type Kind = keyof typeof sections
export type Action = keyof typeof actions
export type Person = { username: string; displayName: string }
export type Key = { id: string; kind: Kind; version: number; updatedAt: string }
export type Fact = { key: Key; unitId: string; projectId: string; title: string; detail: string; status: string; dueAt?: string }
export type Metrics = { tasks: number; accepted: number; overdue: number; acceptedByDay: Record<string, number> }
export type Box = { kind: Kind; total: number; items: Fact[] }
export type Result = { actor: string; start?: string; asOf: string; zone: string; metrics: Metrics; sections: Box[] }
export type Counts = { unread: number; pending: number }
export type Entry = { id: string; status: keyof typeof states; createdAt: string; updatedAt: string; unread: boolean }
export type Page = { total: number; items: Entry[] }
export type Report = Omit<Entry, 'unread'> & {
  facts: Fact[]; metrics: Metrics; author: string; reviewer: string; readers: string[]; actions: Action[]
}

export function factId(fact: Fact) {
  return fact.key.kind + '/' + fact.key.id
}

export function factLink(tenant: string, fact: Fact) {
  const { id, kind } = fact.key
  const key = { TASK: 'task', MEETING: 'meeting', DECISION: 'decision', OBJECTIVE: 'objectiveProject' }[kind]
  return '#/team?' + new URLSearchParams({ tenant, [key]: kind === 'OBJECTIVE' ? fact.projectId : id })
}

export function factState(fact: Fact) {
  switch (fact.key.kind) {
    case 'TASK': return statusLabels[fact.status]
    case 'DECISION': return decisionStatus[fact.status as keyof typeof decisionStatus]
    case 'MEETING': return '已确认'
    case 'OBJECTIVE': return fact.status === 'ACCEPTED_TASKS' ? '按验收统计' : '手工指标'
  }
}

export function summary(metrics: Metrics) {
  const { tasks, accepted, overdue } = metrics
  if (!tasks) return ''
  const ratio = (n: number) => (100 * n / tasks).toFixed(1).replace(/\.0$/, '') + '%'
  return '正式任务 ' + tasks + ' 项，已验收 ' + accepted + ' 项（' + ratio(accepted) + '），当前逾期 ' + overdue + ' 项（' + ratio(overdue) + '）'
}

export function personLabel(person: Person) {
  return person.displayName && person.displayName !== person.username
    ? person.displayName + ' · ' + person.username : person.username
}
