import { pendingRequest, clearPendingRequest } from '../domain/localDraft'
import { defineStore } from 'pinia'
import { api, type AssistantEvent, type AssistantMessage, type AssistantSession, type ContextSnapshot, type Plan, type Run, type Selection } from '../api/client'
import { useProjectsStore } from './projects'
import { businessText, workProgress } from '../domain/workProgress'

type TimelineItem = {
  id: string
  title: string
  detail: string
  tone: 'info' | 'success' | 'warning'
  kind: 'thinking' | 'planning' | 'skill' | 'tool' | 'observation' | 'confirmation' | 'generation' | 'result'
  time: string
  eventType?: string
  toolName?: string
  argumentSummary?: string
  resultSummary?: string
  provenanceSummary?: string
  error?: string
  status?: string
  progress?: number
  technicalDetail?: string
}

const eventTypes = [
  'assistant.request.received', 'assistant.context.started', 'assistant.planning.started',
  'assistant.plan.ready', 'assistant.confirmation.required', 'assistant.run.queued',
  'assistant.run.started', 'assistant.step.started', 'assistant.step.completed',
  'assistant.run.completed', 'assistant.run.failed', 'assistant.run.canceled',
  'assistant.rollback.completed',
  'agent.thinking_summary', 'agent.planning', 'agent.skill_loading', 'agent.tool_search',
  'agent.tool_call', 'agent.executing', 'agent.observation', 'agent.plan_updated',
  'agent.waiting_confirmation', 'agent.generating', 'agent.retrying', 'agent.completed',
  'agent.failed', 'agent.cancelled', 'agent.message',
]
let eventSource: EventSource | null = null
let eventSessionId = ''
let sessionLoadSequence = 0

function eventTechnicalDetail(payload: Record<string, unknown>, fallback: string) {
  const detail = Object.fromEntries([
    'argumentSummary', 'output', 'failureType', 'retryable', 'recoveryHint', 'error', 'provenance',
  ].filter(key => payload[key] !== undefined && payload[key] !== null && payload[key] !== '')
    .map(key => [key, payload[key]]))
  return Object.keys(detail).length ? JSON.stringify(detail, null, 2) : fallback
}

