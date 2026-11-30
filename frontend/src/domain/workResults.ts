import type { AgentWork, ArtifactRef, FixedWorkState } from '../api/client'

export type WorkResult = { key: string; title: string; scope: 'CURRENT' | 'PER_RUN'; versions: Array<{ ref: ArtifactRef; runId: string; createdAt: string; status?: string }> }
export type ResultTableView = { sheet: string; hiddenColumns: string[] }

export function resultTableView(state: FixedWorkState | null | undefined, stepId?: string): ResultTableView | undefined {
  const step = state?.definition?.implementation.steps.find(s => s.id === stepId)
  if (step?.kind !== 'TOOL') return
  try {
    const call = JSON.parse(step.code)
    if (call.tool !== 'table.update' || typeof call.arguments?.sheet !== 'string') return
    return { sheet: call.arguments.sheet, hiddenColumns: [call.arguments.keyColumn, call.arguments.ownerColumn].filter((c): c is string => typeof c === 'string') }
  } catch { return }
}

/** Stable slots come from the definition, never from filenames or business-specific rules. */
export function workResults(work: AgentWork, state?: FixedWorkState | null, stageId?: string): WorkResult[] {
  const definition = state?.definition
  if (definition) {
    const implementation = definition.implementation
    const availableRuns = (state?.runs ?? []).filter(r => r.definitionId === definition.id && r.stages.some(s => s.output)).sort((a, b) => b.createdAt.localeCompare(a.createdAt))
    const visibleSteps = new Set((implementation.businessStages ?? []).flatMap(s => s.outcomes.filter(o => o.role !== 'INTERNAL').map(o => o.stepId)))
    // Compatibility: a declared visible output that versions its own input is a maintained resource.
    const maintained = (availableRuns[0]?.stages ?? []).filter(s => visibleSteps.has(s.id) && s.output && s.inputs.some(i => i.resourceId === s.output!.resourceId))
      .map(s => ({ stepId: s.id, title: s.output!.name, scope: 'CURRENT' as const }))
    const primary = (implementation.businessStages ?? []).flatMap(stage =>
      stage.outcomes.filter(o => o.role === 'PRIMARY').map(o => ({ stepId: o.stepId, title: implementation.steps.find(s => s.id === o.stepId)?.outputName || stage.title, scope: 'PER_RUN' as const })))
    const contracts = implementation.results?.length ? implementation.results : [...maintained, ...primary.filter(p => !maintained.some(m => m.stepId === p.stepId))]
    // Publishing a recorded execution must not hide its source artifacts while no
    // fixed replay exists. These remain source-run results, not replay validation.
    const sourceArtifacts = work.status === 'SUCCEEDED' && work.stages.some(s =>
      (!stageId || s.id === stageId) && s.outputs.some(o => !o.role || o.role === 'PRIMARY'))
    if (contracts.length && (availableRuns.length || !sourceArtifacts)) {
      const runs = availableRuns
      const stage = implementation.businessStages?.find(s => s.id === stageId)
      const stageOutputs = work.stages.find(s => s.id === stageId)?.outputs ?? []
      const stageSteps = stage ? new Set(stage.outcomes.filter(o => o.role !== 'INTERNAL').map(o => o.stepId)) : null
      const scopedContracts = !stageId ? contracts : contracts.filter(contract => stageSteps
        ? stageSteps.has(contract.stepId)
        : contract.stepId === stageId || availableRuns.some(run => run.stages.some(s => s.id === contract.stepId && s.output && stageOutputs.some(o => o.resourceId === s.output!.resourceId))))
      const primaryIds = new Set((stage ? [stage] : implementation.businessStages ?? []).flatMap(s => s.outcomes.filter(o => o.role === 'PRIMARY').map(o => o.stepId)))
      const ordered = [...scopedContracts].sort((a,b) => Number(primaryIds.has(b.stepId))-Number(primaryIds.has(a.stepId)) || implementation.steps.findIndex(s=>s.id===b.stepId)-implementation.steps.findIndex(s=>s.id===a.stepId))
      return ordered.flatMap(contract => {
        const outputs = runs.flatMap(run => {
          const stage = run.stages.find(s => s.id === contract.stepId && s.output)
          if (!stage?.output) return []
          const files = stage.output.deliverables ?? [stage.output]
          return files.map((file, index) => ({ file, index, run, status: run.status === 'SUCCEEDED' && stage.status === 'SUCCEEDED' ? 'SUCCEEDED' : 'PARTIAL' }))
        })
        const browser = runs.some(run => run.stages.some(s => s.id === contract.stepId && s.output?.deliverables != null))
        if (browser) {
          // Position identifies a file slot within the immutable execution output; names may change each run.
          const slots = [...new Set(outputs.map(o => o.index))]
          return slots.map(index => {
            const versions = outputs.filter(o => o.index === index)
            return { key: `${contract.stepId}/file/${index}`, title: versions[0]?.file.name ?? '工作成果', scope: contract.scope,
              versions: versions.map(o => ({ ref: o.file, runId: o.run.id, createdAt: o.run.createdAt, status: o.status })) }
          })
        }
        return [{ key: contract.stepId, title: contract.title, scope: contract.scope,
          versions: outputs.map(o => ({ ref: o.file, runId: o.run.id, createdAt: o.run.createdAt, status: o.status })) }]
      })
    }
  }
  // Older work has no display contract. Preserve only explicitly user-facing outputs.
  const successful = state?.runs.filter(r => (!definition || r.definitionId === definition.id) && r.stages.some(s => s.output)).sort((a, b) => b.createdAt.localeCompare(a.createdAt))[0]
  const stages = successful?.businessStages ?? work.stages
  return stages.filter(stage => !stageId || stage.id === stageId).flatMap(stage => [...stage.outputs.filter(r => !r.role || r.role === 'PRIMARY')].reverse().map((ref, index) => ({
    key: `${stage.id}/${index}`, title: '', scope: 'PER_RUN' as const,
    versions: [{ ref, runId: successful?.id ?? work.id, createdAt: successful?.createdAt ?? work.createdAt, status: (successful?.status ?? work.status) === 'SUCCEEDED' ? 'SUCCEEDED' : 'PARTIAL' }],
  })))
}
