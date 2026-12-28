import type { WorkspaceResource } from '../api/client'
import type { Task } from './types'
import { deliverableFile } from '../domain/deliverableFile.ts'

export type Attachment = {
  name: string; format: string; version: number; sizeBytes: number; checksum: string
}
export type PersonalOutput = Attachment & {
  projectId: string; projectName: string; resourceId: string
}
export type OutputChoice = Pick<PersonalOutput, 'projectId' | 'resourceId' | 'version' | 'checksum'> & { consent: boolean }

export function canAssist(task: Pick<Task, 'status' | 'owner' | 'collaborators'>, actor: string) {
  return (task.owner === actor || task.collaborators.includes(actor))
    && ['IN_PROGRESS', 'RETURNED_FOR_REVISION', 'BLOCKED'].includes(task.status)
}

export function personalTaskPath(tenant: string, task: string) {
  return '#/personal?tenant=' + encodeURIComponent(tenant) + '&task=' + encodeURIComponent(task)
}

// Both the personal workspace and the task-specific endpoint must authorize this exact version.
export function eligibleOutputs(projectId: string, workspace: WorkspaceResource[], outputs: PersonalOutput[]) {
  const visible = new Map(workspace.filter(r => r.projectId === projectId && r.status === 'READY'
    && r.resourceType === 'DELIVERABLE' && r.group === 'OUTPUT').map(r => [r.id, r.currentVersion]))
  return outputs.filter(item => item.projectId === projectId && visible.get(item.resourceId) === item.version
    && Number.isSafeInteger(item.version) && item.version > 0 && item.checksum && item.sizeBytes > 0
    && item.sizeBytes <= 10 * 1024 * 1024 && ['pdf', 'pptx', 'xlsx', 'docx', 'csv'].includes(item.format.toLowerCase()))
}

export function outputCommand(action: string, choice: OutputChoice) {
  if (!['PROGRESS', 'SUBMIT'].includes(action)) throw new Error('仅更新进展或提交验收时可以附上个人成果')
  if (!choice.consent) throw new Error('请先确认共享此版本')
  const { projectId, resourceId, version, checksum } = choice
  if (!projectId || !resourceId || !Number.isSafeInteger(version) || version < 1 || !checksum) {
    throw new Error('请重新选择有效的个人成果版本')
  }
  return { projectId, resourceId, version, checksum, consent: true }
}

export function evidencePath(tenant: string, task: string, activityVersion: number) {
  if (!tenant || !task || !Number.isSafeInteger(activityVersion) || activityVersion < 1) return ''
  return '/api/teamops/' + encodeURIComponent(tenant) + '/tasks/' + encodeURIComponent(task) + '/evidence/' + activityVersion
}

export function evidenceFiles(tenant: string, task: string,
    event: { version: number; attachment?: Attachment | null; attachments?: Attachment[] | null }) {
  const path = evidencePath(tenant, task, event.version)
  if (!path) return []
  const files = event.attachments?.length ? event.attachments : event.attachment ? [event.attachment] : []
  return files.map((file, index) => ({ file, href: path + (files.length > 1 ? '?index=' + index : '') }))
}

export function attachmentLabel(item: Attachment) {
  const size = item.sizeBytes < 1024 ? item.sizeBytes + ' B' : item.sizeBytes < 1048576
    ? (item.sizeBytes / 1024).toFixed(1) + ' KiB' : (item.sizeBytes / 1048576).toFixed(1) + ' MiB'
  const name = deliverableFile(item.name, item.format)?.name ?? item.name
  return name + ' · 第 ' + item.version + ' 版 · ' + size
}
