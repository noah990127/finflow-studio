import type { Task, TaskScope } from './types'

export const lanes = [
  { name: '筹备', statuses: ['DRAFT', 'PENDING_CONFIRMATION', 'UNASSIGNED'] },
  { name: '认领', statuses: ['PENDING_CLAIM', 'REJECTED_CLAIM'] },
  { name: '执行', statuses: ['IN_PROGRESS', 'BLOCKED', 'EXTENSION_REQUESTED', 'RETURNED_FOR_REVISION'] },
  { name: '验收', statuses: ['SUBMITTED'] },
  { name: '结束', statuses: ['ACCEPTED', 'CANCELLED'] },
]

export function board(tasks: Task[]) {
  const columns = lanes.map(l => ({ name: l.name, items: tasks.filter(t => l.statuses.includes(t.status)) }))
  const other = tasks.filter(t => !lanes.some(l => l.statuses.includes(t.status)))
  if (other.length) columns.push({ name: '其他', items: other })
  return columns
}

// The API is paginated; group only the displayed page, never claim these are totals.
export function timeline(tasks: Task[]) {
  const groups = new Map<string, Task[]>()
  const byDue = (t: Task) => t.dueAt ? Date.parse(t.dueAt) : Infinity
  for (const task of [...tasks].sort((a,b) => byDue(a) - byDue(b))) {
    const day = task.dueAt ? new Date(task.dueAt).toLocaleDateString('zh-CN', {year:'numeric', month:'long', day:'numeric'}) : '待定日期'
    if (!groups.has(day)) groups.set(day, [])
    groups.get(day)!.push(task)
  }
  return [...groups].map(([name, items]) => ({name, items}))
}

export function taskQuery(scope: TaskScope, mine: boolean) {
  const params: Record<string, string> = {}
  if (mine) params.mine = 'true'
  if (scope.unitId) params.unitId = scope.unitId
  if (scope.projectId) params.projectId = scope.projectId
  if (scope.owner) params.owner = scope.owner
  return params
}
