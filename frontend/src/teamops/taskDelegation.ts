import type { RunSummary } from '../domain/agentCrewRun'
import type { Task } from './types'

export type Delegation = RunSummary & {
  submitted: boolean
  submitFailed: boolean
  attentionDismissed: boolean
  hasArtifact: boolean
  taskVersion: number
}

export type DelegationSession = {
  sessionId: string; projectName: string; latest?: Delegation | null
  automatic?: { version: number; pending: boolean; reason: string }
}

type Assignment = Pick<Task, 'id' | 'version' | 'owner' | 'status' | 'actions' | 'transferPending' | 'risks'>

// A collaborator may report progress, but cannot authorize an AI member to act for someone else.
export function mayDelegate(task: Assignment, actor: string) {
  if (!actor || actor !== task.owner || task.transferPending
    || task.risks.some(risk => risk === 'TEAM_INACTIVE' || risk === 'OWNER_INACTIVE')) return false
  if (task.status === 'PENDING_CLAIM') return task.actions.includes('CLAIM')
  return ['IN_PROGRESS', 'RETURNED_FOR_REVISION'].includes(task.status)
    && task.actions.includes('PROGRESS') && task.actions.includes('SUBMIT')
}

// Opening the picker must never send a description, a private draft or a grant to submit.
export function sessionRequest(tenantId: string, task: Assignment, projectId?: string) {
  return { tenantId, taskId: task.id, version: task.version, ...(projectId && { projectId }) }
}

// A stale result may be dismissed, but never submit it against the newer task.
export function dismissRequest(tenantId: string, task: Assignment, actor: string, run?: Delegation | null) {
  if (!run?.id || run.submitted || run.attentionDismissed || !['SUCCEEDED', 'FAILED'].includes(run.status)
    || !mayDelegate(task, actor)) return
  return { ...sessionRequest(tenantId, task), runId: run.id }
}

export function delegationLabel(run: Delegation, taskVersion: number) {
  if (run.status === 'RUNNING') return 'AI 执行中 · ' + run.completed + '/' + run.total
  if (run.submitted) return 'AI 已提交成果'
  if (run.status === 'CANCELED') return 'AI 已停止'
  if (run.taskVersion !== taskVersion) return '查看上次委派'
  if (run.status === 'FAILED') return 'AI 执行中断'
  if (run.submitFailed) return 'AI 提交未完成'
  if (run.attentionDismissed) return '查看 AI 结果'
  return run.hasArtifact ? 'AI 成果待核对' : '查看 AI 结果'
}
