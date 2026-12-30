import type { WeTaskItem } from './weTaskInbox'
import type { CrewFile, CrewRun } from '../domain/agentCrewRun'
import { crewArtifacts, finalOutput, reviewedManifest } from '../domain/agentCrewRun.ts'

export const workActions = {
  CLAIM: '认领', PROGRESS: '更新进度', SUBMIT: '提交成果', BLOCK: '反馈阻塞', RESUME: '恢复处理',
} as const
export type WorkAction = keyof typeof workActions
export type WorkStatus = {
  id: string
  version: number
  remoteVersion: number
  action: WorkAction
  state: 'NONE' | 'QUEUED' | 'LEASED' | 'UNCERTAIN' | 'VERIFYING' | 'SENT' | 'FAILED' | 'CONFLICT' | 'REVOKED'
  updatedAt: string
}
export type WorkArtifact = { sessionId: string; runId: string; version: number; name: string; files?: CrewFile[] }
export type WorkEdit = {
  version: number
  action: WorkAction
  note: string
  progress?: number | ''
  artifact?: WorkArtifact
  file?: File
}

export function workIdentity({ tenantId, projectKey, externalId }: WeTaskItem) {
  return { tenantId, projectKey, externalId }
}

export function workKey(item: WeTaskItem) {
  return JSON.stringify(workIdentity(item))
}

export function workVersion(item: WeTaskItem) {
  // A version from the employee's site-wide index is for display only.
  return item.tenantId !== 'personal' && Number.isSafeInteger(item.version) && item.version > 0
}

// Only offer actions explicitly authorized by this snapshot. Localized WeTask labels
// and previously successful operations cannot be used to infer permissions.
export function allowedWork(item: WeTaskItem) {
  return workVersion(item) ? (Object.keys(workActions) as WorkAction[]).filter(key => item.actions?.includes(key)) : []
}

export function pendingWork(state: WorkStatus['state']) {
  return ['QUEUED', 'LEASED', 'VERIFYING', 'UNCERTAIN'].includes(state)
}

export function awaitingSource(item: WeTaskItem, status: WorkStatus) {
  return status.state === 'SENT' && status.remoteVersion > item.version
}

export function workLocked(item: WeTaskItem, status?: WorkStatus, refreshedAt?: string | null) {
  if (!status || pendingWork(status.state) || awaitingSource(item, status)) return true
  if (status.state === 'CONFLICT' && item.version <= status.version) return true
  // A renewed grant may leave the task version unchanged. Require a fresh authorized
  // snapshot before offering a new write, without trapping the user behind a stale denial.
  if (status.state === 'REVOKED' && item.version <= status.version)
    return !refreshedAt || !(Date.parse(refreshedAt) > Date.parse(status.updatedAt))
  return !['NONE', 'FAILED', 'SENT', 'CONFLICT', 'REVOKED'].includes(status.state)
}

export function workFeedback(item: WeTaskItem, status: WorkStatus) {
  const subject = workActions[status.action] || '操作'
  switch (status.state) {
    case 'NONE': return ''
    case 'QUEUED': return subject + '已保存，等待同步到 WeTask。'
    case 'LEASED': return '正在同步到 WeTask…'
    case 'VERIFYING': case 'UNCERTAIN': return '正在核对 WeTask 回执，请勿重复提交。'
    case 'SENT': return subject + '已同步到 WeTask。' + (awaitingSource(item, status) ? '正在获取最新工单…' : '')
    case 'CONFLICT': return item.version <= status.version ? '工单已变更，请刷新后核对。' : '上次更新与 WeTask 冲突，请核对最新工单。'
    case 'REVOKED': return '上次操作授权失效，请核对本人 WeTask 账号和工单权限。'
    case 'FAILED': return subject + '未同步，请检查权限及工单状态后重试。'
    default: return '暂时无法核对同步状态，请刷新。'
  }
}

export function workFileIssue(file: Pick<File, 'name' | 'size'>) {
  if (file.name.length > 240 || file.name.lastIndexOf('.') < 1 || /[/\\]/.test(file.name)) return '请核对文件名，最长 240 个字符。'
  if (!/\.(pdf|csv|docx|xlsx|pptx)$/i.test(file.name)) return '请选用 PDF、CSV、DOCX、XLSX 或 PPTX 文件。'
  if (file.size <= 0 || file.size > 20 * 1024 * 1024) return '文件不能为空，且不能超过 20 MB。'
  return ''
}

export function selectedArtifact(sessionId: string, run: CrewRun): WorkArtifact | undefined {
  const output = run.work?.output
  if (!sessionId || !run.id || run.status !== 'SUCCEEDED' || !output || run.work?.target || !run.work?.wetaskVersion) return
  const files = crewArtifacts(run.work)
  const file = files[0]
  if (!file || run.work.submitted) return
  return { sessionId, runId: run.id, name: file.name, version: output.version, ...(files.length > 1 && { files }) }
}

