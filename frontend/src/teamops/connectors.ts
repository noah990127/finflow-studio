export type Connectors = { chat?: boolean; outlook: boolean; welink: boolean; wetask: boolean }
export type WeTaskSources = { enabled: boolean; sources: Record<string, 'LEGACY' | 'MANAGED' | 'REMOVED' | 'DETACHED'> }

export function automaticWeTask(board: WeTaskSources, project: string) {
  return !!project && board.enabled && ['MANAGED', 'LEGACY'].includes(board.sources[project])
}

// Assignees receive a status only. No manager preview, employee mapping or retry permission.
export const assignmentStates: Record<string, string> = {
  CREATING: '自动建单中',
  WAIT_LINK: '等待建单确认，进展已暂存',
  CREATE_FAILED: '建单失败，请联系派单人重试',
  CREATE_CANCELLED: '建单已取消，请联系派单人核对',
  CREATE_UNCERTAIN: '建单结果待核对，请勿重复提交',
}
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
  attachment?: { name: string; size: number; sha256: string }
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
  taskVersion?: number
  source?: 'WETASK' | 'LOCAL'
}

// A receipt proves one inbound event. It says nothing about the state of the remote task now.
export function weTaskOrigin(progress: ExternalProgress | undefined, version: number) {
  if (progress?.needsReconciliation)
    return { label: '待核对', hint: '请联系内网管理员核对项目和负责人，核对前暂停同步。', received: false }
  if (!progress?.linked || !Number.isSafeInteger(version) || progress.taskVersion !== version)
    return { label: '状态待刷新', hint: '无法确认当前任务版本，请刷新状态后再核对。', received: false }
  if (progress.source === 'WETASK' && progress.syncedAt)
    return { label: '已回传', hint: '当前任务版本来自上次 WeTask 回传。此处不检查远端实时状态。', received: true }
  if (progress.source === 'LOCAL' && progress.syncedAt)
    return { label: '工作台有更新', hint: '上次回传后工作台有新操作，尚无法确认 WeTask 是否已收到更新。', received: false }
  if (progress.source === 'LOCAL')
    return { label: '已关联', hint: '已关联 WeTask 工单，尚未收到进展回传。', received: false }
  return { label: '来源待核对', hint: '无法确认当前版本的来源，请核对两边的任务记录。', received: false }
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

export function canAssociate(delivery: Delivery, progress?: ExternalProgress, automatic = false) {
  // In automatic mode only pre-existing, undispatched work may still need a manual link.
  if (automatic && (delivery.state !== 'READY' || !delivery.canSend)) return false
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
