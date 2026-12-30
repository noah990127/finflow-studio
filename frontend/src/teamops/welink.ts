import type { Directory, Project } from './types'

export const operationNames = { LIST: '获取会议列表', IMPORT: '导入转写', SEND: '发送消息' }
export const stateNames = {
  QUEUED: '排队中', RUNNING: '处理中', SUCCEEDED: '已完成', FAILED: '失败',
  UNCERTAIN: '结果待核对', CANCELLED: '已取消', EXPIRED: '已过期',
}
type Operation = keyof typeof operationNames
export type MeetingSourceMode = 'CLI' | 'EXPORT'
export type DesktopGrants = { meetings: boolean; send: boolean; browser: boolean; version: number }
export type DesktopUpdate = {
  phase: string; offer?: string | null; version?: string | null; targetVersion?: string | null; progress?: number | null
  phaseStartedAt?: string | null; downloadedBytes?: number | null; totalBytes?: number | null; bytesPerSecond?: number | null
  reportedAt: string; checkedAt?: string | null; updatedAt?: string | null; updatedVersion?: string | null
}
export type DesktopDevice = {
  update?: DesktopUpdate | null
  updateControl?: 'PENDING' | 'BUSY' | 'COOLDOWN' | 'READY' | 'EXPIRED' | null
  grants?: DesktopGrants | null
  available?: Operation[]
  meetingSource?: MeetingSourceMode | 'UNKNOWN'
  id: string; name: string; fingerprint: string; state: 'PENDING' | 'ACTIVE' | 'REVOKED'
  capabilities: Operation[]; targets: string[]; online: boolean; lastSeenAt: string | null; createdAt: string; expiresAt: string
  runtimeMode?: 'LOGIN' | 'MANUAL' | null
}
export type MeetingSource = {
  id: string; title: string; heldAt: string; seriesId?: string
  bindingId?: string; seriesBindingId?: string; bindingUnavailable?: boolean
}
export type SeriesSettings = { recover: boolean; allowModel: boolean; autoAssign: boolean; days: number; criteria: string }
export type SeriesAutomation = SeriesSettings & {
  version: number; enabled: boolean; assignmentAvailable: boolean
  checkedAt?: string; checkFailedAt?: string; historyThrough?: string; reporting?: boolean
  since?: string; lastCheckAt?: string; lastAt?: string; meetingId?: string; assigned: number
  heldAt?: string; review?: string; pending?: number
  lastState?: '' | 'QUEUED' | 'RUNNING' | 'DRAFT' | 'REVIEW' | 'ASSIGNED' | 'FAILED' | 'CANCELLED' | 'EXPIRED'
}
export type MeetingBinding = {
  automation?: SeriesAutomation | null
  id: string; deviceId: string; projectId: string; unitId: string; scope: 'OCCURRENCE' | 'SERIES'
  title: string; heldAt: string; createdAt: string
}
export type DesktopJob = {
  id: string; deviceId: string; kind: Operation; state: keyof typeof stateNames
  createdAt: string; expiresAt: string; date: string; projectId: string; meetingId: string
  title: string; target: string; meetings: MeetingSource[]; receipt: string
}
export type DesktopState = { devices: DesktopDevice[]; jobs: DesktopJob[]; bindings?: MeetingBinding[] }
export type Pairing = { code: string; expiresAt: string; meetingSource: MeetingSourceMode }
export type MessagePreview = { deviceId: string; fingerprint: string; target: string; text: string }

const packageLabels = {
  'windows-amd64': 'Windows x64', 'windows-arm64': 'Windows ARM64',
  'linux-amd64': 'Linux x64', 'linux-arm64': 'Linux ARM64',
  'darwin-amd64': 'macOS Intel', 'darwin-arm64': 'macOS Apple 芯片',
}
export type AgentPackage = { target: string; sha256: string; format?: 'zip' | 'exe' }

export function packageLinks(tenant: string, items: AgentPackage[]) {
  return Object.entries(packageLabels).flatMap(([target, label]) => {
    const approved = items.filter(i => i.target === target && /^[0-9a-f]{64}$/i.test(i.sha256))
    const href = '/api/teamops/' + encodeURIComponent(tenant) + '/devices/packages/' + target
    const installer = target === 'windows-amd64' && approved.find(item => item.format === 'exe')
    if (installer) return [{ target, label, href, sha256: installer.sha256, installer: true }]
    const archive = approved.find(item => !item.format || item.format === 'zip')
    return archive ? [{ target, label, href, sha256: archive.sha256 }] : []
  })
}