// Pin the exact review supplied by the inbox. A later manual run in the same session
// must never replace the version currently on screen.
export function automaticReview(item: WeTaskItem, run: CrewRun) {
  const auto = item.automation
  if (auto?.state !== 'REVIEW' || !auto.sessionId || !auto.runId || run.id !== auto.runId ||
      !workVersion(item) || !run.work?.wetaskVersion || run.work.wetaskVersion > item.version ||
      run.work.submitted || run.work.report || run.work.source || run.work.sources?.length) return
  const files = crewArtifacts(run.work)
  if (auto.format && (typeof auto.format !== 'string' || auto.format.toLowerCase() !== files[0]?.format)) return
  if (auto.formats?.length && (!Array.isArray(auto.formats) || auto.formats.length !== files.length ||
      auto.formats.some((format, index) => typeof format !== 'string' || format.toLowerCase() !== files[index]?.format))) return
  const file = selectedArtifact(auto.sessionId, run)
  const text = finalOutput(run)
  if (!file || !file.name || !Number.isSafeInteger(file.version) || file.version < 1 || !text) return
  return { text, file, files }
}

export function takeOverCommand(item: WeTaskItem) {
  if (!workVersion(item) || !item.automation || !['ROUTING', 'GATHERING', 'QUEUED', 'RUNNING', 'REVIEW'].includes(item.automation.state)) return
  return { ...workIdentity(item), version: item.version, confirmed: true }
}

export function retryAutomationCommand(item: WeTaskItem) {
  if (!workVersion(item) || item.automation?.state !== 'MANUAL' || item.automation.retryable !== true ||
      item.automation.runId || !item.actions?.includes('PROGRESS') || !item.actions.includes('SUBMIT')) return
  return { ...workIdentity(item), version: item.version, confirmed: true }
}

// Bind the edit to what was shown. Never include the private model context,
// other project data, downloaded path or unselected attachments.
export function workCommand(item: WeTaskItem, edit: WorkEdit) {
  if (edit.version !== item.version || !allowedWork(item).includes(edit.action)) return
  const note = edit.note.trim()
  if (edit.note.length > 4000 || note.includes('\0') || (edit.action === 'BLOCK' && !note)) return
  const { action, progress, artifact, file } = edit
  const manifest = artifact?.files ? reviewedManifest(artifact.files) : {}
  if (!manifest || (artifact?.files && (artifact.files.length < 2 || artifact.files[0]?.name !== artifact.name ||
      artifact.files[0]?.version !== artifact.version))) return
  if (action === 'PROGRESS' && (typeof progress !== 'number' || !Number.isInteger(progress) || progress < 0 || progress > 100)) return
  if (action === 'SUBMIT') {
    if (!note && !artifact && !file || file && (artifact || workFileIssue(file))) return
    if (artifact && (!artifact.sessionId || !artifact.runId)) return
    const review = item.automation
    if (review?.state === 'REVIEW') {
      if (!artifact || artifact.runId !== review.runId || artifact.sessionId !== review.sessionId) return
      if (review.formats?.length && (review.formats.length !== (artifact.files?.length ?? 1) ||
          artifact.files?.some((file, i) => file.format !== review.formats?.[i]))) return
    }
  } else if (artifact || file) return
  return {
    ...workIdentity(item), version: item.version, action, confirmed: true,
    ...(note && { note }),
    ...(action === 'PROGRESS' && { progress }),
    ...(artifact && { sessionId: artifact.sessionId, runId: artifact.runId, ...manifest }),
  }
}

// A server that only supports one attachment must reject a batch, never
// silently accept the first file via the historical endpoint.
export function workActionPath(command: NonNullable<ReturnType<typeof workCommand>>) {
  return command.reviewedArtifacts ? '/actions/files' : '/actions'
}

export function workBody(command: object, requestId: string, file?: File) {
  const data = JSON.stringify({ ...command, requestId })
  if (!file) return data
  const form = new FormData()
  form.append('command', new Blob([data], { type: 'application/json' }))
  form.append('file', file)
  return form
}

// File identity is significant even if two picks have the same name and size.
export function pendingWorkRequest(createId: () => string) {
  let last: { signature: string; file?: File; id: string } | undefined
  return {
    id(command: object, file?: File) {
      const signature = JSON.stringify(command)
      if (!last || signature !== last.signature || file !== last.file) last = { signature, file, id: createId() }
      return last.id
    },
    clear() { last = undefined },
  }
}
