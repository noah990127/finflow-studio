import type { Directory, Task, TaskScope } from './types'
import { indexUnits } from './directory.ts'

export interface Counts {
  open: number; overdue: number; blocked: number; due: number; submitted: number
  stale: number; unassigned: number; ai: number; aiReview: number; risk: number; feedback: number
}
export interface MemberLoad extends Counts {
  username: string; displayName: string; unavailable: boolean; inactive: boolean; lastProgressAt?: string
}
export interface AgentLoad extends Counts { username: string; name: string; lastProgressAt?: string }
export interface Workload { asOf: string; dueDays: number; summary: Counts; members: MemberLoad[]; agents: AgentLoad[] }
export interface LoadTasks { items: Task[]; total: number; asOf: string; participants?: Record<string,string> }
export const categories = {
  OPEN: '在手任务', RISK: '有风险', OVERDUE: '已逾期', BLOCKED: '已阻塞', NEEDS_HELP: '等我协调',
  DUE: '即将到期', STALE: '长期未更新', SUBMITTED: '待验收', UNASSIGNED: '待分派', AI: 'AI 参与', AI_REVIEW: 'AI 参与待验收',
}
export type Filter = keyof typeof categories
export const ordering = { focus: '需关注优先', most: '在手从多到少', less: '可接手参考', ai: 'AI 参与' }
export type Order = keyof typeof ordering
export type LoadIntent = TaskScope & { order: Order; filter?: Filter; search?: string }
export type TaskIntent = { id: string; version: number; dependency?: boolean; action: 'GUIDANCE' | 'ASSIGN' | 'BLOCK' | 'REMIND' }
export type Person = MemberLoad | AgentLoad

export const keyOf = (p: Person) => JSON.stringify([p.username, 'name' in p ? p.name : null])
export const pendingWork = (p: Counts) => Math.max(0, p.open - p.submitted)
export function compareFocus(a: Person, b: Person) {
  return b.feedback - a.feedback || b.overdue - a.overdue || b.blocked - a.blocked || b.stale - a.stale ||
    b.risk - a.risk || b.due - a.due || b.open - a.open || keyOf(a).localeCompare(keyOf(b), 'zh-CN')
}

// A smaller count is a starting point for a conversation, never a declaration of capacity.
export function peopleFor(data: Workload, order: Order, query: string, directory: Directory): Person[] {
  const words = query.trim().toLowerCase().split(/\s+/).filter(Boolean)
  const people = new Map(directory.members.map(m => [m.username, m]))
  const rows: Person[] = order === 'ai' ? data.agents : data.members
  return rows.filter(row => {
    if (order === 'less' && ('name' in row || row.unavailable || row.inactive)) return false
    if (!words.length) return true
    const p = people.get(row.username)
    const haystack = ['name' in row ? row.name : row.displayName, row.username, p?.displayName,
      p?.position, ...(p?.skills || [])].join(' ').toLowerCase()
    return words.every(word => haystack.includes(word))
  }).sort((a, b) => {
    if (order === 'less') return pendingWork(a) - pendingWork(b) || a.risk - b.risk ||
      a.open - b.open || a.username.localeCompare(b.username)
    if (order === 'most') return b.open - a.open || compareFocus(a,b)
    return compareFocus(a,b)
  })
}

// Pre-fill the owner only in an eligible scope. Never guess between multiple projects.
export function assignmentFor(person: Person, directory: Directory, scope: TaskScope): TaskScope | undefined {
  if ('name' in person || person.inactive || person.unavailable) return
  const owner = person.username
  const member = directory.members.find(m => m.username === owner && m.enabled && m.accountEnabled !== false)
  if (!member) return
  const projects = directory.projects.filter(p => directory.managedProjects.includes(p.id)
    && (p.owner === owner || p.memberIds.includes(owner)) && !['COMPLETED', 'ARCHIVED', 'CANCELLED'].includes(p.status))
  if (scope.projectId) {
    const project = projects.find(p => p.id === scope.projectId)
    if (project) return { owner, projectId: project.id, unitId: project.unitId }
    return
  }
  const units = indexUnits(directory.units, [member])
  const unitId = [scope.unitId ?? member.unitId, ...(!scope.unitId ? [member.unitId,...member.teamIds,''] : [])]
    .find(id => directory.managedUnits.includes(id) && units.roster.get(id)?.has(owner))
  if (unitId !== undefined) return { owner, unitId }
  if (!scope.unitId && projects.length === 1) return { owner, unitId: projects[0]!.unitId, projectId: projects[0]!.id }
}

