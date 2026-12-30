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
export interface ProjectPlan {
  description: string
  projectType: string
  priority: string
  riskNotes: string
  acceptance: string
  unitIds: string[]
}
export interface Project {
  plan?: ProjectPlan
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
  plannedStartAt?: string
  referenceType?: string
  referenceId?: string
  criteria?: string
  meetingId?: string
  segmentId?: string
  requestId?: string
  confirmed?: boolean
}
export interface Task extends Required<Omit<TaskInput, 'confirmed' | 'requestId' | 'dueAt' | 'plannedStartAt' | 'referenceType' | 'referenceId'>> {
  plannedStartAt?: string
  sourceId?: string
  id: string
  creator: string
  status: string
  progress: number
  version: number
  dueAt?: string
  requestedDueAt?: string
  transferPending?: boolean
  delegatedReview?: boolean
  createdAt: string
  updatedAt: string
  lastNote: string
  risks: string[]
  actions: string[]
  sourceType: string
}
export interface Activity {
  plannedStartAt?: string
  criteria?: string
  attachment?: Attachment | null
  attachments?: Attachment[] | null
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
  source?: {speaker: string; at: string; text: string; segmentId: string; meetingId: string
    verifiedSpeaker?: string; authorizingHost?: string; speakerLine?: number; grantVersion?: number}
}
export interface Group {
  formal: number
  progressSum: number
  dimension: 'unit' | 'project' | 'owner'
  unitId: string
  projectId: string
  owner: string
  total: number
  accepted: number
  risk: number
}

type ProgressTotals = Pick<Group, 'formal' | 'accepted' | 'progressSum'>

export function executionProgress(group?: Pick<Group, 'formal' | 'progressSum'>) {
  return group?.formal && Number.isFinite(group.progressSum) ? Math.round(group.progressSum / group.formal) : null
}

export function progressTotals(groups: Group[]): ProgressTotals {
  const totals = { formal: 0, accepted: 0, progressSum: 0 }
  // Every task belongs to exactly one project bucket, including the empty project.
  // Department rows overlap because each already includes all descendants.
  for (const group of groups) {
    if (group.dimension !== 'project') continue
    totals.formal += group.formal
    totals.accepted += group.accepted
    totals.progressSum += group.progressSum
  }
  return totals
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
export interface AgendaEntry {
  title: string
  start: string
  end?: string | null
  meetingId?: string
  source: string
}
export interface MeetingResult {
  topic?: string
  label: string
  zone: string
  start: string
  end: string
  deviceDay: string
  next: boolean
  items: AgendaEntry[]
  truncated: boolean
  related?: string
}
export interface Brief extends TaskScope {
  report?: import('./workReport').WorkReport
  projects?: { items: { id: string; name: string; connected: boolean }[]; personalLookup: boolean }
  meetings?: MeetingResult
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
