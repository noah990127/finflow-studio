export type Connectors = { chat?: boolean; outlook: boolean; welink: boolean; wetask: boolean }
export type Destination = 'outlook' | 'wetask'
export type Delivery = {
  state: 'READY' | 'UNAVAILABLE' | 'QUEUED' | 'LEASED' | 'SENT' | 'UNCERTAIN' | 'FAILED' | 'CANCELLED' | 'LINKED'
  canSend: boolean
  reason: string
  version: number
  fingerprint: string
  recipients: string[]
  subject: string
  body: string
  projectKey: string
  updatedAt: string | null
}

export type ExternalProgress = {
  linked: boolean
  canLink: boolean
  externalId: string
  projectKey: string
  linkedAt: string | null
  syncedAt: string | null
  sourceVersion: number | null
  lastAction: string
  needsReconciliation: boolean
}

export function canDeliver(delivery: Delivery, version: number) {
  return delivery.canSend && delivery.version === version && !!delivery.fingerprint
    && ['READY', 'FAILED', 'CANCELLED'].includes(delivery.state)
}

// Confirm the exact preview. Never send editable recipients, task fields or meeting text.
export function deliveryCommand(preview: Delivery, current: Delivery, version: number) {
  if (!canDeliver(current, version) || !canDeliver(preview, version) || preview.fingerprint !== current.fingerprint) {
    throw new Error('内容或发送状态有变化，请重新核对。')
  }
  return { version, fingerprint: preview.fingerprint, confirmed: true }
}

export function canAssociate(delivery: Delivery, progress?: ExternalProgress) {
  return !!progress?.canLink && !progress.linked && !progress.needsReconciliation
    && ['READY', 'UNAVAILABLE', 'FAILED', 'CANCELLED'].includes(delivery.state)
}

export function validExternalId(id: string) {
  return /^[a-zA-Z0-9_:.@/-]{1,160}$/.test(id.trim())
}

export function linkCommand(id: string, version: number) {
  if (!validExternalId(id)) throw new Error('请填写有效的 WeTask 任务 ID，最多 160 个字符。')
  return { externalId: id.trim(), version, confirmed: true }
}

export type MeetingRule = { enabled: boolean; days: number; criteria: string; version: number }

export function ruleCommand(unitId: string, projectId: string, rule: MeetingRule) {
  const { enabled, days, version } = rule
  const criteria = rule.criteria.trim()
  if (!Number.isInteger(days) || days < 1 || days > 30) throw new Error('默认期限应为 1 至 30 个自然日。')
  if (!criteria || criteria.length > 240) throw new Error('请填写默认验收标准，最多 240 个字符。')
  return { unitId, projectId, enabled, days, criteria, version, confirmed: true }
}

export type CalendarKind = 'INSTANCE' | 'SERIES'
export type CalendarEvent = {
  externalId: string; title: string; startsAt: string; endsAt: string; timeZone: string; version: number
  seriesId?: string; projectId: string; binding: CalendarKind | ''; instanceVersion: number; seriesVersion: number
}

// Cleared bindings retain a version. An active binding may hide the project name
// after a permission change, but the organizer can still explicitly remove it.
export function calendarCommand(event: CalendarEvent, kind: CalendarKind, projectId: string) {
  const version = kind === 'SERIES' ? event.seriesVersion : event.instanceVersion
  if (!['INSTANCE', 'SERIES'].includes(kind) || (kind === 'SERIES' && !event.seriesId)) {
    throw new Error('请选择有效的日程范围。')
  }
  if (!Number.isSafeInteger(event.version) || event.version < 1 || !Number.isSafeInteger(version) || version < 0) {
    throw new Error('日程版本无效，请刷新后重新核对。')
  }
  if (!projectId && event.binding !== kind) throw new Error('只能解除当前生效的项目关联。')
  return { externalId: event.externalId, calendarVersion: event.version, kind, projectId, version, confirmed: true }
}