export const useAssistantStore = defineStore('assistant', {
  state: () => ({
    open: false,
    sessionId: '',
    sessionProjectId: '',
    input: '',
    busy: false,
    stopping: false,
    interrupted: false,
    interruptedAt: '',
    activeRequestId: '',
    interruptedRuns: [] as string[],
    error: '',
    workflowReceipt: null as { session: string; run: string; label: string; message: string; status: string } | null,
    assistantMessage: '',
    currentRequest: '',
    plan: null as Plan | null,
    context: null as ContextSnapshot | null,
    run: null as Run | null,
    selection: null as Selection | null,
    pageContext: 'project-home',
    contextTitle: '项目概览',
    timeline: [] as TimelineItem[],
    progress: 0,
    progressLabel: '',
    streaming: false,
    eventConnection: 'idle' as 'idle' | 'connecting' | 'live' | 'reconnecting',
    streamLines: [] as string[],
    lastEventSequence: 0,
    workbenchAction: null as Record<string, unknown> | null,
    workbenchActionSequence: 0,
    pendingWorkbenchAction: null as Record<string, unknown> | null,
    synchronizingAgentProjectId: '',
    synchronizedAgentProjectId: '',
    activeTaskProjectId: '',
    projectSyncSequence: 0,
    executionMode: (localStorage.getItem('finflow.assistant.executionMode') === 'APPROVAL' ? 'APPROVAL' : 'AUTO') as 'AUTO' | 'APPROVAL',
    activeExecutionMode: '' as '' | 'AUTO' | 'APPROVAL',
    history: [] as AssistantMessage[],
    historySessionId: '',
    sessions: [] as AssistantSession[],
    sessionsProjectId: '',
    sessionProjectTarget: '',
  }),
  getters: {
    needsConfirmation: (state) =>
      !state.interrupted && state.plan?.status !== 'CANCELED' && (state.plan?.steps.some((step) => step.requiresConfirmation && step.status === 'PENDING') ?? false),
    canInterrupt: (state) => !state.interrupted && (state.busy || state.streaming
      || ['QUEUED', 'RUNNING', 'WAITING_CONFIRMATION'].includes(state.run?.status ?? '')
      || ['WAITING_CONFIRMATION', 'PLAN_READY'].includes(state.plan?.status ?? '')),
  },
  actions: {
    openWithSuggestion(text: string, selection?: Selection) {
      this.open = true
      this.input = text
      this.selection = selection ?? null
    },
    setWorkbenchContext(page: string, title: string, selection?: Selection) {
      this.pageContext = page
      this.contextTitle = title
      this.selection = selection ?? null
    },
    setExecutionMode(mode: 'AUTO' | 'APPROVAL') {
      if (this.busy || (this.run && ['QUEUED', 'RUNNING', 'WAITING_CONFIRMATION'].includes(this.run.status))) return
      this.executionMode = mode
      localStorage.setItem('finflow.assistant.executionMode', mode)
    },
    endUserSession() {
      ++sessionLoadSequence
      this.resetForProject('')
      this.$reset()
    },
    resetForProject(projectId: string) {
      eventSource?.close()
      eventSource = null
      eventSessionId = ''
      this.sessionProjectTarget = projectId
      this.sessionId = ''
      this.sessionProjectId = ''
      this.sessions = []
      this.sessionsProjectId = projectId
      this.currentRequest = ''
      this.assistantMessage = ''
      this.plan = null
      this.context = null
      this.run = null
      this.timeline = []
      this.progress = 0
      this.progressLabel = ''
      this.streaming = false
      this.busy = false
      this.stopping = false
      this.error = ''
      this.history = []
      this.historySessionId = ''
      this.lastEventSequence = 0
      this.interrupted = false
      this.interruptedAt = ''
      this.activeRequestId = ''
      this.activeExecutionMode = ''
      this.synchronizingAgentProjectId = ''
      this.synchronizedAgentProjectId = ''
      this.activeTaskProjectId = ''
      this.projectSyncSequence += 1
    },
    async ensureSession(projectId: string) {
      if (!projectId) return
      if (this.sessionId && this.sessionProjectId !== projectId) {
        if (this.canInterrupt) throw new Error('请先完成或中止当前项目的工作，再切换项目')
        this.resetForProject(projectId)
      }
      this.sessionProjectTarget = projectId
      if (this.sessionId) {
        if (!this.run || !['QUEUED', 'RUNNING', 'WAITING_CONFIRMATION'].includes(this.run.status)) {
          this.sessionProjectId = projectId
        }
        if (this.historySessionId !== this.sessionId) await this.loadHistory(true)
        this.connectEvents()
        return
      }
      const sequence = ++sessionLoadSequence
      const sessions = (await api.listAssistantSessions()).filter(session => session.projectId === projectId)
      if (sequence !== sessionLoadSequence || this.sessionProjectTarget !== projectId) return
      this.sessions = sessions
      this.sessionsProjectId = projectId
      const storageKey = `finflow.assistant.session.${projectId}`
      const storedId = localStorage.getItem(storageKey) ?? ''
      let session = sessions.find(item => item.id === storedId) ?? sessions[0] ?? null
      if (!session) session = await api.createSession(projectId)
      if (sequence !== sessionLoadSequence || this.sessionProjectTarget !== projectId) return
      if (!this.sessions.some(item => item.id === session.id)) this.sessions.unshift(session)
      await this.activateSession(session, projectId, sequence)
    },
    async createNewSession(projectId: string) {
      // A new draft must never activate the session most recently used by another tab.
      if (!projectId || this.canInterrupt || this.busy) return
      if (this.sessionProjectId && this.sessionProjectId !== projectId) this.resetForProject(projectId)
      this.sessionProjectTarget = projectId
      const sequence = ++sessionLoadSequence
      if (!this.sessionId || this.sessionsProjectId !== projectId) {
        const sessions = await api.listAssistantSessions()
        if (sequence !== sessionLoadSequence || this.sessionProjectTarget !== projectId || this.canInterrupt) return
        this.sessions = sessions.filter(item => item.projectId === projectId)
        this.sessionsProjectId = projectId
      }
      const stamp = new Date().toLocaleString('zh-CN', { month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit' })
      const session = await api.createSession(projectId, `新对话 ${stamp}`)
      if (sequence !== sessionLoadSequence || this.sessionProjectTarget !== projectId) return
      this.sessions.unshift(session)
      this.sessionsProjectId = projectId
      await this.activateSession(session, projectId, sequence)
      if (sequence === sessionLoadSequence && this.sessionId === session.id) return session.id
    },
    async switchSession(sessionId: string) {
      if (sessionId === this.sessionId || this.busy || (this.run && ['QUEUED', 'RUNNING'].includes(this.run.status))) return
      const session = this.sessions.find(item => item.id === sessionId)
      if (session && session.projectId === this.sessionProjectTarget) {
        const sequence = ++sessionLoadSequence
        await this.activateSession(session, this.sessionProjectTarget, sequence)
      }
    },
    async activateSession(session: AssistantSession, expectedProjectId = session.projectId, sequence = sessionLoadSequence) {
      if (session.projectId !== expectedProjectId || this.sessionProjectTarget !== expectedProjectId || sequence !== sessionLoadSequence) return
      eventSource?.close()
      eventSource = null
      eventSessionId = ''
      this.sessionId = session.id
      this.sessionProjectId = expectedProjectId
      localStorage.setItem(`finflow.assistant.session.${expectedProjectId}`, session.id)
      this.currentRequest = ''
      this.assistantMessage = ''
      this.plan = null
      this.context = null
      this.run = null
      this.timeline = []
      this.progress = 0
      this.progressLabel = ''
      this.streaming = false
      this.error = ''
      if (!this.busy) {
        this.interrupted = false
        this.interruptedAt = ''
        this.activeRequestId = ''
      }
      this.lastEventSequence = 0
      this.history = []
      this.historySessionId = ''
      await this.loadHistory(!this.busy)
      if (session.id !== this.sessionId || this.sessionProjectTarget !== expectedProjectId) return
      this.connectEvents()
    },
    async loadHistory(restoreLatestRun = true) {
      if (!this.sessionId) return
      const requestedSession = this.sessionId
      const [messages, events] = await Promise.all([
        api.listAssistantMessages(requestedSession),
        restoreLatestRun ? api.listAssistantEvents(this.sessionId) : Promise.resolve([]),
      ])
      if (requestedSession !== this.sessionId) return
      this.history = messages
      this.historySessionId = requestedSession
      if (!restoreLatestRun || !events.length) return

      const lastRequestIndex = events.findLastIndex(event => event.type === 'assistant.request.received')
      const latestEvents = lastRequestIndex >= 0 ? events.slice(lastRequestIndex) : []
      const lastUserIndex = messages.findLastIndex(message => message.role === 'USER')
      if (!latestEvents.length || lastUserIndex < 0) return

      this.currentRequest = messages[lastUserIndex].content
      const latestAssistant = messages.slice(lastUserIndex + 1).filter(message => message.role === 'ASSISTANT').at(-1)
      this.assistantMessage = latestAssistant?.content ?? ''
      this.history = messages.slice(0, lastUserIndex)
      this.timeline = []
      this.progress = 0
      this.progressLabel = ''
      this.lastEventSequence = 0
      for (const event of latestEvents) this.handleEvent(event, true)

      const planId = latestEvents.map(event => event.payload?.planId).findLast(value => typeof value === 'string')
      const runId = latestEvents.map(event => event.runId).findLast(value => typeof value === 'string')
      if (typeof planId === 'string') {
        try { this.plan = await api.getAssistantPlan(planId) } catch { /* history still remains readable */ }
      }
      if (typeof runId === 'string') {
        try { this.run = await api.getRun(runId) } catch { /* history still remains readable */ }
      }
      this.streaming = Boolean(this.run && ['QUEUED', 'RUNNING'].includes(this.run.status))
      if (!this.assistantMessage && this.run?.resultSummary) this.assistantMessage = this.run.resultSummary
    },
    connectEvents() {
      if (!this.sessionId || (eventSource && eventSessionId === this.sessionId)) return
      eventSource?.close()
      eventSessionId = this.sessionId
      this.eventConnection = 'connecting'
      eventSource = new EventSource(`/api/assistant/sessions/${this.sessionId}/events?after=${this.lastEventSequence}`)
      eventSource.onopen = () => { this.eventConnection = 'live' }
      for (const type of eventTypes) {
        eventSource.addEventListener(type, (raw) => {
          try { this.handleEvent(JSON.parse((raw as MessageEvent).data) as AssistantEvent) } catch { /* polling remains as fallback */ }
        })
      }
      eventSource.onerror = () => {
        this.eventConnection = 'reconnecting'
        this.streaming = Boolean(this.run && ['QUEUED', 'RUNNING'].includes(this.run.status))
      }
    },
    async syncEvents() {
      if (!this.sessionId) return
      try {
        const events = await api.listAssistantEvents(this.sessionId, this.lastEventSequence)
        for (const event of events) this.handleEvent(event)
      } catch { /* SSE remains primary; run polling will try again */ }
    },
    publishWorkbenchAction(action: Record<string, unknown>) {
      this.workbenchAction = action
      this.workbenchActionSequence += 1
      window.dispatchEvent(new CustomEvent('finflow:assistant-action', { detail: action }))
    },
    async synchronizeAgentProject(action: Record<string, unknown>) {
      const projectId = typeof action.projectId === 'string' ? action.projectId : ''
      if (!projectId || this.synchronizingAgentProjectId === projectId) return
      const projects = useProjectsStore()
      const sequence = ++this.projectSyncSequence
      this.activeTaskProjectId = projectId
      this.sessionProjectTarget = projectId
      if (projects.current?.id === projectId) {
        this.synchronizedAgentProjectId = projectId
        this.publishWorkbenchAction({ ...action, type: 'OPEN_PROJECT', projectId, refreshWorkspace: true })
        return
      }
      this.synchronizingAgentProjectId = projectId
      try {
        await projects.refresh(projectId)
        if (sequence !== this.projectSyncSequence || this.activeTaskProjectId !== projectId
            || projects.current?.id !== projectId) return
        this.synchronizedAgentProjectId = projectId
        this.publishWorkbenchAction({ ...action, type: 'OPEN_PROJECT', projectId, refreshWorkspace: true })
        const pendingProjectId = typeof this.pendingWorkbenchAction?.projectId === 'string'
          ? this.pendingWorkbenchAction.projectId : ''
        if (pendingProjectId === projectId) this.flushPendingWorkbenchAction()
      } finally {
        if (sequence === this.projectSyncSequence && this.synchronizingAgentProjectId === projectId) {
          this.synchronizingAgentProjectId = ''
        }
      }
    },
    flushPendingWorkbenchAction() {
      if (!this.pendingWorkbenchAction) return
      const action = this.pendingWorkbenchAction
      const projectId = typeof action.projectId === 'string' ? action.projectId : ''
      if (projectId && this.activeTaskProjectId && projectId !== this.activeTaskProjectId) {
        this.pendingWorkbenchAction = null
        return
      }
      if (projectId && useProjectsStore().current?.id !== projectId) return
      this.pendingWorkbenchAction = null
      this.publishWorkbenchAction(action)
    },
    visibleProjectId() {
      return this.activeTaskProjectId || this.synchronizedAgentProjectId
        || useProjectsStore().current?.id || this.sessionProjectTarget || this.sessionProjectId
    },
    handleEvent(event: AssistantEvent, replay = false) {
      if (event.sessionId !== this.sessionId || event.eventSeq <= this.lastEventSequence) return
      this.lastEventSequence = event.eventSeq
      if (!replay && ['assistant.run.canceled', 'agent.cancelled', 'assistant.run.failed'].includes(event.type)) {
        this.publishWorkbenchAction({ type: 'REFRESH_WORKSPACE', projectId: this.visibleProjectId(), refreshWorkspace: true })
      }
      if (!replay && event.type === 'assistant.step.completed' && event.runId && this.interruptedRuns.includes(event.runId)) {
        this.publishWorkbenchAction({ type: 'REFRESH_WORKSPACE', projectId: this.visibleProjectId(), refreshWorkspace: true })
      }
      if (event.runId && this.interruptedRuns.includes(event.runId)) return
      const payload = event.payload ?? {}
      if (event.type === 'assistant.request.received' && typeof payload.requestId === 'string' && (!this.activeRequestId || (replay && !this.busy))) this.activeRequestId = payload.requestId
      if (event.type === 'assistant.plan.ready' && ['AUTO', 'APPROVAL'].includes(String(payload.executionMode))) {
        this.activeExecutionMode = String(payload.executionMode) as 'AUTO' | 'APPROVAL'
      }
      if (this.interrupted && event.type !== 'agent.cancelled') return
      if (event.type === 'agent.message') {
        const message = typeof payload.message === 'string' ? payload.message : ''
        if (message) this.pushTimeline(`reply-${payload.activity_id || event.eventSeq}`, 'Agent 回复', message, 'info', event.createdAt, {
          eventType: event.type, kind: 'thinking', detail: message, technicalDetail: message, status: String(payload.status || 'running'),
        })
        return
      }
      const output = payload.output && typeof payload.output === 'object'
        ? payload.output as Record<string, unknown> : null
      const provenance = payload.provenance && typeof payload.provenance === 'object'
        ? payload.provenance as Record<string, unknown> : null
      const createdProjectId = typeof output?.createdProjectId === 'string' ? output.createdProjectId
        : typeof provenance?.createdProjectId === 'string' ? provenance.createdProjectId : ''
      // An observation is a durable recovery signal when SSE and polling race past the OPEN_PROJECT event.
      if (!replay && createdProjectId && useProjectsStore().current?.id !== createdProjectId) {
        void this.synchronizeAgentProject({ type: 'OPEN_PROJECT', projectId: createdProjectId, refreshWorkspace: true })
      }
      const value = Number(payload.progress)
      if (Number.isFinite(value)) {
        const reported = Math.max(0, Math.min(100, value))
        // Agent plans can grow and events can arrive late. Overall completion must never move backwards.
        this.progress = Math.max(this.progress, reported)
      }
      const message = String(payload.message ?? payload.result ?? payload.summary ?? '').trim()
      const title = String(payload.title ?? this.eventTitle(event.type)).trim()
      const publicProgress = workProgress({ type: event.type, message, phase: String(payload.phase ?? ''), toolName: String(payload.toolName ?? payload.tool ?? ''), status: String(payload.status ?? ''), error: typeof payload.error === 'string' ? payload.error : undefined })
      if (message) {
        this.progressLabel = publicProgress.detail
        this.streamLines.push(publicProgress.detail)
        this.streamLines = this.streamLines.slice(-12)
      }
      if (event.type === 'assistant.request.received' || event.type === 'assistant.run.queued' || event.type === 'assistant.run.started' || event.type === 'assistant.step.started') this.streaming = true
      if (event.type === 'assistant.confirmation.required' || event.type === 'agent.waiting_confirmation') this.streaming = false
      if (event.type === 'agent.plan_updated' || event.type === 'assistant.confirmation.required' || event.type === 'assistant.run.completed') {
        const planId = typeof payload.planId === 'string' ? payload.planId : this.plan?.id
        if (planId) void this.refreshPlan(planId)
      }
      if (event.type === 'assistant.run.completed') {
        this.streaming = false
        this.busy = false
        this.progress = 100
        if (message) this.assistantMessage = message
        if (event.runId) void this.refreshRun(event.runId)
        if (!replay) {
          this.publishWorkbenchAction({
            type: 'REFRESH_WORKSPACE',
            projectId: this.visibleProjectId(),
            refreshWorkspace: true,
          })
          this.flushPendingWorkbenchAction()
        }
      }
      if (event.type === 'assistant.run.failed' || event.type === 'agent.failed') {
        this.streaming = false
        this.busy = false
        this.error = String(payload.error ?? payload.message ?? 'Agent 未能完成这次任务')
        if (!replay) this.flushPendingWorkbenchAction()
        if (event.runId) void this.refreshRun(event.runId)
      }
      if (event.type === 'assistant.run.canceled' || event.type === 'agent.cancelled') {
        this.streaming = false
        this.busy = false
        this.interrupted = true
        this.interruptedAt = event.createdAt
        if (!replay) this.flushPendingWorkbenchAction()
        if (event.runId) void this.refreshRun(event.runId)
      }
      const uiAction = payload.uiAction
      if (!replay && event.type === 'assistant.step.completed' && uiAction && typeof uiAction === 'object') {
        const action = uiAction as Record<string, unknown>
        const targetProjectId = typeof action.projectId === 'string' ? action.projectId : ''
        const opensCreatedProject = action.type === 'OPEN_PROJECT' && Boolean(targetProjectId)
        const crossesProjectDuringRun = Boolean(targetProjectId && targetProjectId !== useProjectsStore().current?.id
          && event.runId && ['QUEUED', 'RUNNING', 'WAITING_CONFIRMATION'].includes(this.run?.status ?? 'RUNNING'))
        this.pushTimeline(`action-${event.eventSeq}`, '同步工作台', opensCreatedProject
          ? '新项目已经创建，正在打开并继续处理'
          : crossesProjectDuringRun
          ? '新项目已经准备好，任务完成后会自动打开'
          : '正在把这一步的结果呈现在左侧工作区', 'info', event.createdAt)
        if (opensCreatedProject) void this.synchronizeAgentProject(action)
        else if (crossesProjectDuringRun) this.pendingWorkbenchAction = action
        else this.publishWorkbenchAction(action)
      }
      const isPublicActivity = event.type.startsWith('agent.')
        || event.type === 'assistant.request.received'
        || event.type === 'assistant.context.started'
        || event.type === 'assistant.confirmation.required'
      const activityId = typeof payload.activity_id === 'string' ? payload.activity_id
        : typeof payload.activityId === 'string' ? payload.activityId : ''
      if (isPublicActivity && title && message) this.pushTimeline(activityId ? `${event.type}:${activityId}` : `event-${event.eventSeq}`, publicProgress.title, publicProgress.detail,
          payload.error || String(payload.status).toLowerCase() === 'failed' || event.type.includes('failed') || event.type.includes('confirmation') ? 'warning' : event.type.endsWith('completed') ? 'success' : 'info',
          event.createdAt, {
            technicalDetail: eventTechnicalDetail(payload, message),
            kind: this.eventKind(event.type),
            eventType: event.type,
            toolName: typeof payload.toolName === 'string' ? payload.toolName : typeof payload.tool === 'string' ? payload.tool : undefined,
            argumentSummary: typeof payload.argumentSummary === 'string' ? payload.argumentSummary : undefined,
            resultSummary: typeof payload.resultSummary === 'string' ? payload.resultSummary : typeof payload.result === 'string' ? payload.result : undefined,
            provenanceSummary: this.summarizeProvenance(payload.provenance),
            error: typeof payload.error === 'string' ? payload.error : undefined,
            status: typeof payload.status === 'string' ? payload.status : undefined,
            progress: Number.isFinite(value) ? value : undefined,
          })
    },
    eventKind(type: string): TimelineItem['kind'] {
      if (type.includes('thinking')) return 'thinking'
      if (type.includes('planning') || type.includes('plan_updated')) return 'planning'
      if (type.includes('skill')) return 'skill'
      if (type.includes('tool_search') || type.includes('tool_call') || type.includes('executing')) return 'tool'
      if (type.includes('observation')) return 'observation'
      if (type.includes('confirmation')) return 'confirmation'
      if (type.includes('generating')) return 'generation'
      if (type.includes('completed') || type.includes('failed') || type.includes('cancel')) return 'result'
      return 'thinking'
    },
    summarizeProvenance(value: unknown) {
      if (!value || typeof value !== 'object') return undefined
      const provenance = value as Record<string, unknown>
      const parts = [provenance.sourceName, provenance.url, provenance.resourceId,
        typeof provenance.toolCount === 'number' ? `${provenance.toolCount} 次工具调用` : undefined]
        .filter(item => typeof item === 'string' && item.trim()) as string[]
      return parts.length ? parts.join(' · ') : undefined
    },
    eventTitle(type: string) {
      if (type === 'agent.thinking_summary') return '正在思考'
      if (type === 'agent.planning') return '制定计划'
      if (type === 'agent.skill_loading') return '加载 Skill'
      if (type === 'agent.tool_search') return '搜索工具'
      if (type === 'agent.tool_call') return '调用工具'
      if (type === 'agent.executing') return '执行中'
      if (type === 'agent.observation') return '读取结果'
      if (type === 'agent.plan_updated') return '计划已调整'
      if (type === 'agent.waiting_confirmation') return '等待确认'
      if (type === 'agent.generating') return '整理结果'
      if (type === 'agent.retrying') return '重试'
      if (type === 'agent.completed') return '已完成'
      if (type === 'agent.failed') return '失败'
      if (type === 'agent.cancelled') return '已停止'
      if (type === 'assistant.request.received') return '理解需求'
      if (type === 'assistant.context.started') return '读取当前工作'
      if (type === 'assistant.planning.started') return '理解意图与选择能力'
      if (type === 'assistant.plan.ready') return '计划已准备好'
      if (type === 'assistant.confirmation.required') return '等待确认'
      if (type === 'assistant.run.queued') return '准备处理'
      if (type === 'assistant.run.started') return '开始处理'
      if (type === 'assistant.run.completed') return '处理完成'
      if (type === 'assistant.run.failed') return '处理未完成'
      if (type === 'assistant.run.canceled') return '处理已停止'
      if (type === 'assistant.rollback.completed') return '已撤销'
      return '当前步骤'
    },
    pushTimeline(id: string, title: string, detail: string, tone: TimelineItem['tone'], time = new Date().toISOString(), extra: Partial<TimelineItem> = {}) {
      const existing = this.timeline.find(item => item.id === id)
      if (existing) {
        Object.assign(existing, { title: businessText(title, '处理当前工作'), detail: businessText(detail), tone,
          time, technicalDetail: detail, ...extra })
        return
      }
      const latest = this.timeline.at(-1)
      if (latest?.title === title && latest.detail === detail) return
      this.timeline.push({ id, title: businessText(title, '处理当前工作'), detail: businessText(detail), tone, time, kind: 'thinking', technicalDetail: detail, ...extra })
      this.timeline.sort((left, right) => new Date(left.time).getTime() - new Date(right.time).getTime())
    },
    async refreshPlan(planId: string) {
      try {
        const plan = await api.getAssistantPlan(planId)
        if (this.plan?.id === planId) this.plan = plan
      } catch { /* the run poll remains authoritative if a refresh races an update */ }
    },
    async refreshRun(runId: string) {
      const sessionId = this.sessionId
      const requestId = this.activeRequestId
      try {
        const run = await api.getRun(runId)
        if (this.sessionId !== sessionId || this.activeRequestId !== requestId
          || (this.run && this.run.id !== runId)) return
        if (!this.run || this.run.id === runId) this.run = run
        if (['SUCCEEDED', 'FAILED', 'CANCELED', 'ROLLED_BACK'].includes(run.status)) {
          this.streaming = false
          this.busy = false
        }
      } catch { /* the normal run poll remains authoritative */ }
    },
    async send(projectId: string, requestText?: string) {
      const text = (requestText ?? this.input).trim()
      if (!text || this.busy || this.stopping || (this.run && ['QUEUED', 'RUNNING', 'WAITING_CONFIRMATION'].includes(this.run.status))) return
      const requestSlot = `assistant:${projectId}`
      const requestId = pendingRequest(requestSlot, JSON.stringify({ text, mode: this.executionMode, selection: this.selection, page: this.pageContext }))
      let acknowledged = false
      this.activeRequestId = requestId
      this.projectSyncSequence += 1
      this.activeTaskProjectId = projectId
      this.synchronizingAgentProjectId = ''
      this.synchronizedAgentProjectId = useProjectsStore().current?.id === projectId ? projectId : ''
      this.interrupted = false
      this.interruptedAt = ''
      const hadCurrentRequest = Boolean(this.currentRequest)
      this.input = ''
      this.busy = true
      this.error = ''
      this.assistantMessage = ''
      this.plan = null
      this.run = null
      this.timeline = []
      this.progress = 2
      this.progressLabel = '正在接收你的需求'
      this.streaming = true
      this.streamLines = ['正在接收你的需求']
      this.pendingWorkbenchAction = null
      this.activeExecutionMode = this.executionMode
      try {
        await this.ensureSession(projectId)
        if (!this.sessionId || this.sessionProjectId !== projectId || this.sessionProjectTarget !== projectId) {
          throw new Error('项目已切换，请在当前项目重新发送这条消息')
        }
        if (hadCurrentRequest) await this.loadHistory(false)
        this.currentRequest = text
        if (this.interrupted) return
        const response = await api.sendMessage(this.sessionId, projectId, text, this.pageContext, this.selection ?? undefined, this.executionMode, requestId)
        if (this.activeRequestId !== requestId) return
        acknowledged = true; clearPendingRequest(requestSlot)
        this.assistantMessage = response.assistantMessage
        this.plan = response.plan
        this.context = response.context
        this.run = response.run ?? null
        await this.syncEvents()
        if (!response.plan || this.interrupted || this.stopping) {
          if (!response.plan) { this.interrupted = true; this.interruptedAt ||= new Date().toISOString() }
          this.streaming = false
          return
        }
        if (!this.timeline.some(item => item.title === '计划已准备好')) this.pushTimeline(
          `plan-${response.plan.id}`, '计划已准备好',
          this.needsConfirmation ? '请检查会修改的内容' : '只读取和生成草稿，可直接进行',
          this.needsConfirmation ? 'warning' : 'info')
        if (this.needsConfirmation) {
          this.streaming = false
          this.progressLabel = '计划已准备好，等待你确认'
        }
        if (this.run) await this.watchRun()
      } catch (error) {
        if (this.activeRequestId !== requestId || this.interrupted) return
        if (!acknowledged && !this.input) this.input = text
        this.error = error instanceof Error ? error.message : '助手暂时没有完成请求'
        this.progressLabel = '本次任务未完成'
        this.progress = 100
        this.streaming = false
      } finally {
        if (this.activeRequestId === requestId) this.busy = false
      }
    },
    async confirm(rememberBrowserAuthorization = false) {
      if (!this.plan || this.busy) return
      const requestId = this.activeRequestId
      const planId = this.plan.id
      this.busy = true
      this.error = ''
      this.streaming = true
      this.progressLabel = '正在确认并恢复任务'
      try {
        const latestPlan = await api.getAssistantPlan(planId)
        if (this.activeRequestId !== requestId || this.interrupted) return
        this.plan = latestPlan
        const versions = this.context?.resourceVersions ?? await api.planInputVersions(planId)
        if (this.activeRequestId !== requestId || this.interrupted || this.plan?.id !== planId) return
        const confirmed = await api.confirmPlan(latestPlan, versions, rememberBrowserAuthorization)
        if (this.activeRequestId !== requestId || this.interrupted) return
        this.run = confirmed
        this.pushTimeline(`confirmed-${this.run.id}`, '已确认，开始处理', '原内容会保留', 'info')
        await this.watchRun()
      } catch (error) {
        if (this.activeRequestId !== requestId || this.interrupted) return
        this.error = error instanceof Error ? error.message : '计划没有执行'
        this.streaming = false
      } finally {
        if (this.activeRequestId === requestId) this.busy = false
      }
    },
    async watchRun() {
      if (!this.run) return
      const runId = this.run.id
      const requestId = this.activeRequestId
      for (let attempt = 0; attempt < 1200; attempt += 1) {
        let updated: Run
        try { updated = await api.getRun(runId); if (this.activeRequestId === requestId) { this.error = ''; this.eventConnection = 'live' } }
        catch {
          if (this.activeRequestId !== requestId || this.interrupted) return
          this.eventConnection = 'reconnecting'; this.progressLabel = '连接暂时中断，正在恢复执行状态；请勿重复提交。'
          await new Promise(resolve => window.setTimeout(resolve, 2000)); continue
        }
        if (this.activeRequestId !== requestId || this.run?.id !== runId || this.interrupted) return
        this.run = updated
        const createdProjectId = typeof updated.result?.createdProjectId === 'string' ? updated.result.createdProjectId : ''
        if (createdProjectId && useProjectsStore().current?.id !== createdProjectId) {
          await this.synchronizeAgentProject({ type: 'OPEN_PROJECT', projectId: createdProjectId, refreshWorkspace: true })
        }
        await this.syncEvents()
        if (['SUCCEEDED', 'FAILED', 'CANCELED', 'ROLLED_BACK', 'WAITING_CONFIRMATION'].includes(this.run.status)) break
        await new Promise((resolve) => window.setTimeout(resolve, 1000))
      }
      await this.syncEvents()
      await this.refreshPlan(this.run.planId)
      if (this.run.status === 'WAITING_CONFIRMATION') {
        this.streaming = false
        this.progressLabel = this.run.resultSummary || '等待确认后继续执行'
        return
      }
      if (this.run.status === 'SUCCEEDED') {
        this.progress = 100
        this.progressLabel = this.run.resultSummary
        this.assistantMessage = this.run.resultSummary
        this.streaming = false
        this.pushTimeline(`completed-${this.run.id}`, '处理完成', this.run.resultSummary, 'success')
        const assistantResponse = typeof this.run.result?.assistantResponse === 'string' ? this.run.result.assistantResponse : ''
        if (assistantResponse) this.assistantMessage = assistantResponse
        const createdProjectId = typeof this.run.result?.createdProjectId === 'string' ? this.run.result.createdProjectId : ''
        if (createdProjectId && useProjectsStore().current?.id !== createdProjectId) {
          await this.synchronizeAgentProject({ type: 'OPEN_PROJECT', projectId: createdProjectId, refreshWorkspace: true })
        }
        this.flushPendingWorkbenchAction()
        const uiAction = this.run.result?.uiAction
        if (uiAction && typeof uiAction === 'object') {
          const action = uiAction as Record<string, unknown>
          const alreadyOpen = action.type === 'OPEN_PROJECT' && typeof action.projectId === 'string'
            && useProjectsStore().current?.id === action.projectId
          if (!alreadyOpen) {
            this.pushTimeline(`action-final-${this.run.id}`, '同步工作台', '已将最终结果呈现在工作区', 'success')
            this.publishWorkbenchAction(action)
          }
        }
      } else if (['FAILED', 'CANCELED'].includes(this.run.status)) {
        this.streaming = false
        this.pushTimeline(`ended-${this.run.id}`, '处理未完成', this.run.resultSummary || '可以检查后重新执行', 'warning')
      }
    },
    async cancel() {
      if (!this.canInterrupt || this.stopping) return
      this.stopping = true
      try {
        if (this.run) {
          this.run = await api.cancelAssistantRun(this.run.id)
          if (this.run.status !== 'CANCELED') return
        } else if (this.plan) {
          const result = await api.cancelAssistantPlan(this.plan.id)
          if (result.status !== 'CANCELED') return
          this.plan = await api.getAssistantPlan(this.plan.id)
        } else if (this.sessionId && this.activeRequestId) {
          await api.interruptAssistantRequest(this.sessionId, this.activeRequestId)
          const refreshedRun = this.run as Run | null
          if (refreshedRun) this.run = await api.getRun(refreshedRun.id)
          if (this.run && this.run.status !== 'CANCELED') return
        }
        this.interrupted = true
        this.interruptedAt ||= new Date().toISOString()
        if (this.run) this.interruptedRuns.push(this.run.id)
        this.streaming = false
        if (this.plan || this.run) this.busy = false
        this.error = ''
        this.progressLabel = this.run
          ? '已中断，后续步骤不会继续。已完成的修改会保留，正在提交的操作可能仍会完成。'
          : '已中断本次请求，未开始执行操作。可以继续发送新的要求。'
        this.pushTimeline(`canceled-${this.run?.id || this.activeRequestId || this.plan?.id}`, '已中断', this.progressLabel, 'warning')
        if (this.plan) await this.refreshPlan(this.plan.id)
      } catch (error) {
        this.error = error instanceof Error ? error.message : '任务暂时无法停止'
      } finally {
        this.stopping = false
      }
    },
    async rollback() {
      if (!this.run || this.run.status !== 'SUCCEEDED') return
      this.run = await api.rollback(this.run.id)
      this.pushTimeline(`rollback-${this.run.id}`, '已撤销', '已恢复到执行前版本', 'success')
    },
  },
})
