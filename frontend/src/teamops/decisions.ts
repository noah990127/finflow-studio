import { toInstant } from './formSupport.ts'
import type { Directory, Task } from './types'

export const decisionFilters = { TODO: '待我处理', MINE: '我负责的', HISTORY: '已结束', ALL: '全部' }
export const decisionStatus = {
  PENDING: '待决策', NEEDS_INFO: '待补充', DECIDED: '待执行', IN_REVIEW: '待复核', CLOSED: '已结束', CANCELLED: '已撤销',
}
export const decisionActions = {
  DECIDE: '作出决策', REQUEST_INFO: '要求补充', SUPPLEMENT: '补充材料', REPORT: '反馈结果',
  CLOSE: '复核通过', RETURN: '退回修改', HANDOVER: '交接', CANCEL: '撤销决策',
}

export type DecisionFilter = keyof typeof decisionFilters
export type DecisionAction = keyof typeof decisionActions
type Status = keyof typeof decisionStatus
type Person = { username: string; displayName: string }
export type DecisionCandidates = { canCreate: boolean; deciders: Person[]; requesters: Person[] }
export type DecisionDraft = {
  taskId: string; decider: string; question: string; options: { title: string; impact: string }[]
  recommendation: string; dueAt: string
}
export type Decision = DecisionDraft & {
  id: string; taskTitle: string; taskStatus: string; unitId: string; projectId: string; requester: string
  status: Status; choice: number | null; reason: string; result: string; version: number
  createdAt: string; updatedAt: string; actions: string[]; needsHandover: boolean
}
export type DecisionEntry = {
  version: number; actor: string; action: DecisionAction | 'CREATE'; note: string; choice: number | null
  requester: string; decider: string; status: Status; createdAt: string
}
export type DecisionDetail = { decision: Decision; history: DecisionEntry[] }
export type DecisionPage = { items: Decision[]; total: number; counts: Record<DecisionFilter, number> }

export type DecisionSummary = Pick<Decision, 'id' | 'question' | 'dueAt' | 'status' | 'taskStatus' | 'needsHandover'>
export function decisionLabel(item: Pick<Decision, 'status' | 'taskStatus' | 'needsHandover'>) {
  if (item.status === 'CLOSED' || item.status === 'CANCELLED') return decisionStatus[item.status]
  if (item.taskStatus === 'CANCELLED') return '待撤销'
  return item.needsHandover ? '待交接' : decisionStatus[item.status]
}

export function availableActions(item: Decision) {
  return (Object.keys(decisionActions) as DecisionAction[]).filter(action => item.actions.includes(action))
}

export function decisionPeople(people: Person[], exclude: string) {
  return people.filter(p => p.username !== exclude).map(p => ({
    value: p.username, label: p.displayName && p.displayName !== p.username ? p.displayName + ' · ' + p.username : p.username,
  }))
}

export function eligibleTask(task: Task, directory: Directory, actor: string) {
  const managed = task.projectId ? directory.managedProjects.includes(task.projectId) : directory.managedUnits.includes(task.unitId)
  return !!task.owner && (actor === task.owner || managed)
    && ['PENDING_CLAIM', 'IN_PROGRESS', 'BLOCKED', 'RETURNED_FOR_REVISION', 'EXTENSION_REQUESTED', 'SUBMITTED'].includes(task.status)
}

function required(raw: string, label: string, max: number) {
  const value = raw.trim()
  if (!value || value.length > max || value.includes('\0')) throw new Error('请填写' + label + '，最多 ' + max + ' 字。')
  return value
}

export function decisionCommand(draft: DecisionDraft, candidates: DecisionCandidates, actor: string) {
  if (!draft.taskId || !candidates.canCreate) throw new Error('请先选择可发起决策的任务。')
  if (draft.decider === actor || !candidates.deciders.some(p => p.username === draft.decider)) {
    throw new Error('请选择有权处理这项任务的决策者。')
  }
  const question = required(draft.question, '决策问题', 500)
  if (draft.options.length < 2 || draft.options.length > 6) throw new Error('请提供 2 至 6 个方案。')
  const options = draft.options.map((item, i) => ({
    title: required(item.title, '方案 ' + (i + 1), 120),
    impact: required(item.impact, '方案 ' + (i + 1) + ' 的影响', 1000),
  }))
  if (new Set(options.map(item => item.title.toLowerCase())).size !== options.length) throw new Error('请勿重复填写相同方案。')
  const recommendation = required(draft.recommendation, '建议', 1000)
  const dueAt = toInstant(draft.dueAt)
  if (!dueAt || !(Date.parse(dueAt) > Date.now())) throw new Error('请选择未来的决策期限。')
  return { taskId: draft.taskId, decider: draft.decider, question, options, recommendation, dueAt, confirmed: true }
}

type Response = { note: string; choice?: number; requester?: string; decider?: string }
export function decisionResponse(reviewed: Decision, latest: Decision, action: DecisionAction, fields: Response, candidates?: DecisionCandidates) {
  if (reviewed.id !== latest.id || reviewed.version !== latest.version
    || !availableActions(reviewed).includes(action) || !availableActions(latest).includes(action)) {
    throw new Error('决策内容或处理权限已变化，请重新核对。')
  }
  const note = required(fields.note, '处理说明', 2000)
  const body = { action, version: reviewed.version, confirmed: true, note }
  if (action === 'DECIDE') {
    const choice = fields.choice
    if (choice === undefined || !Number.isInteger(choice) || choice < 0 || choice >= reviewed.options.length) {
      throw new Error('请选择一个方案。')
    }
    return { ...body, choice }
  }
  if (action === 'HANDOVER') {
    const { requester, decider } = fields
    if (!candidates?.requesters.some(p => p.username === requester)
      || !candidates.deciders.some(p => p.username === decider) || requester === decider) {
      throw new Error('请分别选择有权限且不同的执行人和决策者。')
    }
    return { ...body, requester, decider }
  }
  return body
}
