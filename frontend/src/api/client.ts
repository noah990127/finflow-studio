import { uploadWithProgress } from './upload'
import type { OntologyBundle, OntologyPublication, PublicationCommand, PublicationPage } from '../domain/ontology'
import type { TacitState, TacitReply, TacitCommand, TacitReviewPage } from '../domain/tacit'
export type Project = { personalSpace?: boolean; id: string; name: string; description: string; status: string; createdAt: string; updatedAt: string }
export type ExecutionReview = { supportStatus?: string; resolution?: string; id: string; kind: 'VERIFICATION' | 'FEEDBACK'; outcome: string; note: string; actor: string; createdAt: string }
export type AuthUser = { username: string; admin?: boolean; enterprise?: boolean }
export type UserAccount = { username: string; role: string; enterprise?: boolean; enabled: boolean; createdAt: string }
export type Selection = { type: string; resourceId: string; range: string[] }
export type ArtifactRef = { resourceId: string; version: number; role?: 'PRIMARY' | 'SUPPORTING' | 'INTERNAL' }
export type FixedBound = ArtifactRef & { name: string; type: string; deliverables?: FixedBound[] | null; executionRecord?: FixedBound | null }
export type FixedInteraction = { stepId: string; provider: string; taskId: string; promptId: number; status: string; message: string; canFocus: boolean; kind?: string }
export type WorkQuality = { status: 'NOT_CONFIGURED' | 'PENDING' | 'PASSED' | 'FAILED'; checks: Array<{ stepId: string; type: string; passed: boolean; message: string }> }
export type BrowserViewerState = { available: boolean; state?: string; interactive?: boolean; promptId?: number; takeoverRequested?: boolean; canTakeover?: boolean; takeoverMode?: 'verification' | 'fixed'; teaching?: boolean; preparationHandoff?: boolean; humanRecovery?: { reason: string; state: 'WAITING' | 'VERIFYING' }; teachingResult?: { count: number; unsupported: boolean } }
export type BrowserExecutionProgress = { taskId: string; stepId: string; summary: string; remoteViewer?: BrowserViewerState; state?: string; historical?: boolean; completedActions?: number; totalActions?: number; submissionState?: string; verificationState?: string; phases: Array<{ id: string; title: string; status: string; detail?: string; completed: number; total: number }> }
export type ModelUsage = { stage:string; model:string; calls:number; observed:number; input:number; output:number; cached:number; retries:number; retryObserved:number; retryTokens:number }
export type FixedRun = { recoveryAction?: 'VERIFY' | 'RESUME' | 'NONE'; requestId?: string; parentRunId?: string; queuePosition?: number; quality?: WorkQuality; canResume?: boolean; resumeBlockedReason?: string; actor?: string; inputText?: string; shareId?: string; id: string; definitionId: string; status: string; createdAt: string; error: string; snapshot: Record<string, FixedBound>; interaction?: FixedInteraction | null; businessStages?: WorkStage[]; stages: Array<{ id: string; title: string; status: string; inputs: FixedBound[]; output: FixedBound | null; error: string }> }
export type TechnicalArtifact = { part: string; resourceId: string; version: number; hash: string }
export type FixedExecutionDetails = { steps: Record<string, unknown>[]; artifacts: TechnicalArtifact[]; implementationArtifacts: TechnicalArtifact[] }
export type WorkResultContract = { stepId: string; title: string; scope: 'CURRENT' | 'PER_RUN' }
export type WorkflowCapture = { revision: number; state: string; totalStages: number; readyStages: number; updatedAt: string; stages: Array<{ id: string; title: string; goal: string; state: string; businessStatus: string; definitionId: string; stepIds: string[]; sourceTaskId: string; sourceStepId: string; generationId: string; taskState: string }> }
export type FixedWorkState = { capture?: WorkflowCapture | null; definition: { id: string; version: number; hash: string; verified: boolean; createdAt: string; implementation: { title: string; inputGuide?: string; checks?: Array<{ stepId: string; type: string; path?: string; expected?: string }>; steps: Array<{ id: string; title: string; kind: string; code: string; outputName: string; inputs: Array<{ alias: string; resourceId?: string; stepId?: string; previousOutput?: string }> }>; modelSnapshot: Record<string, unknown>; results?: WorkResultContract[]; businessStages?: Array<{ id: string; title: string; goal: string; acceptance: string; stepIds: string[]; outcomes: Array<{ stepId: string; role: string }>; atomicBrowser?: boolean }> } } | null; runs: FixedRun[]; artifacts?: TechnicalArtifact[]; preparation?: { state: string; message: string; sourceTaskId: string; sourceGoal: string } | null }
export type WorkStage = { id: string; title: string; status: string; summary?: string; question?: string; inputs: ArtifactRef[]; outputs: ArtifactRef[] }
export type ManualBrowserVersion = { id:string; title:string; programHash:string; recorderId:string; status:'RECORDED'|'VERIFIED'; stepCount:number; createdAt:string; artifacts:{part:string;resourceId:string;version:number;hash:string}[] }
export type ManualBrowserComponentPayload = { recordId:string; program:Record<string,unknown>; script:string; verified:boolean }
export type AgentWork = { description?: string | null; id: string; sessionId: string; title?: string; goal: string; status: string; resultSummary: string; createdAt: string; stages: WorkStage[]; result: Record<string, unknown> }
export type ArtifactReview = ArtifactRef & { reviewedBy: string; reviewedAt: string }
export type DataConnection = { id: string; projectId: string; name: string; sourceType: string; jdbcUrl: string; username: string; secretRef: string; options: Record<string, string>; status: string; lastTestMessage: string; lastTestedAt?: string }
export type ConnectionPreview = { columns: string[]; rows: string[][]; rowCount: number; truncated: boolean; source: string }
export type DatabaseTable = { catalog: string; schema: string; name: string; description: string; tableType: string; previewQuery: string }
export type DatabaseSchema = { name: string; technicalName: string; tables: DatabaseTable[] }
export type DatabaseCatalog = { schemas: DatabaseSchema[]; tableCount: number; truncated: boolean }
export type ExtractJob = { id: string; name: string; connectionId: string; status: string; rowCount: number; byteCount: number; outputName: string; errorMessage: string; createdAt: string }
export type FileResource = { id: string; projectId: string; name: string; mediaType: string; status: string; currentVersion: number; sizeBytes: number; checksum: string; parseStatus: string; parseMessage: string; updatedAt: string }
export type PasteImportRequest = { name: string; content: string; format: 'AUTO' | 'CSV' | 'TSV' | 'MARKDOWN_TABLE' | 'JSON' | 'TEXT'; sourceAgent: string; sourceQuestion: string; capturedAt?: string; confirmed: boolean }
export type PasteImportPreview = { detectedFormat: string; structured: boolean; columns: string[]; rows: string[][]; rowCount: number; warnings: string[]; rawHash: string; requiresConfirmation: boolean }
export type PasteImportResult = { resource: FileResource; preview: PasteImportPreview }
export type MysteryNodePreview = { title: string; detectedKind: string; understanding: string; inferredIntent: string; outputKind: 'CLEAN_CONTENT' | 'TASK_BRIEF' | 'WORKFLOW_DRAFT' | 'STRUCTURED_DATA' | 'ANALYSIS'; content: string; workSteps: Array<{ title?: string; goal?: string; input?: string; output?: string }>; assumptions: string[]; suggestedNext: string; confidence: number; needsConfirmation: boolean; mode: string }
export type KnowledgeRef = { id: string; resourceId: string; sourceName: string; text: string; location: Record<string, unknown>; score: number }
export type Deliverable = { id: string; name: string; format: string; currentVersion: number; status: string; sizeBytes: number; updatedAt: string }
export type PptSkill = { id: string; name: string; description: string; formats: string[]; theme: string; source: string }
export type AnalysisSkill = { id: string; projectId: string; name: string; description: string; sourceName: string; contentHash: string; createdAt: string; updatedAt: string }
export type SpreadsheetProfile = { file_name: string; format: string; has_macros: boolean; sheets: Array<{ name: string; rows: number; columns: number; formula_count: number; merged_range_count: number }>; warnings: string[] }
export type CsvPreview = { columns: string[]; rows: string[][]; rowOffset: number; nextCursor?: string; hasMore: boolean }
export type SpreadsheetPreview = CsvPreview & { sheets: string[]; sheetName: string; totalRows: number; pageSize: number; totalPages: number }
export type SpreadsheetCsvConversion = { sourceId: string; versionNumber: number; status: 'NOT_STARTED' | 'QUEUED' | 'RUNNING' | 'SUCCEEDED' | 'FAILED'; rowsPerFile: number; processedRows: number; partCount: number; errorMessage: string; parts: Array<{ sequenceNumber: number; name: string; sheetName: string; partNumber: number; rowCount: number; sizeBytes: number }> }
export type PreviewBlock = { type: 'heading' | 'text' | 'table'; text: string; rows: string[][] }
export type PreviewPage = { number: number; title: string; blocks: PreviewBlock[] }
export type ResearchSource = { title: string; url: string; text: string; summary: string; capturedAt: string; embedAllowed: boolean }
export type DocumentPreview = { file_name: string; kind: 'presentation' | 'document' | 'text' | 'research'; title: string; pages: PreviewPage[]; warnings: string[]; research_sources?: ResearchSource[] }
export type PlanStep = { id: string; order: number; tool: string; mode: string; title: string; description: string; arguments: Record<string, unknown>; risk: 'READ_ONLY' | 'DRAFT_ONLY' | 'CREATE_VERSION' | 'DESTRUCTIVE_OR_EXTERNAL'; requiresConfirmation: boolean; status: string }
export type Plan = { id: string; sessionId: string; goal: string; summary: string; version: number; planHash: string; risk: string; status: string; affectedResources: string[]; steps: PlanStep[]; expiresAt: string }
export type ContextSnapshot = { id: string; projectId: string; page: string; selection?: Selection; allowedResourceIds: string[]; resourceVersions: Record<string, number>; contextHash: string; expiresAt: string }
export type Run = { id: string; sessionId: string; planId: string; status: string; currentStep: number; resultSummary: string; createdAt: string; startedAt?: string; finishedAt?: string; result: Record<string, unknown> }
export type MessageResponse = { sessionId: string; assistantMessage: string; context: ContextSnapshot; plan: Plan | null; run?: Run }
export type AssistantEvent = { eventId: string; eventSeq: number; sessionId: string; runId?: string; type: string; payload: Record<string, unknown>; createdAt: string }
export type AssistantMessage = { id: string; role: 'USER' | 'ASSISTANT' | 'SYSTEM'; content: string; modelName?: string; traceId: string; createdAt: string }
export type AssistantSession = { id: string; projectId: string; title: string; status: string; createdAt: string; updatedAt: string }
export type AgentModelSettings = { mode: 'DEFAULT' | 'CUSTOM' | 'CODEX' | 'OPENCODE'; baseUrl: string; model: string; hasKey: boolean }
export type AgentModelUpdate = { mode: 'DEFAULT' | 'CUSTOM' | 'CODEX' | 'OPENCODE'; baseUrl?: string; model?: string; apiKey?: string }
export type WorkflowNodeType = 'RESOURCE' | 'ACQUIRE' | 'PROCESS' | 'MYSTERY' | 'AGENT_TASK' | 'TOOL' | 'CONTROL' | 'SUB_WORKFLOW' | 'OUTPUT' | 'FILE_INPUT' | 'LINK_INPUT' | 'DATASET_INPUT' | 'DATA_EXTRACT' | 'DATA_TRANSFORM' | 'SPREADSHEET_TRANSFORM' | 'REF_SEARCH' | 'AI_ANALYSIS' | 'REVIEW' | 'DELIVERABLE'
export type WorkflowNode = { id: string; type: WorkflowNodeType; name: string; x: number; y: number; config: Record<string, unknown> }
export type WorkflowEdge = { id: string; source: string; target: string }
export type WorkflowSchedule = { frequency: 'HOURLY' | 'DAILY' | 'WEEKLY' | 'MONTHLY'; time: string; dayOfWeek?: number; dayOfMonth?: number; timezone: string }
export type Workflow = { id: string; projectId: string; name: string; description: string; status: 'DRAFT' | 'READY'; currentVersion: number; nodes: WorkflowNode[]; edges: WorkflowEdge[]; executionMode: 'MANUAL' | 'SCHEDULED'; schedule?: WorkflowSchedule; nextRunAt?: string; createdAt: string; updatedAt: string }
export type WorkflowValidation = { valid: boolean; issues: Array<{ nodeId: string; message: string }>; executionOrder: string[] }
export type WorkflowActivity = { id: string; runId: string; nodeRunId: string; order: number; type: 'PLAN' | 'TOOL_CALL' | 'SUBAGENT' | 'VALIDATION' | 'ARTIFACT' | 'MESSAGE'; capability: string; title: string; status: string; input: Record<string, unknown>; output: Record<string, unknown>; errorMessage: string; startedAt?: string; finishedAt?: string }
export type WorkflowLineageEdge = { id: string; runId: string; nodeRunId?: string; sourceKind: string; sourceRef: string; sourceVersion?: number; targetKind: string; targetRef: string; targetVersion?: number; relation: string; details: Record<string, unknown>; createdAt: string }
export type WorkflowNodeRun = { id: string; nodeId: string; nodeName: string; nodeType: WorkflowNodeType; stepOrder: number; status: string; input: Record<string, unknown>; output: Record<string, unknown>; errorMessage: string; activities: WorkflowActivity[]; startedAt?: string; finishedAt?: string }
export type WorkflowRun = { id: string; workflowId: string; projectId: string; workflowVersion: number; retryOfRunId?: string; triggerType: 'MANUAL' | 'SCHEDULED' | 'RETRY'; status: string; currentNodeId?: string; output: Record<string, unknown>; errorMessage: string; traceId: string; nodes: WorkflowNodeRun[]; lineage: WorkflowLineageEdge[]; createdAt: string; startedAt?: string; finishedAt?: string }
export type WorkflowProgressEvent = { sequence: number; runId: string; type: 'RUN_STATUS' | 'NODE_STARTED' | 'STEP_PROGRESS' | 'MODEL_STATUS' | 'MODEL_OUTPUT' | 'AGENT_TOOL_STARTED' | 'AGENT_TOOL_COMPLETED' | 'NODE_COMPLETED' | 'NODE_FAILED' | 'REVIEW_REQUIRED' | 'REVIEW_CONFIRMED' | 'RUN_COMPLETED'; nodeId: string; nodeName: string; status: string; progress: number; message: string; content: string; createdAt: string }
export type WorkflowSave = { name: string; description: string; nodes: WorkflowNode[]; edges: WorkflowEdge[]; executionMode?: 'MANUAL' | 'SCHEDULED'; schedule?: WorkflowSchedule; expectedVersion?: number }
export type WorkflowPatch = { baseRevision: number; summary: string; operations: Array<Record<string, unknown>>; missingInputs: string[]; assumptions: string[]; expectedOutputs: string[] }
export type WorkspaceRootKind = 'FILES' | 'DATABASES' | 'WEB_URLS' | 'APIS' | 'OUTPUTS'
export type WorkspaceFolder = { id: string; projectId: string; parentId?: string; rootKind: WorkspaceRootKind; name: string; sortOrder: number; createdAt: string; updatedAt: string }
export type WorkspaceResource = { id: string; projectId: string; resourceType: 'DATABASE_CONNECTION' | 'API_CONNECTION' | 'WEB_URL' | 'DATASET' | 'DATA_FILE' | 'OFFICE_FILE' | 'KNOWLEDGE_FILE' | 'DELIVERABLE'; group: 'DATA' | 'KNOWLEDGE' | 'OUTPUT'; name: string; mediaType: string; status: string; currentVersion: number; sizeBytes: number; inProjectWorkflow: boolean; folderId?: string; rootKind: WorkspaceRootKind; updatedAt: string; url?: string }
export type WebPreview = { title: string; url: string; siteName: string; summary: string; facts: Array<{ label: string; value: string }>; highlights: string[]; sections: Array<{ heading: string; paragraphs: string[] }>; links: Array<{ label: string; url: string }>; previewMode: 'CURATED' | 'LIVE'; verifiedAt: string; fetchedAt: string }
export type WebEmbedStatus = { status: 'CHECKING' | 'ALLOWED' | 'BLOCKED' | 'UNKNOWN'; reason: string }
export type WorkflowSummary = { id: string; name: string; status: string; currentVersion: number; updatedAt: string }
export type ProjectWorkspace = { project: Project; workflow: WorkflowSummary | null; workflows: WorkflowSummary[]; folders: WorkspaceFolder[]; resources: WorkspaceResource[]; internalResourceIds?: string[] }
export type OfficeSession = { enabled: boolean; documentServerUrl: string; workingResourceId: string; message: string; config: Record<string, unknown> }
export type DataTransformSource = { sourceKind: 'FILE' | 'EXTRACT' | 'CONNECTION'; resourceId: string; alias: string; name: string; query?: string; sheetName?: string }
export type DataTransformPlanStep = { id: string; type: string; title: string; input?: string; left?: string; right?: string }
export type DataTransformPlan = { version: '1.0'; goal: string; steps: DataTransformPlanStep[]; validations: Array<Record<string, unknown>>; output: { format: 'parquet' | 'csv'; partition_by: string[] } }
export type DataTransformScript = { plan: DataTransformPlan; script: string; summary: string; mode: string; assumptions: string[]; quality_rules: string[]; warnings: string[] }
export type DataTransformStepReport = { id: string; type: string; title: string; status: string; inputRowCount?: number; outputRowCount: number; columnCount: number; checks: string[]; warnings: string[]; join?: Record<string, unknown> }
export type DataTransformSample = { valid: boolean; stage: string; sampleRowCount: number; columns: Array<{ name: string; dataType: string }>; rows: Array<Record<string, unknown>>; nullCounts: Record<string, number>; inputs?: Array<{ alias: string; name: string; sourceKind: string; rowCount: number; columnCount: number; warnings: string[] }>; stepReports: DataTransformStepReport[]; checks: string[]; warnings: string[]; sandbox?: { engine: string; mode: string; rowLimitPerInput: number; inputCount: number } }
export type CitationLocation = Record<string, string | number | boolean | null>
export type CitationSource = { id: string; resource_id: string; version: number; source_name: string; text: string; location: CitationLocation; content_hash: string; formatted: string }
export type FinancialReportChart = { type: 'bar' | 'line' | 'pie'; title: string; categories: string[]; series: Array<{ name: string; values: number[] }>; source_ref: string }
export type FinancialReportSection = { heading: string; paragraphs: string[]; bullets: string[]; refs?: CitationSource[]; chart?: FinancialReportChart }
export type FinancialReportSpec = { schema_version: number; renderer: string; title: string; subtitle: string; theme: string; sections: FinancialReportSection[]; references: Array<CitationSource | string> }
export type SystemStatus = { java: Record<string, unknown>; pythonWorker: Record<string, unknown>; llm: Record<string, unknown>; reportEngine: Record<string, unknown> }

