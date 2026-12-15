import type { CalendarEvent, CalendarKind } from './connectors'

export interface WeTaskBinding {
  enabled: boolean
  editable: boolean
  source: 'STATIC' | 'SELECTED' | 'NONE'
  projectKey: string
  projectName: string
  reason: string
  version: number
  options: { projectKey: string; projectName: string }[]
}

export type Subscription = { brief: boolean; progress: boolean; risk: boolean; version: number }
export type CalendarOption = { event: CalendarEvent; instanceBound: boolean; seriesBound: boolean }
export type CalendarLink = {
  title: string | null; nextAt: string | null; targetId: string; kind: CalendarKind; version: number
}

function versionOf(state: { version: number }) {
  if (!Number.isSafeInteger(state.version) || state.version < 0) throw new Error('设置版本已变化，请刷新。')
  return state.version
}

export function selectWeTask(state: WeTaskBinding, projectKey: string) {
  if (!state.enabled || !state.editable || state.source === 'STATIC') throw new Error('当前项目绑定不可编辑。')
  if (projectKey ? projectKey === state.projectKey || !state.options.some(o => o.projectKey === projectKey)
    : state.source !== 'SELECTED') throw new Error('请从已授权的项目中重新选择。')
  return { projectKey, version: versionOf(state), confirmed: true }
}

export function subscribeTo(state: Subscription, field: 'brief' | 'progress' | 'risk', checked: boolean) {
  return { brief: state.brief, progress: state.progress, risk: state.risk,
    [field]: checked, version: versionOf(state), confirmed: true }
}

// Changing the project of an existing association requires reviewing it on the calendar.
// A free instance may override an existing series, and vice versa.
export function availableScopes(item: CalendarOption): CalendarKind[] {
  const scopes: CalendarKind[] = []
  if (!item.instanceBound) scopes.push('INSTANCE')
  if (item.event.seriesId && !item.seriesBound) scopes.push('SERIES')
  return scopes
}

export function removeCalendarLink(link: CalendarLink) {
  if (!link.targetId || !['SERIES', 'INSTANCE'].includes(link.kind) || versionOf(link) < 1)
    throw new Error('无法识别日程，请刷新。')
  return { kind: link.kind, targetId: link.targetId, version: link.version, confirmed: true }
}