export function followActions(task: Task, actor: string): TaskIntent['action'][] {
  const result: TaskIntent['action'][] = []
  const can = (action: string) => task.actions.includes(action)
  if (can('GUIDANCE')) result.push('GUIDANCE')
  if (can('BLOCK') && task.owner === actor) result.push('BLOCK')
  if (can('REMIND') && task.owner && task.owner !== actor && !task.risks.includes('OWNER_INACTIVE')
    && task.status !== 'SUBMITTED') result.push('REMIND')
  if (can('ASSIGN')) result.push('ASSIGN')
  return result
}

// Delegation identifies a contribution, never the submitter or who may sign off.
export function reviewLabel(task: Pick<Task,'status'|'actions'|'reviewer'|'delegatedReview'>, person:(id:string)=>string) {
  if (task.status !== 'SUBMITTED') return ''
  if (task.actions.includes('ACCEPT')) return task.delegatedReview ? '可由我代验收' : '待我验收'
  return task.reviewer ? '待 ' + person(task.reviewer) + ' 验收' : '待确认验收人'
}

export function reminderText(task: Task) {
  if (task.status === 'PENDING_CLAIM') return '请确认是否可以按期承接，如需调整请说明原因。'
  if (task.status === 'BLOCKED') return '请补充当前卡点、已经尝试的办法和需要协调的资源。'
  if (task.risks.includes('OVERDUE')) return '任务已逾期，请反馈延期原因、下一步安排和预计完成时间。'
  return '请更新已完成的工作、下一步安排和预计完成时间。如有困难，请及时反馈。'
}

// Handle read-only comparisons. Mixed goals and explicit actions still go through the Agent's approval path.
export function loadIntent(raw: string, directory: Directory, scope: Record<string,string> = {}): LoadIntent | undefined {
  const q = raw.replace(/\s/g, '')
  if (!q || q.length > 110 || /不要|不用|别再|并且|然后|顺便|再帮|周报|日报|邮件|纪要|发给|催办|指派|分配给|交给|创建|新建|改派|派给|请提醒|通知/.test(q)) return
  // A request to sign off is never consumed by this read-only shortcut.
  const aiReview = /AI/i.test(q) && /待验收|还没验收|需要验收/.test(q)
  if (/AI/i.test(q) && /待我|需要我|归我|未提交|草稿|私有|个人|方法|模板|通过|退回|帮我验收|一键|批量|代我|批准|拒绝|驳回|确认提交/.test(q)) return
  if (!aiReview && !/工作量|工作负荷|任务负[荷载]|人力分布|成员负载|团队分工|每个?人.{0,8}(?:多少|几个|有几|在做|忙什么|手头)|谁.{0,6}(?:忙|闲|有空|余力|有时间|接手|接活|任务多|任务少|任务最多|任务最少|需要支援|需要协调)|忙闲|AI成员.{0,6}(?:工作|任务|在做)/i.test(q)) return
  if (scope.owner === '~' || scope.unitId === '~' || scope.projectId === '~') return
  const namedProjects = directory.projects.filter(p => p.name && q.includes(p.name))
  const namedUnits = directory.units.filter(u => u.name && q.includes(u.name))
  if (namedProjects.length > 1 || !namedProjects.length && namedUnits.length > 1) return
  const projectId = namedProjects[0]?.id || scope.projectId
  const unitId = projectId ? undefined : namedUnits[0]?.id || scope.unitId
  if (projectId && !directory.managedProjects.includes(projectId) || unitId && !directory.managedUnits.includes(unitId)) return
  if (!projectId && !unitId && /项目|部门/.test(q) && !/所有项目|全部项目|各项目|各部门|所有部门/.test(q)) return
  const matches = directory.members.filter(m => m.displayName?.length >= 2 && q.includes(m.displayName))
  const order = aiReview || /AI成员|AI参与/i.test(q) ? 'ai' : /闲|有空|余力|有时间|接手|接活|少/.test(q) ? 'less'
    : /忙|多少|几|多/.test(q) ? 'most' : 'focus'
  const filter = aiReview ? 'AI_REVIEW' : /求助|协调|支援/.test(q) ? 'NEEDS_HELP' : /阻塞|卡住/.test(q) ? 'BLOCKED'
    : /逾期/.test(q) ? 'OVERDUE' : /风险/.test(q) ? 'RISK' : order === 'ai' ? 'AI' : undefined
  // The manager's AI queue is an aggregate. Never return the entire queue for a request scoped to one owner.
  if (order === 'ai' && (scope.owner || matches.length || (filter !== 'AI' && filter !== 'AI_REVIEW'))) return
  return { order, filter, projectId, unitId, owner: matches.length === 1 ? matches[0]!.username : scope.owner,
    search: matches.length > 1 && matches.every(m => m.displayName === matches[0]!.displayName) ? matches[0]!.displayName : '' }
}