export async function request<T>(url: string, options: RequestInit = {}, timeoutMs = 30000): Promise<T> {
  const headers = new Headers(options.headers)
  if (!(options.body instanceof FormData) && options.body !== undefined) headers.set('Content-Type', 'application/json')
  const timeout = timeoutMs > 0 ? AbortSignal.timeout(timeoutMs) : undefined
  const signal = options.signal && timeout ? AbortSignal.any([options.signal, timeout]) : options.signal ?? timeout
  try {
    const response = await fetch(url, { ...options, headers, signal, credentials: 'same-origin' })
    if (!response.ok) {
      const raw = await response.text()
      const body = (() => { try { return JSON.parse(raw) as { message?: string; detail?: string } } catch { return {} } })()
      if (response.status === 401 && url !== '/api/auth/login') {
        window.dispatchEvent(new Event('finflow:unauthorized'))
      }
      throw Object.assign(new Error(body.message ?? body.detail ?? `请求没有完成（HTTP ${response.status}）`), { status: response.status })
    }
    const raw = await response.text()
    return raw.trim() ? JSON.parse(raw) as T : undefined as T
  } catch (error) {
    if (timeout?.aborted) throw new Error(options.method && options.method !== 'GET' ? '请求响应超时，操作可能已被接收。请先刷新状态，不要重复提交。' : '读取状态超时，已有成果保留，请刷新重试。')
    if (error instanceof TypeError) throw new Error('网络连接暂时中断，已有成果保留。恢复网络后请先刷新状态。')
    throw error
  }
}

