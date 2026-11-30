import type { AgentWork, FixedWorkState, Project, WorkspaceResource, SpreadsheetPreview } from './client'
export type WorkGrant = { username: string; permission: 'RUN' | 'VIEW' }
export type WorkShareLink = { id: string; projectId: string; projectName: string; sessionId: string; title: string; permission: string; sharedBy: string }
export type WorkShareState = { id: string; viewer: string; inputResourceId: string; project: Project; work: AgentWork; fixed: FixedWorkState; resources: WorkspaceResource[]; permission: string; grants: WorkGrant[]; outdated: boolean }
export type WorkConversationTurn = { id: string; text: string; reply: string; intent: string; status: 'PENDING' | 'DONE' | 'FAILED'; runId: string; createdAt: string }
async function request<T>(path: string, method = 'GET', body?: unknown): Promise<T> {
  const response = await fetch('/api' + path, { method, credentials: 'same-origin', headers: body ? { 'Content-Type': 'application/json' } : {}, body: body ? JSON.stringify(body) : undefined })
  if (response.status === 401) window.dispatchEvent(new Event('finflow:unauthorized'))
  if (!response.ok) { const error = await response.json().catch(() => ({})); throw new Error(error.message || `请求失败（${response.status}）`) }
  const text = await response.text(); return (text ? JSON.parse(text) : undefined) as T
}
export const workSharing = {
  application: (project: string, session: string) => request<WorkShareState>(`/projects/${project}/works/${session}/application`, 'POST'),
  list: () => request<WorkShareLink[]>('/work-shares'),
  state: (id: string) => request<WorkShareState>(`/work-shares/${id}`),
  publish: (project: string, session: string, body: { definitionId: string; inputResourceId: string; grants: WorkGrant[] }) => request<WorkShareState>(`/projects/${project}/works/${session}/share`, 'PUT', body),
  repeat: (id: string, requestId: string) => request(`/work-shares/${id}/runs/repeat`, 'POST', { requestId }),
  submit: (id: string, text: string, requestId: string) => request(`/work-shares/${id}/runs`, 'POST', { text, requestId }),
  messages: (id: string) => request<WorkConversationTurn[]>(`/work-shares/${id}/messages`),
  converse: (id: string, text: string, requestId: string) => request<WorkConversationTurn>(`/work-shares/${id}/messages`, 'POST', { text, requestId }),
  resume: (id: string, run: string, requestId: string) => request(`/work-shares/${id}/runs/${run}/resume`, 'POST', { requestId }),
  cancel: (id: string, run: string) => request(`/work-shares/${id}/runs/${run}/cancel`, 'POST'),
  details: (id: string, run: string) => request<any>(`/work-shares/${id}/runs/${run}/details`),
  office: (share: string, resource: string, version?: number) => request<import('./client').OfficeSession>(`/work-shares/${share}/resources/${resource}/office${version ? `?version=${version}` : ''}`, 'POST'),
  document: (share: string, resource: string, version?: number) => request<any>(`/work-shares/${share}/resources/${resource}/native${version ? '?version=' + version : ''}`),
  spreadsheet: (share: string, resource: string, sheet?: string, cursor?: string, version?: number) => request<SpreadsheetPreview>(`/work-shares/${share}/resources/${resource}/spreadsheet?${new URLSearchParams({ ...(version ? { version: String(version) } : {}), ...(sheet ? { sheet } : {}), ...(cursor ? { cursor } : {}) })}`),
  download: (share: string, resource: string, version?: number) => `/api/work-shares/${share}/resources/${resource}/download${version ? '?version=' + version : ''}`,
}
