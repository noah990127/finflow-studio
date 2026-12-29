import type { WorkspaceResource } from '../api/client'
import { workspaceFile } from './deliverableFile.ts'

export type OfficePerson = { username: string; displayName: string }
export type OfficeSource = {
  kind: 'files' | 'deliverables'
  resourceId: string
  title: string
  version: number
}
export type OfficeRoom = OfficeSource & {
  id: string
  tenant: string
  project: string
  projectName: string
  owner: string
  ownerName: string
  generation: number
  expiresAt: string
  updatedAt: string
  state: 'ACTIVE' | 'CONFLICT' | 'ERROR'
  mine: boolean
  members: OfficePerson[]
}

export function collaborationSource(resource: WorkspaceResource, historical?: number, shareId?: string): OfficeSource | undefined {
  // Only the private, current binary is eligible. Never upgrade a pinned citation,
  // a work-share preview or a generated CSV copy into an edit invitation.
  if (shareId !== undefined || historical !== undefined || !resource.id || resource.currentVersion < 1) return
  const published = resource.resourceType === 'DELIVERABLE'
  if (!published && !['DATA_FILE', 'OFFICE_FILE', 'KNOWLEDGE_FILE'].includes(resource.resourceType)) return
  const title = published ? workspaceFile(resource)?.name : resource.name
  if (!title || !/\.(?:docx|xlsx|pptx)$/i.test(title)) return
  return { kind: published ? 'deliverables' : 'files', resourceId: resource.id, version: resource.currentVersion, title }
}

export function existingRoom(rooms: OfficeRoom[], source?: OfficeSource) {
  return source && rooms.find(r => r.mine && r.kind === source.kind && r.resourceId === source.resourceId)
}

export function inviteBody(source: OfficeSource, tenant: string, project: string, people: OfficePerson[], confirmed: boolean) {
  const recipients = people.map(p => p.username)
  if (!tenant || !project || !confirmed || !people.length || people.length > 20 ||
      recipients.some(name => !name.trim()) || new Set(recipients).size !== people.length) return
  return { kind: source.kind, resourceId: source.resourceId, version: source.version, tenant, project, recipients, confirmed: true }
}

export function roomWarning(room: OfficeRoom, generation?: number) {
  if (room.state === 'CONFLICT') return '原件已被其他操作更新，已停止编辑。协同修改未覆盖新版，请发起人结束本次协同，核对原件后再邀请。'
  if (room.state !== 'ACTIVE') return '上次保存异常，已停止编辑。请先刷新状态，如未恢复，请发起人核对原件版本，结束协同并联系管理员。'
  if (generation !== undefined && generation !== room.generation) return '上一轮编辑已结束。重新进入可加载最新版本。'
  return ''
}

export type SaveRequest = Pick<OfficeRoom, 'version' | 'updatedAt'> & { started: number }
export function saveFeedback(room: OfficeRoom, requested: SaveRequest, now: number) {
  if (room.version > requested.version) return '工作台已收到第 ' + room.version + ' 版，请核对修改。'
  if (room.updatedAt !== requested.updatedAt) return '工作台已收到保存回执，版本未变，请核对修改。'
  if (now - requested.started >= 45000) return '暂未收到保存回执，请刷新状态或重试。'
  return ''
}