function publicationPath(projectId: string, publicationId?: string) {
  const base = `/api/projects/${encodeURIComponent(projectId)}/tacit/ontology/publications`
  return publicationId ? `${base}/${encodeURIComponent(publicationId)}` : base
}

export const api = {
  updateSupportFeedback: (id: string, status: string, resolution: string, expectedRevision: number) => request<void>(`/api/support/feedback/${id}`, { method: 'PATCH', body: JSON.stringify({ status, resolution, expectedRevision }) }),
  turnUsage: (project:string,session:string,run:string) => request<{rows:ModelUsage[];active:boolean}>(`/api/projects/${project}/works/${session}/implementation/runs/${run}/turn-usage`),
  runUsage: (project:string,session:string,run:string) => request<ModelUsage[]>(`/api/projects/${project}/works/${session}/implementation/runs/${run}/usage`),
  experienceMetrics: () => request<{ total: number; completed: number; terminal: number; counts: Record<string, number>; medianSeconds: number | null; p95Seconds: number | null; sampleLimited: boolean; recentFailures: Array<{id:string;kind:string;status:string;error:string}>; longRunning: Array<{id:string;kind:string;status:string;createdAt:string}>; usage: { observedRuns: number; inputTokens: number; outputTokens: number; cachedInputTokens: number; scope: string } }>('/api/support/metrics'),
  supportFeedback: () => request<Array<{ id: string; runId: string; actor: string; note: string; createdAt: string; status: string; resolution: string; revision: number }>>('/api/support/feedback'),
  acceptInvite: (token: string, password: string) => request<AuthUser>('/api/auth/accept-invite', { method: 'POST', body: JSON.stringify({ token, password }) }),
  changePassword: (currentPassword: string, password: string) => request<void>('/api/auth/password', { method: 'POST', body: JSON.stringify({ currentPassword, password }) }),
  accounts: () => request<UserAccount[]>('/api/auth/accounts'),
  inviteAccount: (username: string, reset: boolean) => request<{ token: string; expiresAt: string }>('/api/auth/invitations', { method: 'POST', body: JSON.stringify({ username, reset }) }),
  setAccountEnabled: (username: string, enabled: boolean) => request<void>('/api/auth/accounts/status', { method: 'POST', body: JSON.stringify({ username, enabled }) }),
  executionReviews: (project: string, session: string, run: string) => request<ExecutionReview[]>(`/api/projects/${project}/works/${session}/implementation/runs/${run}/reviews`),
  saveExecutionReview: (project: string, session: string, run: string, review: { requestId: string; kind: string; outcome: string; note: string }) => request<ExecutionReview>(`/api/projects/${project}/works/${session}/implementation/runs/${run}/reviews`, { method: 'POST', body: JSON.stringify(review) }),
  ontologyPublications: (projectId: string, before?: string) => request<PublicationPage>(
    publicationPath(projectId) + (before ? `?before=${encodeURIComponent(before)}` : '')),
  publishOntology: (projectId: string, command: PublicationCommand) => request<OntologyPublication>(
    publicationPath(projectId), { method: 'POST', body: JSON.stringify(command) }),
  retryOntologyPublication: (projectId: string, id: string, revision: number) => request<OntologyPublication>(
    publicationPath(projectId, id) + '/retry', { method: 'POST', body: JSON.stringify({ expected_revision: revision }) }),
  ontologyPublicationSnapshot: (projectId: string, id: string) => request<OntologyBundle>(publicationPath(projectId, id) + '/snapshot'),
  tacitWorkspace: (projectId: string) => request<TacitState>(`/api/projects/${encodeURIComponent(projectId)}/tacit`),
  tacitReviewSnapshot: (projectId:string, revision:number) => request<{target:unknown;sources:unknown}>(`/api/projects/${encodeURIComponent(projectId)}/tacit/reviews/${revision}`),
  tacitReviewHistory: (projectId:string, before?:number) => request<TacitReviewPage>(`/api/projects/${encodeURIComponent(projectId)}/tacit/reviews?limit=30${before === undefined ? '' : '&before_revision='+before}`),
  tacitCommand: (projectId: string, command: TacitCommand) => request<TacitReply>(`/api/projects/${encodeURIComponent(projectId)}/tacit/commands`, { method: 'POST', body: JSON.stringify(command) }),
  browserAuthorizations: () => request<Array<{ id: string; kind: string; label: string; status: string; createdAt: string; expiresAt: string }>>('/api/browser/authorizations'),
  desktopBrowser: (operation: 'status' | 'pair' | 'revoke', code = '') => request<{mode:'server'|'desktop'; unified?:boolean; device?:string; tenant?:string; paired?:boolean; online?:boolean; expires?:number}>('/api/browser/agent-tasks/desktop', {method:'POST', body:JSON.stringify({operation,code})}),
  browserAgentTasks: (sessionId: string) => request<Array<{ id: string; stepId?: string; conversationTraceIds?: string[]; status: { state: string; message?: { parts: Array<{ text?: string }> } }; metadata?: { promptId?: number; canFocus?: boolean; desktop?: boolean; pauseRequested?: boolean; remoteViewer?: BrowserViewerState; interaction?: { kind: string; message: string }; failureCode?: string; verificationOnly?: boolean; assistedReplay?: boolean; assistanceRecord?: { sourceHash: string; events: Array<{ actionOffset: number; status: string }> }; componentDelivery?: { format: string; hash: string; scriptState: string; recordedActions: number; recordedDispatches: number }; attachmentCheckpoint?: { phase: string; files: { alias: string; state: string }[]; submissionState: string; reason: string }; procedureState?: string; procedureError?: string; procedure?: { hash: string; engine: string } }; procedureState?: string; procedureIssue?: string; procedureError?: string; savedProcedure?: { definitionId?: string; scriptResourceId: string; parametersResourceId: string; notice?: string }; files?: Array<{ name: string; url: string }> }>>(`/api/browser/agent-tasks?sessionId=${encodeURIComponent(sessionId)}`),
  browserAgentControl: (id: string, action: 'resume' | 'approve' | 'cancel' | 'focus' | 'finalize' | 'takeover', promptId = 0) => request(`/api/browser/agent-tasks/${encodeURIComponent(id)}/${action}`, { method: 'POST', body: JSON.stringify({ promptId }) }),
  browserViewerStatus: (id: string) => request<BrowserViewerState>(`/api/browser/agent-tasks/${encodeURIComponent(id)}/viewer`),
  browserViewerTicket: (id: string, mode: 'view' | 'control') => request<{ path: string; mode: string; promptId: number }>(`/api/browser/agent-tasks/${encodeURIComponent(id)}/viewer`, { method: 'POST', body: JSON.stringify({ mode }) }),
  browserConnections: () => request<Array<{ session: string; origin: string; status: string; loginWindowExpired: boolean }>>('/api/browser/authorizations/connections'),
  browserControl: (session: string, action: 'login' | 'restart_login' | 'resume' | 'close') => request<{ session: string; status: string }>(`/api/browser/authorizations/connections/${encodeURIComponent(session)}/${action}`, { method: 'POST' }),
  browserAuthorizationHistory: (page = 0) => request<Array<{ id: string; grantId: string; stepId: string; event: string; label: string; createdAt: string }>>(`/api/browser/authorizations/history?page=${page}`),
  revokeBrowserAuthorization: (id: string) => request<void>(`/api/browser/authorizations/${encodeURIComponent(id)}`, { method: 'DELETE' }),
  nativeDocument: (kind: string, id: string, requestedVersion?: number) => request<{ id: string; name: string; format: string; version: number; content: string; editable: boolean }>(`/api/native-documents/${kind}/${id}${requestedVersion ? `?requestedVersion=${requestedVersion}` : ''}`),
  saveNativeDocument: (kind: string, id: string, content: string, expectedVersion: number) => request<{ version: number; content: string }>(`/api/native-documents/${kind}/${id}`, { method: 'PUT', body: JSON.stringify({ content, expectedVersion }) }),
  login: (username: string, password: string) => request<AuthUser>('/api/auth/login', { method: 'POST', body: JSON.stringify({ username, password }) }),
  me: () => request<AuthUser>('/api/auth/me'),
  logout: () => request<void>('/api/auth/logout', { method: 'POST' }),
  getAgentModel: (id: string) => request<AgentModelSettings>(`/api/assistant/sessions/${id}/model`),
  saveAgentModel: (id: string, body: AgentModelUpdate) => request<AgentModelSettings>(`/api/assistant/sessions/${id}/model`, { method: 'PUT', body: JSON.stringify(body) }),
  clearAgentModel: (id: string) => request<void>(`/api/assistant/sessions/${id}/model`, { method: 'DELETE' }),
  testAgentModel: (id: string, body: AgentModelUpdate) => request<{ success: boolean; message: string }>(`/api/assistant/sessions/${id}/model/test`, { method: 'POST', body: JSON.stringify(body) }, 40_000),
  workflowVariables: () => request<Record<string, Array<{ name: string; type: string; label: string }>>>('/api/workflow-node-types/variables'),
  getSystemStatus: () => request<SystemStatus>('/api/system/status'),
  listProjects: () => request<Project[]>('/api/projects'),
  ensurePersonalSpace: () => request<Project>('/api/projects/personal-space', { method: 'POST', body: '{}' }, 15_000),
  createProject: (name: string, description = '') => request<Project>('/api/projects', { method: 'POST', body: JSON.stringify({ name, description }) }, 15_000),
  updateProject: (id: string, name: string, description = '') => request<Project>(`/api/projects/${id}`, { method: 'PUT', body: JSON.stringify({ name, description }) }, 15_000),
  deleteProject: (id: string) => request<void>(`/api/projects/${id}`, { method: 'DELETE' }, 15_000),
  listConnections: (projectId: string) => request<DataConnection[]>(`/api/projects/${projectId}/data-connections`),
  createConnection: (body: Record<string, unknown>) => request<DataConnection>('/api/data-connections', { method: 'POST', body: JSON.stringify(body) }, 15_000),
  updateConnection: (id: string, body: Record<string, unknown>) => request<DataConnection>(`/api/data-connections/${id}`, { method: 'PUT', body: JSON.stringify(body) }, 15_000),
  testConnection: (id: string) => request<{ success: boolean; databaseProduct: string; databaseVersion: string; latencyMs: number; message: string }>(`/api/data-connections/${id}/test`, { method: 'POST' }, 20_000),
  previewConnection: (id: string, query: string, limit = 100) => request<ConnectionPreview>(`/api/data-connections/${id}/preview`, { method: 'POST', body: JSON.stringify({ query, limit }) }),
  getConnectionCatalog: (id: string) => request<DatabaseCatalog>(`/api/data-connections/${id}/catalog`),
  deleteConnection: (id: string) => request<void>(`/api/data-connections/${id}`, { method: 'DELETE' }),
  listExtracts: (projectId: string) => request<ExtractJob[]>(`/api/projects/${projectId}/extract-jobs`),
  createExtract: (body: Record<string, unknown>) => request<ExtractJob>('/api/extract-jobs', { method: 'POST', body: JSON.stringify(body) }),
  cancelExtract: (id: string) => request<ExtractJob>(`/api/extract-jobs/${id}/cancel`, { method: 'POST' }),
  deleteExtract: (id: string) => request<void>(`/api/extract-jobs/${id}`, { method: 'DELETE' }),
  previewExtract: (id: string, cursor?: string) => request<CsvPreview>(`/api/extract-jobs/${id}/preview?limit=100${cursor ? `&cursor=${encodeURIComponent(cursor)}` : ''}`),
  listFiles: (projectId: string) => request<FileResource[]>(`/api/projects/${projectId}/files`),
  reparseFile: (id: string, version: number) => request<FileResource>(`/api/files/${encodeURIComponent(id)}/reparse?version=${version}`, { method: 'POST' }),
  deleteFile: (id: string) => request<void>(`/api/files/${id}`, { method: 'DELETE' }),
  uploadFile: (projectId: string, file: File, resourceId?: string, progress?: (percent: number) => void) => { const body = new FormData(); body.append('file', file); if (resourceId) body.append('resourceId', resourceId); return uploadWithProgress<FileResource>(`/api/projects/${projectId}/files`, body, progress) },
  previewPasteImport: (projectId: string, body: PasteImportRequest) => request<PasteImportPreview>(`/api/projects/${projectId}/paste-imports/preview`, { method: 'POST', body: JSON.stringify(body) }, 20_000),
  importPastedContent: (projectId: string, body: PasteImportRequest) => request<PasteImportResult>(`/api/projects/${projectId}/paste-imports`, { method: 'POST', body: JSON.stringify(body) }, 30_000),
  previewMysteryNode: (projectId: string, content: string, hint: string, target: string) => request<MysteryNodePreview>(`/api/projects/${projectId}/mystery-node/preview`, { method: 'POST', body: JSON.stringify({ content, hint, target }) }, 120_000),
  searchRefs: (projectId: string, query: string) => request<KnowledgeRef[]>(`/api/projects/${projectId}/refs/search?query=${encodeURIComponent(query)}`),
  profileSpreadsheet: (id: string) => request<SpreadsheetProfile>(`/api/files/${id}/spreadsheet/profile`),
  transformSpreadsheet: (id: string, body: Record<string, unknown>) => request<FileResource>(`/api/files/${id}/spreadsheet/transform`, { method: 'POST', body: JSON.stringify(body) }),
  generateDataTransformScript: (projectId: string, requirements: string, inputs: DataTransformSource[]) => request<DataTransformScript>(`/api/projects/${projectId}/data-transforms/generate-script`, { method: 'POST', body: JSON.stringify({ requirements, inputs }) }, 170_000),
  sampleDataTransform: (projectId: string, script: string, plan: DataTransformPlan | null, inputs: DataTransformSource[]) => request<DataTransformSample>(`/api/projects/${projectId}/data-transforms/sample`, { method: 'POST', body: JSON.stringify({ script, plan, inputs }) }, 90_000),
  previewFileCsv: (id: string, cursor?: string) => request<CsvPreview>(`/api/files/${id}/csv-preview?limit=100${cursor ? `&cursor=${encodeURIComponent(cursor)}` : ''}`),
  previewSpreadsheet: (id: string, sheet?: string, cursor?: string, version?: number) => request<SpreadsheetPreview>(`/api/files/${id}/spreadsheet-preview?limit=100${version ? `&version=${version}` : ''}${sheet ? `&sheet=${encodeURIComponent(sheet)}` : ''}${cursor ? `&cursor=${encodeURIComponent(cursor)}` : ''}`),
  convertSpreadsheetToCsv: (id: string, rowsPerFile = 250_000) => request<SpreadsheetCsvConversion>(`/api/files/${id}/spreadsheet/convert-to-csv`, { method: 'POST', body: JSON.stringify({ rowsPerFile }) }, 15_000),
  getSpreadsheetCsvConversion: (id: string) => request<SpreadsheetCsvConversion>(`/api/files/${id}/spreadsheet/convert-to-csv`),
  previewSpreadsheetCsvConversion: (id: string, part = 1, cursor?: string) => request<CsvPreview>(`/api/files/${id}/spreadsheet/convert-to-csv/preview?part=${part}&limit=100${cursor ? `&cursor=${encodeURIComponent(cursor)}` : ''}`),
  previewFile: (id: string) => request<DocumentPreview>(`/api/files/${id}/preview`),
  listDeliverables: (projectId: string) => request<Deliverable[]>(`/api/projects/${projectId}/deliverables`),
  deleteDeliverable: (id: string) => request<void>(`/api/deliverables/${id}`, { method: 'DELETE' }),
  createDeliverable: (body: Record<string, unknown>) => request<Deliverable>('/api/deliverables', { method: 'POST', body: JSON.stringify(body) }),
  listPptSkills: () => request<PptSkill[]>('/api/ppt-skills'),
  listAnalysisSkills: (projectId: string) => request<AnalysisSkill[]>(`/api/projects/${projectId}/analysis-skills`),
  uploadAnalysisSkill: (projectId: string, file: File) => { const body = new FormData(); body.append('file', file); return request<AnalysisSkill>(`/api/projects/${projectId}/analysis-skills`, { method: 'POST', body }) },
  deleteAnalysisSkill: (id: string) => request<void>(`/api/analysis-skills/${id}`, { method: 'DELETE' }),
  previewDeliverable: (id: string) => request<DocumentPreview>(`/api/deliverables/${id}/preview`),
  previewDeliverableCsv: (id: string, cursor?: string) => request<CsvPreview>(`/api/deliverables/${id}/csv-preview?limit=100${cursor ? `&cursor=${encodeURIComponent(cursor)}` : ''}`),
  getFinancialReport: (id: string) => request<FinancialReportSpec>(`/api/deliverables/${id}/report-spec`),
  getDeliverableCitations: (id: string, version?: number) => request<CitationSource[]>(`/api/deliverables/${id}/citations${version ? `?version=${version}` : ''}`),
  createSession: (projectId: string, title = '新对话') => request<AssistantSession>('/api/assistant/sessions', { method: 'POST', body: JSON.stringify({ projectId, title }) }),
  listAssistantSessions: () => request<AssistantSession[]>('/api/assistant/sessions'),
  getAssistantSession: (sessionId: string) => request<AssistantSession>(`/api/assistant/sessions/${sessionId}`),
  listAssistantMessages: (sessionId: string) => request<AssistantMessage[]>(`/api/assistant/sessions/${sessionId}/messages`),
  listAssistantEvents: (sessionId: string, after = 0) => request<AssistantEvent[]>(`/api/assistant/sessions/${sessionId}/event-history?after=${after}`),
  sendMessage: (sessionId: string, projectId: string, text: string, page = 'project-home', selection?: Selection, executionMode: 'AUTO' | 'APPROVAL' = 'APPROVAL', requestId?: string) => request<MessageResponse>(`/api/assistant/sessions/${sessionId}/messages`, { method: 'POST', body: JSON.stringify({ projectId, text, page, route: window.location.pathname, selection, clientContextVersion: 1, executionMode, requestId }) }),
  interruptAssistantRequest: (sessionId: string, requestId: string) => request<{status: string}>(`/api/assistant/sessions/${sessionId}/requests/${requestId}/cancel`, { method: 'POST' }),
  cancelAssistantPlan: (planId: string) => request<{status: string}>(`/api/assistant/plans/${planId}/cancel`, { method: 'POST' }),
  getAssistantPlan: (planId: string) => request<Plan>(`/api/assistant/plans/${planId}`),
  planInputVersions: (id: string) => request<Record<string, number>>(`/api/assistant/plans/${id}/input-versions`),
  confirmPlan: (plan: Plan, expectedResourceVersions: Record<string, number>, rememberBrowserAuthorization = false) => request<Run>(`/api/assistant/plans/${plan.id}/confirm`, { method: 'POST', body: JSON.stringify({ planVersion: plan.version, planHash: plan.planHash, idempotencyKey: crypto.randomUUID(), expectedResourceVersions, rememberBrowserAuthorization }) }, 30_000),
  getRun: (runId: string) => request<Run>(`/api/assistant/runs/${runId}`),
  cancelAssistantRun: (runId: string) => request<Run>(`/api/assistant/runs/${runId}/cancel`, { method: 'POST' }),
  rollback: (runId: string) => request<Run>(`/api/assistant/runs/${runId}/rollback`, { method: 'POST' }),
  getProjectWorkspace: (projectId: string) => request<ProjectWorkspace>(`/api/projects/${projectId}/workspace`),
  renameWork: (projectId: string, sessionId: string, title: string) => request<void>(`/api/projects/${projectId}/works/${sessionId}/title`, { method: 'PATCH', body: JSON.stringify({ title }) }),
  listWorks: (projectId: string) => request<AgentWork[]>(`/api/projects/${projectId}/works`),
  checkAndRepairWork: (projectId: string, sessionId: string, expectedDefinitionId: string) => request<WorkRepairResult>(`/api/projects/${projectId}/works/${sessionId}/implementation/check-repair`, { method: 'POST', body: JSON.stringify({ expectedDefinitionId }) }, 120000),
  fixedPreflight: (projectId: string, sessionId: string) => request<{ ready: boolean; definitionId: string; issues: Array<{ stepId: string; title: string; message: string }> }>(`/api/projects/${projectId}/works/${sessionId}/implementation/preflight`, {}, 20000),
  guidedPrompt: (task:string) => request<GuidedPrompt>('/api/guided-browser/'+encodeURIComponent(task)),
  guidedDecision: (task:string, decision:unknown) => request<void>('/api/guided-browser/'+encodeURIComponent(task),{method:'POST',body:JSON.stringify(decision)}),
  manualBrowserVersions: (project:string,session:string,stage:string) => request<ManualBrowserVersion[]>('/api/projects/'+encodeURIComponent(project)+'/works/'+encodeURIComponent(session)+'/stages/'+encodeURIComponent(stage)+'/manual-browser'),
  saveManualBrowserVersion: (project:string,session:string,stage:string,body:ManualBrowserComponentPayload) => request<ManualBrowserVersion>('/api/projects/'+encodeURIComponent(project)+'/works/'+encodeURIComponent(session)+'/stages/'+encodeURIComponent(stage)+'/manual-browser', {method:'POST',body:JSON.stringify(body)}),
  manualBrowserVersion: (project:string,session:string,stage:string,id:string) => request<{version:ManualBrowserVersion;program:Record<string,unknown>}>('/api/projects/'+encodeURIComponent(project)+'/works/'+encodeURIComponent(session)+'/stages/'+encodeURIComponent(stage)+'/manual-browser/'+encodeURIComponent(id)),
  savedRunDownloads: (project: string, session: string, run: string) => request<Array<{id:string;name:string}>>(`/api/projects/${project}/works/${session}/implementation/runs/${run}/downloads`),
  fixedWorkState: (projectId: string, sessionId: string) => request<FixedWorkState>(`/api/projects/${projectId}/works/${sessionId}/implementation`),
  browserExecutionProgress: (projectId: string, sessionId: string, runId: string) => request<BrowserExecutionProgress[]>(`/api/projects/${projectId}/works/${sessionId}/implementation/runs/${runId}/progress`),
  fixedExecutionDetails: (projectId: string, sessionId: string, runId: string) => request<FixedExecutionDetails>(`/api/projects/${projectId}/works/${sessionId}/implementation/runs/${runId}/details`),
  workflowVersions: (project:string,session:string) => request<Array<{id:string;version:number;createdAt:string;verified:boolean}>>(`/api/projects/${project}/works/${session}/implementation/versions`),
  reviseWorkflow: (project:string,session:string,version:number,implementation:NonNullable<FixedWorkState['definition']>['implementation']) =>
    request<NonNullable<FixedWorkState['definition']>>(`/api/projects/${project}/works/${session}/implementation`,{method:'PUT',body:JSON.stringify({expected_version:version,implementation})}),
  fixedWorkDefinition: (projectId: string, sessionId: string, definitionId: string) => request<NonNullable<FixedWorkState['definition']>>(`/api/projects/${projectId}/works/${sessionId}/implementation/versions/${definitionId}`),
  resumeFixedWork: (projectId: string, sessionId: string, runId: string, requestId: string) => request<FixedRun>(`/api/projects/${projectId}/works/${sessionId}/implementation/runs/${runId}/resume`, { method: 'POST', body: JSON.stringify({ requestId }) }),
  startFixedWork: (projectId: string, sessionId: string, definitionId: string, requestId: string, inputs?:Record<string,string>) => request<FixedRun>(`/api/projects/${projectId}/works/${sessionId}/implementation/runs`, { method: 'POST', body: JSON.stringify({ definitionId, requestId, inputs }) }),
  cancelFixedWork: (projectId: string, sessionId: string, runId: string) => request<void>(`/api/projects/${projectId}/works/${sessionId}/implementation/runs/${runId}/cancel`, { method: 'POST' }),
  controlFixedInteraction: (projectId: string, sessionId: string, runId: string, taskId: string, promptId: number, action: 'resume' | 'approve' | 'focus') => request<void>(`/api/projects/${projectId}/works/${sessionId}/implementation/runs/${runId}/interaction/${action}`, { method: 'POST', body: JSON.stringify({ taskId, promptId }) }),
  listArtifactReviews: (projectId: string) => request<ArtifactReview[]>(`/api/projects/${projectId}/artifact-reviews`),
  reviewArtifact: (projectId: string, artifact: ArtifactRef) => request<ArtifactReview>(`/api/projects/${projectId}/artifact-reviews`, { method: 'POST', body: JSON.stringify(artifact) }),
  getWebPreview: (projectId: string, resourceId: string, refresh = false) => request<WebPreview>(`/api/projects/${projectId}/workspace/web-preview/${resourceId}${refresh ? '?refresh=true' : ''}`),
  getWebEmbedStatus: (projectId: string, resourceId: string) => request<WebEmbedStatus>(`/api/projects/${projectId}/workspace/web-embed-status/${resourceId}?studioOrigin=${encodeURIComponent(window.location.origin)}`),
  createWorkspaceFolder: (projectId: string, body: { name: string; rootKind: WorkspaceRootKind; parentId?: string }) => request<WorkspaceFolder>(`/api/projects/${projectId}/workspace/folders`, { method: 'POST', body: JSON.stringify(body) }),
  updateWorkspaceFolder: (projectId: string, folderId: string, body: { name: string; rootKind: WorkspaceRootKind; parentId?: string }) => request<WorkspaceFolder>(`/api/projects/${projectId}/workspace/folders/${folderId}`, { method: 'PUT', body: JSON.stringify(body) }),
  deleteWorkspaceFolder: (projectId: string, folderId: string) => request<void>(`/api/projects/${projectId}/workspace/folders/${folderId}`, { method: 'DELETE' }),
  moveWorkspaceResource: (projectId: string, resource: WorkspaceResource, folderId?: string) => request<void>(`/api/projects/${projectId}/workspace/resources/${resource.resourceType}/${resource.id}/folder`, { method: 'PUT', body: JSON.stringify({ folderId: folderId || null }) }),
  getProjectWorkflow: (projectId: string) => request<Workflow>(`/api/projects/${projectId}/workflow`),
  createOfficeSession: (kind: 'files' | 'extract-jobs' | 'deliverables', resourceId: string, mode: 'view' | 'edit' = 'edit', version?: number) => request<OfficeSession>(`/api/office/${kind}/${resourceId}/session?mode=${mode}${version ? `&version=${version}` : ''}`, { method: 'POST' }),
  saveProjectWorkflow: (projectId: string, body: WorkflowSave) => request<Workflow>(`/api/projects/${projectId}/workflow`, { method: 'PUT', body: JSON.stringify(body) }),
  validateProjectWorkflow: (projectId: string, body: WorkflowSave) => request<WorkflowValidation>(`/api/projects/${projectId}/workflow/validate`, { method: 'POST', body: JSON.stringify(body) }),
  listWorkflows: (projectId: string) => request<Workflow[]>(`/api/projects/${projectId}/workflows`),
  getWorkflow: (id: string) => request<Workflow>(`/api/workflows/${id}`),
  createWorkflow: (projectId: string, body: WorkflowSave) => request<Workflow>(`/api/projects/${projectId}/workflows`, { method: 'POST', body: JSON.stringify(body) }),
  updateWorkflow: (id: string, body: WorkflowSave) => request<Workflow>(`/api/workflows/${id}`, { method: 'PUT', body: JSON.stringify(body) }),
  validateWorkflow: (projectId: string, body: WorkflowSave) => request<WorkflowValidation>(`/api/projects/${projectId}/workflows/validate`, { method: 'POST', body: JSON.stringify(body) }),
  listWorkflowRuns: (id: string) => request<WorkflowRun[]>(`/api/workflows/${id}/runs`),
  startWorkflow: (id: string) => request<WorkflowRun>(`/api/workflows/${id}/runs`, { method: 'POST' }),
  getWorkflowRun: (id: string) => request<WorkflowRun>(`/api/workflow-runs/${id}`),
  cancelWorkflowRun: (id: string) => request<WorkflowRun>(`/api/workflow-runs/${id}/cancel`, { method: 'POST' }),
  retryWorkflowRun: (id: string) => request<WorkflowRun>(`/api/workflow-runs/${id}/retry`, { method: 'POST' }),
  deleteWorkflow: (id: string) => request<void>(`/api/workflows/${id}`, { method: 'DELETE' }),
  getWorkflowActivities: (id: string) => request<WorkflowActivity[]>(`/api/workflow-runs/${id}/activities`),
  getWorkflowLineage: (id: string) => request<WorkflowLineageEdge[]>(`/api/workflow-runs/${id}/lineage`),
  getSolidificationPatch: (id: string) => request<WorkflowPatch>(`/api/workflow-runs/${id}/solidification-patch`),
  applyWorkflowPatch: (id: string, patch: WorkflowPatch) => request<Workflow>(`/api/workflows/${id}/patches/apply`, { method: 'POST', body: JSON.stringify(patch) }),
  confirmWorkflowReview: (id: string, comment: string, adjustedContent: string) => request<WorkflowRun>(`/api/workflow-runs/${id}/review/confirm`, { method: 'POST', body: JSON.stringify({ comment, adjustedContent }) }),
  rejectWorkflowReview: (id: string, comment: string) => request<WorkflowRun>(`/api/workflow-runs/${id}/review/reject`, { method: 'POST', body: JSON.stringify({ comment, adjustedContent: '' }) }),
}

