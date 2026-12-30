import { request } from '../api/client'
import { get, write } from './api'
import type { MinuteSources } from './minutePresentation'
import type { TaskInput } from './types'
import { timeZone } from './formSupport'

export const minuteLabels = {
  topics: '议题', facts: '已知事实', opinions: '讨论意见',
  decisions: '会议决策', risks: '风险', questions: '待澄清',
}
export type Minutes = Record<keyof typeof minuteLabels, string[]>
export type Segment = { id: string; speaker: string; at: string; text: string }
export type Suggestion = {
  title: string; description: string; owner: string; criteria: string; dueAt?: string
  priority: TaskInput['priority']; segmentId: string; reason: string; createdTaskId?: string; duty?: string
}
export type DraftResult = { mode: 'MODEL' | 'RULES'; warning: string; items: Suggestion[]; minutes: Minutes }
export type MeetingSummary = {
  id: string; title: string; unitId: string; projectId: string; participants: string[]; agenda: string
  heldAt: string; recordingAvailable?: boolean; recordingExpiresAt?: string; host: string; status: 'DRAFT' | 'CONFIRMED'; version: number; createdAt: string; canEdit: boolean
}
export type MeetingMatch = {
  id: string; title: string; owner: string; status: string; version: number; reason: string
}
export type AccessChange = 'TAKE_OVER' | 'PRUNE' | 'DEPUTY'
export type Meeting = MeetingSummary & DraftResult & {
  minuteSources?: MinuteSources
  segments: Segment[]; linkedTasks: Record<string, string>
  matches?: Record<string, MeetingMatch[]>; matchesLimited?: boolean; referenceIds?: Record<string, string>
  reviewReasons?: Record<string, string>
  accessVersion?: number; deputy?: string; deputies?: string[]; canTakeOver?: boolean; inactiveParticipants?: string[]
}
export type MeetingLink = { meetingId: string; segment: Segment; suggestion?: Suggestion }
type Intake = { text: string; unitId: string; projectId: string; allowModel: boolean; requestId: string }
type Capture = Intake & { title: string; participants: string[]; agenda: string; consent: boolean; heldAt?: string }
const base = (tenant: string) => '/api/teamops/' + encodeURIComponent(tenant)

export const meetingApi = {
  intake(tenant: string, data: Intake) {
    return request<DraftResult>(base(tenant) + '/intake', {
      method: 'POST', body: JSON.stringify({ ...data, timeZone, consent: false }),
    }, 180000)
  },
  list: (tenant: string, page: number) => get<{ items: MeetingSummary[]; total: number }>(tenant, '/meetings', { page }),
  revision: (tenant: string, id: string, version: number) =>
    get<{ version: number; minutes: Minutes; minuteSources?: MinuteSources; actor: string; createdAt: string }>(tenant, '/meetings/' + encodeURIComponent(id) + '/versions/' + version),
  recording: (tenant: string, id: string) => base(tenant) + '/meetings/' + encodeURIComponent(id) + '/recording',
  detail: (tenant: string, id: string) => get<Meeting>(tenant, '/meetings/' + encodeURIComponent(id)),
  capture(tenant: string, data: Capture, file?: File) {
    const json = JSON.stringify({ ...data, timeZone })
    if (!file) return request<Meeting>(base(tenant) + '/meetings', { method: 'POST', body: json }, 180000)
    const form = new FormData()
    form.append('file', file)
    form.append('request', json)
    return request<Meeting>(base(tenant) + '/meetings/upload', { method: 'POST', body: form }, 1200000)
  },
  reference(tenant: string, meeting: Meeting, segmentId: string, match?: MeetingMatch) {
    return write<Meeting>(tenant, '/meetings/' + encodeURIComponent(meeting.id) + '/reference', {
      version: meeting.version, segmentId, taskId: match?.id || meeting.linkedTasks[segmentId],
      taskVersion: match?.version ?? 0, releaseId: match ? undefined : meeting.referenceIds?.[segmentId], confirmed: true,
    })
  },
  access(tenant: string, meeting: Meeting, action: AccessChange, deputy: string) {
    return write<Meeting>(tenant, '/meetings/' + encodeURIComponent(meeting.id) + '/access', {
      action, version: meeting.version, accessVersion: meeting.accessVersion ?? 0, deputy,
      inactiveParticipants: action === 'PRUNE' ? meeting.inactiveParticipants : undefined, confirmed: true,
    })
  },
  confirm(tenant: string, meeting: Meeting, minutes: Minutes) {
    return write<Meeting>(tenant, '/meetings/' + encodeURIComponent(meeting.id) + '/confirm', {
      version: meeting.version, minutes, confirmed: true,
    })
  },
}