// Use the browser's OS only as a display hint. Keep every approved architecture available.
export function packageGroups(packages: ReturnType<typeof packageLinks>, userAgent: string) {
  const all = { primary: packages, others: [] }
  if (/\b(Android|Mobile|iPhone|iPad|iPod|CrOS|Windows Phone)\b/i.test(userAgent)) return all
  const system = /Windows NT/i.test(userAgent) ? 'windows'
    : /Macintosh/i.test(userAgent) ? 'darwin'
    : /\bLinux\b/i.test(userAgent) ? 'linux' : ''
  if (!system) return all
  const primary = packages.filter(item => item.target.startsWith(system + '-'))
  if (!primary.length) return all
  return { primary, others: packages.filter(item => !primary.includes(item)) }
}

export function sourceLabel(mode: DesktopDevice['meetingSource']) {
  if (mode === 'CLI') return '本机 WeLink CLI'
  if (mode === 'EXPORT') return '转写文件夹'
  return '旧版助手，会议来源未标明'
}

export function pairingRequest(meetingSource: MeetingSourceMode) {
  if (meetingSource !== 'CLI' && meetingSource !== 'EXPORT') throw new Error('请选定会议来源。')
  return { confirmed: true, meetingSource }
}

export function verifyPairing(code: Pairing, requested: MeetingSourceMode) {
  if (code.meetingSource !== requested) {
    throw new Error('无法核对配对码的会议来源，请联系管理员确认服务端已升级，再重新生成。')
  }
  return code
}

// This browser preference is only a hint. Never persist a code, credential, device name or account.
export async function desktopPreferenceKey(actor: string, legacyTenant?: string) {
  if (!actor) return ''
  try {
    const encoded = new TextEncoder().encode(JSON.stringify(legacyTenant ? [legacyTenant, actor] : [actor]))
    const digest = await crypto.subtle.digest('SHA-256', encoded)
    return 'teamops:welink-device:' + Array.from(new Uint8Array(digest), b => b.toString(16).padStart(2, '0')).join('')
  } catch { return '' } // Without secure storage the user can still select a device each time.
}

export function desktopChoice(device: DesktopDevice) {
  return device.id && device.fingerprint
    ? JSON.stringify([device.id, device.fingerprint, device.meetingSource ?? 'UNKNOWN']) : ''
}

// No default based on count, network status, or a matching display name. Never switch after revocation.
export function selectedDesktop(active: DesktopDevice[], choice: string) {
  if (!choice) return
  return active.find(d => d.state === 'ACTIVE' && desktopChoice(d) === choice)
}

// Legacy per-organization choices can be reused only when the whole account
// has one unambiguous match. Never guess from device count or another actor's keys.
export async function desktopPreference(actor: string, devices: DesktopDevice[], tenantIds: () => Promise<string[]>) {
  const key = await desktopPreferenceKey(actor)
  const empty = { key, choice: '' }
  if (!key) return empty
  try {
    const current = localStorage.getItem(key)
    if (current !== null) return { key, choice: current }
    if (!devices.some(d => d.state === 'ACTIVE') ||
      !Object.keys(localStorage).some(k => /^teamops:welink-device:[a-f0-9]{64}$/.test(k))) return empty
    const keys = await Promise.all((await tenantIds()).map(id => desktopPreferenceKey(actor, id)))
    const choices = new Set(keys.map(k => k && localStorage.getItem(k)).filter((c): c is string => !!c))
    // A choice made in another tab while reading memberships takes precedence.
    const latest = localStorage.getItem(key)
    if (latest !== null) return { key, choice: latest }
    const [choice] = choices
    if (choices.size !== 1 || !choice || !selectedDesktop(devices, choice)) return empty
    localStorage.setItem(key, choice)
    return { key, choice }
  } catch { return empty }
}

export function runtimeLabel(device: DesktopDevice) {
  if (device.state !== 'ACTIVE' || !device.online) return ''
  if (device.runtimeMode === 'LOGIN') return '登录自启'
  if (device.runtimeMode === 'MANUAL') return '手动启动'
  return ''
}

export function canUse(device: DesktopDevice, kind: Operation) {
  return device.state === 'ACTIVE' && device.capabilities.includes(kind)
    && (kind !== 'SEND' || device.targets.length > 0)
}

export function pairingApproval(device: DesktopDevice, checkedFingerprint: string) {
  if (device.meetingSource !== 'CLI' && device.meetingSource !== 'EXPORT') {
    throw new Error('无法核对会议来源，请更新桌面助手并重新配对。')
  }
  if (device.state !== 'PENDING' || !checkedFingerprint || checkedFingerprint !== device.fingerprint) {
    throw new Error('请重新核对桌面助手显示的设备指纹。')
  }
  return { confirmed: true, fingerprint: checkedFingerprint }
}

