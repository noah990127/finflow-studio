import type { ProjectPlan } from './types'

// Never mutate nested directory data while a dialog can still be cancelled.
export function editablePlan(plan?: ProjectPlan): ProjectPlan {
  return {
    description: plan?.description || '', projectType: plan?.projectType || '', priority: plan?.priority || 'P2',
    acceptance: plan?.acceptance || '', riskNotes: plan?.riskNotes || '', unitIds: [...(plan?.unitIds || [])],
  }
}