export const downloadUrl = (kind: 'extract-jobs' | 'files' | 'deliverables', id: string) => `/api/${kind}/${id}/download`

export function downloadFile(kind: 'extract-jobs' | 'files' | 'deliverables', id: string, fallbackName: string) {
  const fileName = fallbackName.trim() || 'download'
  const anchor = document.createElement('a')
  anchor.href = downloadUrl(kind, id)
  anchor.download = fileName
  anchor.target = '_blank'
  anchor.rel = 'noopener'
  anchor.style.display = 'none'
  document.body.appendChild(anchor)
  anchor.click()
  anchor.remove()
  return fileName
}
export const inlineContentUrl = (id: string) => `/api/files/${id}/content`
export const deliverableContentUrl = (id: string) => `/api/deliverables/${id}/content`
export const renderedOfficePreviewUrl = (kind: 'files' | 'deliverables', id: string, version: number) => `/api/${kind}/${id}/rendered-preview?version=${version}&renderer=pages`

export type WorkRepairResult = { nextAction?: 'READY' | 'REPAIR_WITH_AGENT' | 'RESUME_GENERATION' | 'CONTINUE_BUSINESS' | 'VERIFY_SOURCE' | 'WAIT_SOURCE' | 'WAIT_ARCHIVE' | 'RETRY_ARCHIVE' | 'REVIEW_ARCHIVE'; sourceTaskId?: string; sourceGoal?: string; ready: boolean; definitionId: string; message: string; repaired: string[]; issues: Array<{ stepId: string; title: string; message: string }> }

export type GuidedPrompt = { taskId:string; runId:string; sessionId:string; stageId:string; title:string; goal:string; url:string; files:FixedBound[]; body?:FixedBound|null; formValues?:Record<string,string>; saved?:{program:Record<string,unknown>;version:ManualBrowserVersion} | null }