export function pending(job: DesktopJob) {
  return job.state === 'QUEUED' || job.state === 'RUNNING'
}

export function usableList(job: DesktopJob, device: DesktopDevice, now: number) {
  return canUse(device, 'LIST') && job.deviceId === device.id && job.kind === 'LIST'
    && job.state === 'SUCCEEDED' && Date.parse(job.expiresAt) > now
}

export function importProjects(directory: Directory) {
  return directory.projects.filter(p => p.status === 'ACTIVE' && directory.managedProjects.includes(p.id))
}

// The server resolves a single meeting before its series. Never infer a match from a title
// or silently redirect an unavailable binding to the user's only remaining project.
export function meetingOptions(source: MeetingSource, deviceId: string, projects: Project[],
  bindings: MeetingBinding[], projectId?: string) {
  function lookup(id?: string) {
    const binding = id && bindings.find(b => b.deviceId === deviceId && b.id === id)
    if (!binding) return
    const project = projects.find(p => p.id === binding.projectId && p.unitId === binding.unitId)
    if (project) return { binding, scope: binding.scope, project }
  }
  const current = lookup(source.bindingId)
  const series = current?.scope === 'SERIES' ? current : lookup(source.seriesBindingId)
  const pinned = projects.find(p => p.id === projectId)
  const unavailable = !!source.bindingUnavailable || (!!source.bindingId && !current)
  const matchesProject = !projectId || (!!pinned && (!current || current.project.id === projectId))
  const canImport = !unavailable && projects.length > 0 && matchesProject
  return {
    occurrence: current?.scope === 'OCCURRENCE' ? current.project : undefined,
    series: series?.scope === 'SERIES' ? series.project : undefined,
    seriesBinding: series?.scope === 'SERIES' && (!projectId || series.project.id === pinned?.id)
      && !!source.seriesId && !unavailable ? series.binding : undefined,
    canBindOccurrence: !!pinned && (!source.bindingId || current?.scope === 'SERIES'),
    canBindSeries: !!pinned && !!source.seriesId && !source.seriesBindingId && !series,
    unavailable, canImport,
    project: canImport ? current?.project ?? pinned ?? (projects.length === 1 ? projects[0] : undefined) : undefined,
  }
}

export function seriesGrant(device: DesktopDevice | undefined, binding: MeetingBinding) {
  if (device?.meetingSource === 'CLI' && device.id === binding.deviceId && binding.scope === 'SERIES'
      && canUse(device, 'LIST') && canUse(device, 'IMPORT')) return binding.automation ?? undefined
}

// Prefetch a count for just the nearest upcoming occurrence in the visible list.
// A one-off override may belong to a different project, even for the same series.
export function upcomingRecap(rows: Array<ReturnType<typeof meetingOptions> & { source: MeetingSource }>,
  device: DesktopDevice, now: number) {
  let nearest = Infinity
  let id: string | undefined
  for (const row of rows) {
    const binding = row.seriesBinding
    if (!binding || row.occurrence || row.unavailable || !row.canImport || row.source.bindingId !== binding.id) continue
    const grant = seriesGrant(device, binding)
    if (!grant?.enabled || !grant.lastState) continue
    const delta = Date.parse(row.source.heldAt) - now
    if (delta >= 0 && delta <= 3600000 && delta < nearest) {
      nearest = delta
      id = row.source.id
    }
  }
  return id
}

export function seriesDraft(grant: SeriesAutomation): SeriesSettings {
  return {
    recover: grant.enabled && grant.recover === true,
    allowModel: grant.enabled && grant.allowModel,
    autoAssign: grant.enabled && grant.autoAssign && grant.assignmentAvailable,
    days: grant.days || 7,
    criteria: grant.criteria || '反馈跟进结果，提交交付物或说明处理结论',
  }
}

// Pausing always uses the saved settings, even if a field in an unsaved edit is invalid.
export function automationCommand(device: DesktopDevice | undefined, binding: MeetingBinding, version: number,
  enabled: boolean, draft: SeriesSettings) {
  const grant = seriesGrant(device, binding)
  if (!grant || !Number.isSafeInteger(version) || version < 0 || version !== grant.version) {
    throw new Error('授权已变化，请刷新后核对周期会议和执行电脑。')
  }
  const autoAssign = enabled && draft.autoAssign
  if (autoAssign && !grant.assignmentAvailable) throw new Error('请先让管理员配置可信签名，再开启自动派单。')
  const { days, criteria } = autoAssign ? draft : seriesDraft(grant)
  if (!Number.isInteger(days) || days < 1 || days > 30) throw new Error('默认期限应为 1 至 30 个自然日。')
  if (!criteria.trim() || criteria.trim().length > 240) throw new Error('请填写 1 至 240 字的默认验收标准。')
  return { confirmed: true, version, enabled, recover: enabled && draft.recover === true, allowModel: enabled && draft.allowModel, autoAssign,
    days, criteria: criteria.trim() }
}

