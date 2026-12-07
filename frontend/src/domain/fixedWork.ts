import type { AgentWork, FixedWorkState } from '../api/client'

export function withFixedExecution(work: AgentWork, state: FixedWorkState | null): AgentWork {
  const run = state?.runs[0]
  if (!run || new Date(run.createdAt).getTime() < new Date(work.createdAt).getTime()) return work
  // A terminal failed attempt must not replace a still-active Agent recovery.
  if (['RUNNING', 'QUEUED', 'WAITING_CONFIRMATION', 'CANCEL_REQUESTED'].includes(work.status) && ['FAILED', 'CANCELED'].includes(run.status)) return work
  if (work.result?.browserAgentTask && work.result?.fixedRunId === run.id) return work
  const stages = run.businessStages ?? run.stages.map(s => ({ id: s.id, title: s.title, status: s.status, summary: s.error,
      inputs: s.inputs, outputs: s.output ? [s.output] : [] }))
  if (work.stages.length > stages.length && work.stages.some(stage => !stages.some(fixed => fixed.id === stage.id))) {
    const active = ['RUNNING','QUEUED','WAITING_INPUT','CANCEL_REQUESTED'].includes(run.status)
    const merged = work.stages.map(stage => !active && stage.status === 'SUCCEEDED' && stage.outputs.length ? stage : stages.find(fixed => fixed.id === stage.id) ?? stage)
    const partial = !active && merged.some(stage => stage.status === 'SUCCEEDED') && merged.some(stage => stage.status !== 'SUCCEEDED')
    return { ...work, status: active ? run.status : work.status, stages: merged, result: partial ? { ...work.result, workStatus: 'MIXED_PARTIAL' } : work.result }
  }
  return { ...work, status: run.status, resultSummary: run.error, stages }
}
