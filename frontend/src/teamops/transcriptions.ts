import { request } from '../api/client'
import { get, write } from './api'
import { timeZone } from './formSupport'
import type { meetingApi } from './meetingApi'

export type RecordingStatus = {
  id: string; title: string; state: 'UPLOADING' | 'QUEUED' | 'RUNNING' | 'RETRY' | 'PAUSED'
  seconds: number; attempt: number; nextAttempt?: string; expiresAt: string
}

export function uploadRecording(tenant: string, data: Parameters<typeof meetingApi.capture>[1], file: File) {
  const form = new FormData()
  form.append('file', file)
  form.append('request', JSON.stringify({ ...data, timeZone }))
  return request<{ id: string }>('/api/teamops/' + encodeURIComponent(tenant) + '/transcriptions',
    { method: 'POST', body: form }, 1_200_000)
}

export const listRecordings = (tenant: string) => get<RecordingStatus[]>(tenant, '/transcriptions')
export const changeRecording = (tenant: string, id: string, action: 'resume' | 'cancel') =>
  write<void>(tenant, '/transcriptions/' + encodeURIComponent(id) + '/' + action, {})
