import type { FixedRun, FixedWorkState, WorkspaceResource } from '../api/client'

export function executionStatus(status?: string): string {
  return ({ QUEUED: '排队中', RUNNING: '进行中', SUCCEEDED: '执行完成', FAILED: '未完成', CANCELED: '已停止', CANCEL_REQUESTED: '正在停止', WAITING_INPUT: '等待你的操作', WAITING_CONFIRMATION: '等待确认', PENDING: '尚未开始' } as Record<string, string>)[status || ''] || '状态待确认'
}
export function workflowReadiness(state: FixedWorkState | null, resources: WorkspaceResource[]) {
  const definition = state?.definition
  if (!definition) return { status: 'DRAFT', label: '整理中', detail: '当前成果可以查看；可重复执行的版本尚未保存。' }
  const runs = state.runs.filter(r => r.definitionId === definition.id)
  const last = runs[0]
  if (last && ['FAILED', 'CANCELED'].includes(last.status)) return { status: 'NEEDS_ATTENTION', label: '需要检查', detail: '本版本最近一次执行未完成，请先查看失败原因和已保存成果。' }
  if (state.capture?.stages.some(s=>s.taskState==='GUIDED_DEMO')) return { status:'UNVERIFIED', label:'待网页示范', detail:'执行到网页步骤时，请先在网站上示范一次。' }
  if (state.capture?.stages.some(s=>s.taskState==='GUIDED_REPLAY')) return { status:'UNVERIFIED', label:'待重放', detail:'已保存网页操作，下一轮将使用本轮输入重放，完成后请核对实际结果。' }
  if (!definition.verified) return { status: 'UNVERIFIED', label: '尚未验证', detail: '已保存此版本，尚无完整执行成功记录；首次运行仍需检查结果。' }
  const success = runs.find(r => r.status === 'SUCCEEDED')
  const changed = success && Object.values(success.snapshot).some(input => {
    const current = resources.find(r => r.id === input.resourceId)
    const maintained = success.stages.filter(s => s.output?.resourceId === input.resourceId).at(-1)?.output
    return !current || current.currentVersion !== (maintained?.version ?? input.version)
  })
  if (!success || changed) return { status: 'INPUT_CHANGED', label: '待重新验证', detail: '输入资料已变化或验证记录不可用；历史成功不能代表当前输入的结果。' }
  return { status: 'VERIFIED', label: '执行验证通过', detail: '本版本曾完整运行成功；新一轮仍会检查实际成果。' }
}
export function executionProblem(message: string) {
  if (/核验|可能已经|重复.*提交|未核实/.test(message)) return { title: '提交结果需要核对', next: '请核对目标网站的实际结果，在执行记录中保存核验结论后再继续。' }
  if (/资源不存在|资料不存在|已删除|输入.*不可用|文件不存在/.test(message)) return { title: '需要补齐输入资料', next: '重新添加对应资料，或在对话中指定替代文件后再执行。' }
  if (/登录|连接|验证码|授权/.test(message)) return { title: '需要处理连接或授权', next: '检查网站连接，并按页面提示完成操作后继续。' }
  if (/版本|已变化|台账已被更新/.test(message)) return { title: '资料或流程已有更新', next: '刷新并核对当前版本，再决定重新执行或修改流程。' }
  if (/超时|timeout|网络|fetch|断开|服务.*不可用|重启/i.test(message)) return { title: '本轮处理暂未完成', next: '已保存成果仍可查看；先刷新执行状态，确认结果后再恢复，避免重复提交。' }
  return { title: '本轮处理未完成', next: '查看已保存成果和出错步骤；可恢复时从未完成步骤继续，也可在对话中补充要求。' }
}
export function runIsActive(run?: FixedRun) { return !!run && ['QUEUED','RUNNING','WAITING_INPUT','CANCEL_REQUESTED'].includes(run.status) }
