import type { Attachment } from './personalEvidence'

export type Step = { title: string; weight: number }
export type Stage = Step & {
  position: number; status: 'OPEN' | 'SUBMITTED' | 'VERIFIED' | 'RETURNED'
  evidenceId: string; reason: string; canSubmit: boolean; canReview: boolean; canVerify: boolean
}
export type Proof = {
  id: string; type: 'OUTPUT' | 'LINK' | 'PROGRESS' | 'SUBMIT' | 'CHILD'; label: string
  taskId: string; version: number; actor: string; createdAt: string; note: string
  evidenceUrl: string; attachment?: Attachment | null
  attachments?: Attachment[] | null
}
export type StageChange = {
  version: number; taskVersion: number; position: number | null; action: 'PLAN' | 'SUBMIT' | 'VERIFY' | 'RETURN'
  actor: string; createdAt: string; evidenceId: string; reason: string; verifiedProgress: number
}
export type StagePlan = {
  taskVersion: number; version: number; verifiedProgress: number; canPlan: boolean; stages: Stage[]
  draft: Step[]; evidence: Proof[]; history: StageChange[]
}
export type StageAction =
  | { action: 'PLAN'; stages: Step[] }
  | { action: 'SUBMIT'; position: number; evidenceId: string }
  | { action: 'VERIFY'; position: number }
  | { action: 'RETURN'; position: number; reason: string }

export const stageStatus = { OPEN: '未提交', SUBMITTED: '待核验', VERIFIED: '已核验', RETURNED: '已退回' }
export const stageActivity = { PLAN: '确认计划', SUBMIT: '申请核验', VERIFY: '核验通过', RETURN: '退回修改' }

export function distribute(steps: Step[]) {
  if (!steps.length || steps.length > 10) throw new Error('计划需要 1 至 10 个阶段')
  return steps.map(({ title }, i) => ({
    title, weight: Math.floor(100 / steps.length) + (i < 100 % steps.length ? 1 : 0),
  }))
}

export function draftError(steps: Step[]) {
  if (!steps.length || steps.length > 10) return '计划需要 1 至 10 个阶段'
  const names = steps.map(s => s.title.trim())
  if (names.some(title => !title || title.length > 240 || title.includes('\0'))) return '每个阶段都需填写名称，最多 240 字'
  if (new Set(names).size !== steps.length) return '阶段名称不能重复'
  if (steps.some(s => !Number.isInteger(s.weight) || s.weight < 1 || s.weight > 100)) return '每项权重须为 1 至 100 的整数'
  if (steps.reduce((sum, s) => sum + s.weight, 0) !== 100) return '权重合计应为 100%，可选择平均分配'
  return ''
}

export function stageCommand(plan: StagePlan, currentTaskVersion: number, edit: StageAction) {
  if (plan.taskVersion !== currentTaskVersion) throw new Error('任务已更新，请先刷新后核对')
  const base = { taskVersion: plan.taskVersion, version: plan.version, confirmed: true, action: edit.action }
  if (edit.action === 'PLAN') {
    if (!plan.canPlan || plan.version !== 0) throw new Error('当前不能确认计划')
    const error = draftError(edit.stages)
    if (error) throw new Error(error)
    return { ...base, stages: edit.stages.map(s => ({ title: s.title.trim(), weight: s.weight })) }
  }
  const stage = plan.stages.find(s => s.position === edit.position)
  if (!stage) throw new Error('请选择计划内的阶段')
  if (edit.action === 'SUBMIT' && stage.canSubmit) {
    if (!plan.evidence.some(p => p.id === edit.evidenceId)) throw new Error('请选择可查看的工作证据')
    return { ...base, position: stage.position, evidenceId: edit.evidenceId }
  }
  if (edit.action === 'VERIFY' && stage.canReview && stage.canVerify) return { ...base, position: stage.position }
  if (edit.action === 'RETURN' && stage.canReview) {
    const reason = edit.reason.trim()
    if (!reason || reason.length > 2000 || reason.includes('\0')) throw new Error('请填写退回原因，最多 2,000 字')
    return { ...base, position: stage.position, reason }
  }
  throw new Error('当前阶段状态或权限已变化，请刷新后核对')
}