export type SeriesReceipt = Pick<SeriesAutomation, 'heldAt' | 'lastAt' | 'lastState' | 'meetingId' | 'assigned' | 'review' | 'pending'>
export type SeriesHistory = { items: (SeriesReceipt & { attempts: number })[]; more: boolean }

export function seriesResult(rule: SeriesReceipt) {
  const pending = rule.pending && rule.pending > 0 ? '，另有 ' + rule.pending + ' 条建议待核对' : ''
  switch (rule.lastState) {
    case 'QUEUED': return '排队中'
    case 'RUNNING': return '正在生成纪要'
    case 'DRAFT': return '纪要已生成' + pending
    case 'REVIEW': {
      if (rule.review === 'HISTORY') return '历史补查仅生成纪要，未补派任务' + pending
      if (rule.review === 'UNVERIFIED') return '未核实交办凭证或参会人，纪要待核对'
      if (rule.review === 'CHECK') return '没有可安全派发的新任务，请核对纪要'
      return '纪要已生成，未自动派单，待核对'
    }
    case 'ASSIGNED': return '已派发 ' + rule.assigned + ' 项任务' + pending
    case 'FAILED': return '处理失败，请检查本机登录和转写权限'
    case 'CANCELLED': return '本场处理已取消'
    case 'EXPIRED': return '本场请求已过期，请核对电脑连接'
    default: return ''
  }
}

function listedMeeting(device: DesktopDevice, jobs: DesktopJob[], listJobId: string, meetingId: string) {
  const list = jobs.find(job => job.id === listJobId)
  const source = list?.meetings.find(item => item.id === meetingId)
  if (!list || !usableList(list, device, Date.now()) || !source) {
    throw new Error('会议列表已失效，请重新获取后选择会议。')
  }
  return source
}

export function bindingCommand(device: DesktopDevice, jobs: DesktopJob[], directory: Directory,
  listJobId: string, meetingId: string, projectId: string, scope: MeetingBinding['scope'], bindings: MeetingBinding[]) {
  const source = listedMeeting(device, jobs, listJobId, meetingId)
  const projects = importProjects(directory)
  const project = projects.find(p => p.id === projectId)
  const options = meetingOptions(source, device.id, projects, bindings, projectId)
  const allowed = scope === 'SERIES' ? options.canBindSeries : scope === 'OCCURRENCE' && options.canBindOccurrence
  if (!project || !allowed) {
    throw new Error('无法绑定该会议，请刷新后核对项目和绑定范围。')
  }
  return { listJobId, meetingId, projectId, unitId: project.unitId, scope, confirmed: true }
}

export function importCommand(device: DesktopDevice, jobs: DesktopJob[], directory: Directory,
  listJobId: string, meetingId: string, projectId: string, consent: boolean, allowModel: boolean,
  bindings: MeetingBinding[] = [], reviewedBindingId = '') {
  const source = listedMeeting(device, jobs, listJobId, meetingId)
  const projects = importProjects(directory)
  const project = projects.find(p => p.id === projectId)
  if (!project) throw new Error('请选择你管理的启用中项目。')
  if (!canUse(device, 'IMPORT') || (source.bindingId || '') !== reviewedBindingId
    || !meetingOptions(source, device.id, projects, bindings, projectId).canImport) {
    throw new Error('会议绑定或权限已变更，请重新核对会议和项目。')
  }
  if (!consent) throw new Error('请先确认导入授权。')
  return { kind: 'IMPORT', listJobId, meetingId, projectId, unitId: project.unitId, consent, allowModel, confirmed: true,
    ...(reviewedBindingId ? { bindingId: reviewedBindingId } : {}) }
}

// The review belongs to one specific desktop. Never substitute an alias or a newly selected device.
export function sendCommand(device: DesktopDevice, preview: MessagePreview) {
  const { target, text } = preview
  if (!canUse(device, 'SEND') || device.id !== preview.deviceId || device.fingerprint !== preview.fingerprint
    || !target || !device.targets.includes(target)) throw new Error('设备或接收对象已变更，请重新核对。')
  if (!text.trim() || text.length > 2000 || text.includes('\0')) throw new Error('请填写 1 至 2000 字的消息。')
  return { kind: 'SEND', target, text, confirmed: true }
}
