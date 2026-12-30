import { scheduleLocal, scheduleTime } from '../domain/scheduling.ts'
import type { Directory, Task } from './types'
import { indexUnits } from './directory.ts'
import { outputCommand, type OutputChoice } from './personalEvidence.ts'

export const timeZone = Intl.DateTimeFormat().resolvedOptions().timeZone
export const toLocal = (value?: string) => value ? scheduleLocal(value, timeZone) : ''
export const toInstant = (value: string) => value ? scheduleTime(value, timeZone) : undefined
export const message = (error: unknown) => error instanceof Error ? error.message : '操作暂时未完成，请稍后再试'

export function evidenceLink(raw: string) {
  try {
    const url = new URL(raw)
    return ['https:', 'http:'].includes(url.protocol) && !url.username && !url.password ? url.href : ''
  } catch {
    return ''
  }
}

export function person(directory: Directory, username?: string) {
  if (!username) return '待分配'
  const member = directory.members.find(m => m.username === username)
  return member?.displayName || username
}

export function unitPath(directory: Directory, id: string) {
  return indexUnits(directory.units, []).labels.get(id) || directory.tenant.name
}

export function defaultScope(directory: Directory, actor: string, unit = '', project = '') {
  const all = ['ADMIN', 'LEADER'].includes(directory.tenant.role)
  const myUnit = directory.members.find(m => m.username === actor)?.unitId || ''
  let projectId = all || directory.managedProjects.includes(project) ? project : ''
  if (!all && !directory.managedUnits.length && !projectId) projectId = directory.managedProjects[0] || ''
  const unitId = directory.projects.find(p => p.id === projectId)?.unitId
    ?? (all ? unit : [unit, myUnit].find(id => directory.managedUnits.includes(id)) || directory.managedUnits[0] || '')
  return { projectId, unitId }
}

export function inScope(directory: Directory, unitId: string, projectId: string) {
  const project = directory.projects.find(p => p.id === projectId)
  const roster = project ? new Set([project.owner, ...project.memberIds])
    : indexUnits(directory.units, directory.members).roster.get(unitId)
  return directory.members.filter(m => m.enabled && m.accountEnabled !== false && roster?.has(m.username))
}

export function reviewersInScope(directory: Directory, unitId: string, projectId: string, people = inScope(directory, unitId, projectId)) {
  const eligible = new Set(people.map(m => m.username))
  const chain = indexUnits(directory.units, []).rows.find(u => u.id === unitId)?.ancestors || []
  const ancestors = new Set([...chain, unitId])
  return directory.members.filter(m => m.enabled && m.accountEnabled !== false && (
    eligible.has(m.username) || ['ADMIN', 'LEADER'].includes(m.role) || (m.role === 'MANAGER' && ancestors.has(m.unitId))
  ))
}

export const actionLabels: Record<string, string> = {
  HANDOVER: '交接验收与协作', CREATE: '创建任务', DRAFT: '保存草稿', CONFIRM: '确认任务', ASSIGN: '指派负责人',
  REQUEST_TRANSFER: '申请转派', WITHDRAW_TRANSFER: '撤回转派申请', APPROVE_TRANSFER: '同意并转派', DENY_TRANSFER: '拒绝转派',
  CLAIM: '认领任务', REJECT: '拒绝认领', PROGRESS: '更新进展', BLOCK: '上报阻塞', GUIDANCE: '协调意见',
  RESUME: '解除阻塞', EXTEND: '申请延期', APPROVE_EXTENSION: '同意延期', DENY_EXTENSION: '拒绝延期',
  SUBMIT: '提交验收', RETURN: '退回修改', ACCEPT: '验收通过', CANCEL: '取消任务', REMIND: '提醒跟进',
}

export function needsReason(action: string, owner: string) {
  return ['BLOCK', 'REJECT', 'RETURN', 'CANCEL', 'EXTEND', 'DENY_EXTENSION', 'HANDOVER', 'DENY_TRANSFER', 'REQUEST_TRANSFER'].includes(action)
    || (action === 'ASSIGN' && !!owner)
}

export function newAction(progress: number) {
  return { reason: '', owner: '', reviewer: '', collaborators: [] as string[], progress, note: '', nextStep: '', eta: '', dueAt: '', evidenceUrl: '', noEvidenceReason: '' }
}

// Keep in sync with TaskRules. Never reinterpret ratios in source data as task progress.
export function inconsistentProgress(note: string, value: number) {
  const declared = /(?:^|[，,。；;\s])(?:当前|目前)?(?:进展|进度|任务进度|完成度|已完成|已经完成)(?:为|达到)?\s*[：:]?\s*(100|[0-9]{1,2})\s*[%％](?!\s*(?:[-~–到至]|以下|以上|左右))/gu
  for (const line of note.trim().split(/\r\n?|\n/u)) {
    if (line.startsWith('〔v') && line.includes(' · 第')) continue
    for (const stated of line.matchAll(declared)) {
      const percent = Number(stated[1])
      if (percent !== value) return percent
    }
  }
}

