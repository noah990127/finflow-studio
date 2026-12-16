import type { Directory, Group, TaskScope } from './types'

export const statusLabels: Record<string, string> = {
  DRAFT: '草稿', PENDING_CONFIRMATION: '待确认', UNASSIGNED: '待分派',
  PENDING_CLAIM: '待认领', REJECTED_CLAIM: '拒绝认领', IN_PROGRESS: '进行中',
  BLOCKED: '已阻塞', EXTENSION_REQUESTED: '申请延期', SUBMITTED: '待验收',
  ACCEPTED: '已验收', RETURNED_FOR_REVISION: '已退回', CANCELLED: '已取消',
}
export const riskLabels: Record<string, string> = {
  TRANSFER: '申请转派', OWNER_INACTIVE: '负责人已停用', TEAM_INACTIVE: '验收或协作人已停用',
  BLOCKED: '阻塞', OVERDUE: '逾期', DUE: '临期', STALE: '长期未更新', DEPENDENCY: '依赖未完成',
  EXTENSION_REQUESTED: '申请延期', REJECTED_CLAIM: '拒绝认领',
}
export const filterLabels: Record<string, string> = {
  PRIORITY: '需要我处理', MY_APPROVAL: '等我审批', MY_REVIEW: '等我验收', NEEDS_HELP: '等我协调',
  MY_RESPONSE: '已收到协调意见', DELEGATED: '我交办的未结任务', DELEGATED_RISK: '我交办的风险任务', STAGE_REVIEW: '待我核验阶段', MY_NEXT: '可认领或推进',
  WAITING_REPLY: '已协调待反馈', REASSIGN: '待分派或交接',
  ALL: '全部任务', MINE: '与我相关', OPEN: '未完成', TODAY: '今日到期',
  ACCEPTED_TODAY: '今日验收通过', ACCEPTED_YESTERDAY: '昨日验收通过', ACCEPTED_THIS_WEEK: '本周验收通过',
  WEEK: '近 7 天更新', THIS_WEEK: '本周更新', DAILY: '今日更新', DECISION: '待跟进', RISK: '有风险', ...riskLabels, ...statusLabels,
}
export const roleLabels = { ADMIN: '组织管理员', LEADER: '企业负责人', MANAGER: '部门负责人', MEMBER: '成员' }

export function dateTime(value?: string) {
  if (!value) return '—'
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return '—'
  return date.toLocaleString('zh-CN', {
    year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hour12: false,
  })
}

export function scopeOf(group: Group): TaskScope {
  if (group.dimension === 'owner') return { owner: group.owner || '~' }
  if (group.dimension === 'unit') return { unitId: group.unitId || '~' }
  return { projectId: group.projectId || '~' }
}

export function namesOf(directory: Directory) {
  const people = new Map(directory.members.map(m => [m.username, m.displayName || m.username]))
  const units = new Map(directory.units.map(u => [u.id, u.name]))
  const projects = new Map(directory.projects.map(p => [p.id, p.name]))
  const person = (id: string) => id ? people.get(id) || id : '待分派'
  const unit = (id: string) => id ? units.get(id) || '其他部门' : directory.tenant.name
  const project = (id: string) => id ? projects.get(id) || '其他项目' : '未关联项目'
  const group = (g: Group) => g.dimension === 'owner' ? person(g.owner) : g.dimension === 'unit' ? unit(g.unitId) : project(g.projectId)
  return { person, unit, project, group }
}
