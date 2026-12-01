import type { BrowserExecutionProgress, WorkStage } from '../api/client'

export type ProgressStep = { id: string; title: string; status: string; statusLabel?: string; detail?: string }

const states: Record<string, { label: string; tone: string; marker?: string }> = {
  PENDING: { label: '尚未开始', tone: 'pending' },
  QUEUED: { label: '等待处理', tone: 'pending' },
  RUNNING: { label: '正在执行', tone: 'running' },
  SUCCEEDED: { label: '已完成', tone: 'succeeded', marker: '✓' },
  WAITING_INPUT: { label: '需要你的输入', tone: 'waiting', marker: '…' },
  WAITING_CONFIRMATION: { label: '等待授权', tone: 'waiting', marker: '…' },
  FAILED: { label: '未完成', tone: 'failed', marker: '!' },
  CANCELED: { label: '已停止', tone: 'stopped', marker: '−' },
  CANCEL_REQUESTED: { label: '正在中止', tone: 'waiting', marker: '…' },
  SKIPPED: { label: '已跳过', tone: 'pending', marker: '−' },
  ROLLED_BACK: { label: '已撤回', tone: 'stopped', marker: '−' },
  STALE: { label: '需要更新', tone: 'waiting', marker: '!' },
  INCOMPLETE: { label: '仍有未完成工序', tone: 'waiting', marker: '!' },
}

export function progressStepState(step: ProgressStep) {
  const state = states[step.status] ?? { label: '状态待核验', tone: 'pending', marker: '?' }
  return { ...state, label: step.statusLabel || state.label }
}

export function businessProgressSteps(stages: WorkStage[]): ProgressStep[] {
  return stages.map(({ id, title, status }) => ({ id, title, status }))
}

export function browserProgressSteps(phases: BrowserExecutionProgress['phases']): ProgressStep[] {
  return phases.map(phase => ({
    id: phase.id, title: phase.title, status: phase.status, detail: phase.detail,
    // A successful submit action is not evidence that the result was verified.
    statusLabel: phase.id === 'submit' && phase.status === 'SUCCEEDED' ? '动作已执行' : undefined,
  }))
}