// Keep confirmation tied to the reviewed version. Never resubmit a changed task silently.
export function actionBody(action: string, task: Pick<Task, 'version' | 'owner' | 'reviewer' | 'dueAt'> & { status?: string; progress?: number }, fields: ReturnType<typeof newAction>, output?: OutputChoice) {
  if (!Object.hasOwn(actionLabels, action) || ['CONFIRM', 'CREATE', 'DRAFT'].includes(action)) throw new Error('请选择可用操作')
  const { reason, note, nextStep, eta, progress, owner, dueAt, noEvidenceReason } = fields
  const input: Record<string, unknown> = { action, version: task.version, confirmed: true }
  if (action === 'GUIDANCE') {
    const guidance = note.trim()
    if (!guidance || guidance.length > 2000 || guidance.includes('\0')) throw new Error('请填写 1 至 2000 字的协调意见')
    input.note = guidance
    return input
  }
  if (needsReason(action, task.owner) && !reason.trim()) throw new Error('请填写原因')
  if (reason.trim() && action !== 'PROGRESS') input.reason = reason.trim()
  if (action === 'ASSIGN' || action === 'APPROVE_TRANSFER') {
    if (!owner || (owner === task.owner && task.status !== 'REJECTED_CLAIM')) throw new Error('请选择新的负责人')
    if (owner === task.reviewer) throw new Error('负责人和验收人需要由不同成员担任')
    input.owner = owner
  }
  if (action === 'HANDOVER') {
    const { reviewer, collaborators } = fields
    if (!reviewer || reviewer === task.owner) throw new Error('请选择独立的验收人')
    if (collaborators.some(id => !id || id === task.owner || id === reviewer)) throw new Error('负责人、验收人与协作人不可重复')
    if (new Set(collaborators).size !== collaborators.length || collaborators.length > 30) throw new Error('最多选择 30 位不同的协作人')
    Object.assign(input, { reviewer, collaborators: [...collaborators] })
  }
  if (action === 'EXTEND') {
    const instant = toInstant(dueAt)
    if (!instant || (task.dueAt && Date.parse(instant) <= Date.parse(task.dueAt))) throw new Error('新期限需晚于原截止时间')
    input.dueAt = instant
  }
  if (['PROGRESS', 'SUBMIT'].includes(action) && !note.trim()) throw new Error('请填写本次完成情况')
  if (note.trim()) input.note = note.trim()
  if (action === 'PROGRESS') {
    if (!Number.isInteger(progress) || progress < 0 || progress > 100) throw new Error('进展应为 0 至 100 的整数')
    if (inconsistentProgress(note, progress) != null) throw new Error('说明与填写的进度不一致，请核对后再提交')
    if (task.progress != null && progress < task.progress) {
      if (!reason.trim()) throw new Error('请填写下调原因')
      input.reason = reason.trim()
    }
    Object.assign(input, { progress, nextStep: nextStep.trim(), eta: toInstant(eta) })
  }
  if (output) {
    // The user selected a snapshot in place of the URL. Never forward a previous link or waiver.
    input.output = outputCommand(action, output)
  } else if (['PROGRESS', 'SUBMIT', 'ACCEPT', 'RETURN'].includes(action) && fields.evidenceUrl.trim()) {
    const url = evidenceLink(fields.evidenceUrl)
    if (!url || url.length > 1800) throw new Error('请使用有效的 HTTP 或 HTTPS 成果链接，不要包含账号密码')
    input.evidenceUrl = url
  } else if (action === 'SUBMIT') {
    if (!noEvidenceReason.trim()) throw new Error('请添加成果链接，或说明为何无需交付物')
    input.noEvidenceReason = noEvidenceReason.trim()
  }
  return input
}

export const transcriptTypes = ['txt', 'md', 'srt', 'vtt']
export const recordingTypes = ['mp3', 'wav', 'm4a', 'mp4', 'mov', 'mkv']
export function validateAttachment(file: Pick<File, 'name' | 'size'>) {
  const ext = file.name.split('.').pop()?.toLowerCase() || ''
  const recording = recordingTypes.includes(ext)
  if (!recording && !transcriptTypes.includes(ext)) throw new Error('不支持该文件格式，请上传转写文本或录音')
  const limit = recording ? 100 : 1
  if (file.size > limit * 1024 * 1024) throw new Error(`文件不能超过 ${limit} MiB`)
  if (!file.size) throw new Error('文件内容为空')
  return recording
}

// Pick only an explicit, unique percentage. Never infer completion from prose.
export function progressHint(text: string) {
  const values = new Set([...text.matchAll(/(?:^|[^\d.+-])(100|[0-9]{1,2})\s*[%％]/g)].map(m => Number(m[1])))
  return values.size === 1 ? [...values][0] : undefined
}

export function nextActions(task: Pick<Task, 'actions' | 'status' | 'owner'>) {
  const ordering = ['APPROVE_TRANSFER', 'DENY_TRANSFER', 'CLAIM', 'CONFIRM', 'PROGRESS', 'SUBMIT', 'ACCEPT', 'RETURN', 'RESUME', 'GUIDANCE', 'APPROVE_EXTENSION',
    'DENY_EXTENSION', 'REJECT', 'REMIND', 'ASSIGN', 'EXTEND', 'BLOCK', 'REQUEST_TRANSFER', 'WITHDRAW_TRANSFER', 'HANDOVER', 'CANCEL']
  return ordering.filter(action => task.actions.includes(action))
}
