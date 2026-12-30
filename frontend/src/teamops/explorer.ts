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

// Search terms and list statuses are not part of the assistant API. A scoped
// shortcut must neither suggest that they apply nor turn raw input into instructions.
export function closingCheck(scope: Record<string, string>, available: boolean) {
  const personal = scope.mine === 'true'
  const narrowed = Boolean(scope.projectId || scope.unitId || scope.owner)
  const target = personal ? '与我相关的任务' : '我可见的团队任务'
  const focus = personal
    ? '列出我今天完成的工作、还欠谁回复、需要谁帮忙、明早优先推进的三件事。'
    : '按负责人梳理今天的进展、卡点与前置依赖，列出最需我协调、拍板或验收的三件事，标明 AI 参与且仍待人核验的成果。'
  return {
    label: available ? (narrowed ? 'AI 查漏' : 'AI 收尾') : '生成日报',
    detail: available ? focus : '按今日更新生成可核对的日报草稿',
    question: available
      ? '请只读核对' + (narrowed ? '当前所选范围内' : '') + target + '。' + focus
        + '引用任务、负责人、期限和最近记录。区分已提交与已验收，资料缺失标为待核实。只输出草稿，不修改、不发消息。'
      : '生成日报',
  }
}

export function scopeSummary(scope: Record<string, string>, names: {
  unit: (id:string) => string; project: (id:string) => string; person: (id:string) => string
}) {
  const {unitId, projectId, owner, mine} = scope
  return [
    mine === 'true' && '与我相关',
    unitId && (unitId === '~' ? '组织直属' : names.unit(unitId)),
    projectId && (projectId === '~' ? '未关联项目' : names.project(projectId)),
    owner && (owner === '~' ? '待分派' : names.person(owner)),
  ].filter(Boolean).join(' · ')
}
