import type { Attachment } from './personalEvidence'

export type Role = 'ADMIN' | 'LEADER' | 'MANAGER' | 'MEMBER'
export interface Tenant {
  id: string
  name: string
  role: Role
}
export interface Unit {
  version: number
  id: string
  name: string
  parentId: string
  kind: 'DEPARTMENT' | 'TEAM'
}
export interface Member {
  version: number
  username: string
  displayName: string
  role: Role
  unitId: string
  position: string
  skills: string[]
  manager: string
  teamIds: string[]
  enabled: boolean
  accountEnabled?: boolean
}
export interface Milestone {
  name: string
  dueAt: string
  completed: boolean
}
export interface Project {
  version: number
  id: string
  name: string
  unitId: string
  owner: string
  goal: string
  status: string
  memberIds: string[]
  startAt?: string
  dueAt?: string
  milestones: Milestone[]
  plannedProgress: number
}
export interface Directory {
  tenant: Tenant
  units: Unit[]
  members: Member[]
  projects: Project[]
  managedUnits: string[]
  managedProjects: string[]
}
export interface TaskInput {
  title: string
  description?: string
  unitId: string
  projectId?: string
  parentId?: string
  dependencyIds?: string[]
  owner?: string
  reviewer?: string
  collaborators?: string[]
  priority?: string
  dueAt?: string
  criteria?: string
  meetingId?: string
  segmentId?: string
  requestId?: string
  confirmed?: boolean
}
export interface Task extends Required<Omit<TaskInput, 'confirmed' | 'requestId' | 'dueAt'>> {
  id: string
  creator: string
  status: string
  progress: number
  version: number
  dueAt?: string
  requestedDueAt?: string
  createdAt: string
  updatedAt: string
  lastNote: string
  risks: string[]
  actions: string[]
  sourceType: string
}
export interface Activity {
  attachment?: Attachment | null
  version: number
  requestedDueAt?: string
  action: string
  actor: string
  createdAt: string
  fromStatus: string
  toStatus: string
  reason: string
  note: string
  progress?: number
  nextStep: string
  eta?: string
  evidenceUrl: string
  noEvidenceReason: string
  owner: string
  dueAt?: string
}
export interface RelatedTask {
  id: string
  title: string
  status: string
}
export interface TaskDetail {
  parent?: RelatedTask
  children?: RelatedTask[]
  dependencies?: RelatedTask[]
  task: Task
  history: Activity[]
  source?: {speaker: string; at: string; text: string; segmentId: string; meetingId: string}
}
export interface Group {
  formal: number
  dimension: 'unit' | 'project' | 'owner'
  unitId: string
  projectId: string
  owner: string
  total: number
  accepted: number
  risk: number
}
export interface TaskPage {
  items: Task[]
  total: number
  counts: Record<string, number>
  asOf: string
  groups: Group[]
}
export interface TaskScope {
  unitId?: string
  projectId?: string
  owner?: string
}
export interface Brief extends TaskScope {
  answer: string
  asOf: string
  filter: string
  sources: Task[]
  method: string
}
export interface Notice {
  id: string
  kind: string
  aggregateId: string
  action: string
  actor: string
  createdAt: string
  read: boolean
  title: string
}
export interface NoticePage {
  items: Notice[]
  total: number
  unread: number
}
