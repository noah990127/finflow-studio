import type { Directory } from './types'
import { indexUnits, memberOptions } from './directory.ts'
import { toInstant } from './formSupport.ts'

export interface Availability {
  state: 'AVAILABLE' | 'BUSY' | 'LEAVE'
  version: number
  startsAt?: string
  endsAt?: string
  deputy: string
  unitId: string
  projectId: string
  delegationValid: boolean
}

export function reviewScopes(directory: Directory, actor: string) {
  const index = indexUnits(directory.units, directory.members)
  const units = index.rows.filter(unit => directory.managedUnits.includes(unit.id)
    || index.roster.get(unit.id)?.has(actor))
  return [
    ...directory.projects.map(project => ({
      value: 'project/' + project.id, label: '项目 · ' + project.name, projectId: project.id, unitId: project.unitId,
    })),
    ...units.map(unit => ({
      value: 'unit/' + unit.id, label: unit.path + ' · 不含项目和下级', projectId: '', unitId: unit.id,
    })),
    { value: 'unit/', label: '组织直属 · 不含项目和部门', projectId: '', unitId: '' },
  ]
}

export function deputies(directory: Directory, actor: string, scope?: { projectId: string; unitId: string }) {
  if (!scope) return []
  const owner = directory.projects.find(p => p.id === scope.projectId)?.owner
  const ancestors = indexUnits(directory.units, []).rows.find(u => u.id === scope.unitId)?.ancestors || []
  const managers = new Set([...ancestors, scope.unitId])
  return memberOptions(directory.members.filter(member => member.enabled && member.accountEnabled !== false
    && member.username !== actor && (member.username === owner || ['ADMIN','LEADER'].includes(member.role)
      || (member.role === 'MANAGER' && !!member.unitId && managers.has(member.unitId)))))
}

export function interval(from: string, until: string, now = Date.now()) {
  const startsAt = toInstant(from), endsAt = toInstant(until)
  if (!startsAt || !endsAt || Date.parse(endsAt) <= Math.max(Date.parse(startsAt), now)) {
    throw new Error('结束时间应晚于开始时间和当前时间')
  }
  const day = 24 * 3600_000
  if (Date.parse(endsAt) - Date.parse(startsAt) > 31 * day || Date.parse(startsAt) > now + 365 * day) {
    throw new Error('可提前一年设置，每次最多 31 天')
  }
  return { startsAt, endsAt }
}
