<script setup lang="ts">
import { personalRoute } from '../teamops/teamAgent'
import PersonalAnswer from '../teamops/PersonalAnswer.vue'
import { meetingLookup, workFollowup } from '../teamops/assistantQuery'
import RunTokenUsage from "./RunTokenUsage.vue"
import { useDraft } from '../composables/useDraft'
import { toRef } from 'vue'
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import {
  Activity, AlertCircle, Bot, BrainCircuit, CheckCircle2,
  ChevronDown, ChevronRight, FileOutput, History, ListChecks,
  MessageSquarePlus, PanelRightClose, RotateCcw, Search, ShieldCheck,
  Sparkles, Zap,
} from 'lucide-vue-next'
import { useAssistantStore } from '../stores/assistant'
import { api, type AssistantMessage, type Project } from '../api/client'
import { businessError, businessText } from '../domain/workProgress'
import AssistantModelSettings from './AssistantModelSettings.vue'
import BrowserAuthorizations from './BrowserAuthorizations.vue'
import BrowserTaskHandoff from './BrowserTaskHandoff.vue'
import BrowserAgentTasks from './BrowserAgentTasks.vue'
import AssistantRichText from './AssistantRichText.vue'
import AgentMessage from './AgentMessage.vue'
import CanvasAction from './CanvasAction.vue'
import AgentComposer from './AgentComposer.vue'
import AgentCrewDesk from './AgentCrewDesk.vue'
import AgentConversation from './AgentConversation.vue'
import { assistantElapsed } from '../domain/assistantElapsed'
import { workSharing, type WorkShareState, type WorkConversationTurn } from '../api/workSharing'

const props = defineProps<{ account: string; project: Project | null; combinedInbox?: boolean; deferSession?: boolean; shared?: boolean; sharedTitle?: string; shareState?: WorkShareState }>()
const emit = defineEmits<{ workCreated: [sessionId: string]; workSelected: [sessionId: string]; sharedUpdated: []; openSharedArtifact: [id: string]; openBrowserView: [taskId: string]; browserViewEnded: [taskId: string] }>()
const sharedInput = ref(''), sharedError = ref(''), sharedBusy = ref(false)
const sharedTurns = ref<WorkConversationTurn[]>([])
let sharedRequest = '', submittedText = ''
let sharedHistoryGeneration = 0
const sharedRuns = computed(() => [...(props.shareState?.fixed.runs ?? [])].filter(r => r.actor === props.shareState?.viewer && !sharedTurns.value.some(t => t.runId === r.id)).reverse())
function turnRun(turn: WorkConversationTurn) { return props.shareState?.fixed.runs.find(r => r.id === turn.runId) }
function turnReply(turn: WorkConversationTurn) {
  const run = turnRun(turn)
  if (run?.status === 'SUCCEEDED') return '本轮处理已结束，请在工作区查看业务进展和成果。'
  if (run?.status === 'FAILED') return run.error || '本轮未完成，已保留之前的成果。'
  if (run?.status === 'CANCELED') return '本轮已中止，未自动重新执行。'
  return turn.reply
}
async function loadSharedTurns() {
  const id = props.shareState?.id
  if (!id) return
  const generation = ++sharedHistoryGeneration
  try { const turns = await workSharing.messages(id); if (props.shareState?.id === id && generation === sharedHistoryGeneration) sharedTurns.value = turns }
  catch (e) { if (props.shareState?.id === id && generation === sharedHistoryGeneration) sharedError.value = e instanceof Error ? e.message : '对话读取失败' }
}
watch(() => props.shareState, () => { void loadSharedTurns() }, { immediate: true })
function sharedArtifact(run: WorkShareState['fixed']['runs'][number]) { return run.businessStages?.at(-1)?.outputs.find(o => o.role === 'PRIMARY') }
const activeSharedRun = computed(() => props.shareState?.fixed.runs.find(r => ['QUEUED', 'RUNNING', 'WAITING_INPUT', 'CANCEL_REQUESTED'].includes(r.status)))
const canStopShared = computed(() => !!activeSharedRun.value && (props.shareState?.permission === 'OWNER' || activeSharedRun.value.actor === props.shareState?.viewer))
watch(() => props.shareState?.id, () => { sharedHistoryGeneration++; sharedInput.value = ''; sharedError.value = ''; sharedRequest = ''; sharedTurns.value = []; sharedBusy.value = false; void loadSharedTurns() })
async function sendShared() {
  const state = props.shareState, text = sharedInput.value.trim()
  if (!state || !text || sharedBusy.value || sharedTurns.value.some(t => t.status === 'PENDING')) return
  sharedBusy.value = true; sharedError.value = ''
  if (!sharedRequest || submittedText !== text) { sharedRequest = crypto.randomUUID(); submittedText = text }
  try {
    const turn = await workSharing.converse(state.id, text, sharedRequest)
    if (props.shareState?.id !== state.id) return
    sharedHistoryGeneration++
    sharedRequest = ''; if (turn.status !== 'FAILED' && sharedInput.value.trim() === text) sharedInput.value = ''
    sharedTurns.value = [...sharedTurns.value.filter(t => t.id !== turn.id), turn]
    emit('sharedUpdated')
  }
  catch (e) { if (props.shareState?.id === state.id) sharedError.value = e instanceof Error ? e.message : '提交失败' }
  finally { if (props.shareState?.id === state.id) sharedBusy.value = false }
}
async function stopShared() {
  if (!props.shareState || !activeSharedRun.value || !canStopShared.value) return
  try { await workSharing.cancel(props.shareState.id, activeSharedRun.value.id); emit('sharedUpdated') }
  catch (e) { sharedError.value = e instanceof Error ? e.message : '中止失败' }
}
function focusShared() { void nextTick(() => composer.value?.focus()) }
const assistant = useAssistantStore()
useDraft(() => `assistant:${assistant.sessionProjectId}:${assistant.sessionId}`, toRef(assistant, 'input'))
const composer = ref<InstanceType<typeof AgentComposer> | null>(null)

const crewDesk = ref<InstanceType<typeof AgentCrewDesk>>()
const canMention = computed(() => !!(props.project && !props.shared && assistant.sessionId
  && assistant.sessionProjectId === props.project.id && !assistant.canInterrupt && !browserAgentActive.value))
async function mentionMembers() {
  await nextTick()
  if (canMention.value) crewDesk.value?.openMembers()
}

function appendCrew(text: string) {
  if (props.shared || !props.project || assistant.sessionProjectId !== props.project.id || assistant.canInterrupt) return
  const combined = assistant.input ? assistant.input + '\n\n' + text : text
  if (combined.length > 60000) {
    assistant.error = '合并后超过 60000 字，请精简草稿后再追加。'
    return
  }
  assistant.input = combined
  void nextTick(() => composer.value?.focus())
}
const creatingWork = ref(false)
async function createWork() {
  if (!props.project || props.shared || creatingWork.value || controlsLocked.value || assistant.canInterrupt || assistant.stopping) return
  const projectId = props.project.id, previousSession = assistant.sessionId
  creatingWork.value = true
  try {
    await assistant.createNewSession(projectId)
    if (props.project?.id !== projectId || props.shared || assistant.sessionId === previousSession) return
    assistant.setWorkbenchContext('project-home', props.project.name)
    emit('workCreated', assistant.sessionId)
    creatingWork.value = false
    await nextTick()
    composer.value?.focus()
  } catch (e) { assistant.error = e instanceof Error ? e.message : '新工作流创建失败，请重试' }
  finally { creatingWork.value = false }
}
const conversation = ref<InstanceType<typeof AgentConversation> | null>(null)
const showEvents = ref(false)
const hasBrowserAgentTasks = ref(false)
const browserAgentActive = ref(false)
const browserTasks = ref<Awaited<ReturnType<typeof api.browserAgentTasks>>>([])
watch(() => assistant.sessionId, () => { browserTasks.value = [] })
const autoOpenedBrowserTasks = new Set<string>()
function updateBrowserTasks(tasks: Awaited<ReturnType<typeof api.browserAgentTasks>>) {
  browserTasks.value = tasks
  if (props.shared) return
  for (const task of tasks) if (autoOpenedBrowserTasks.has(task.id) && ['completed','failed','canceled','rejected'].includes(task.status.state)) emit('browserViewEnded',task.id)
  const current = tasks.find(t => t.metadata?.remoteViewer?.available && !autoOpenedBrowserTasks.has(t.id))
  if (current) { autoOpenedBrowserTasks.add(current.id); emit('openBrowserView', current.id) }
}
const stoppingAll = ref(false)
async function stopCurrentTask() {
  if (stoppingAll.value) return
  const session = assistant.sessionId
  stoppingAll.value = true
  try {
    await assistant.cancel()
    if (session) {
      const tasks = await api.browserAgentTasks(session)
      for (const task of tasks.filter(t => ['submitted', 'working', 'input-required', 'auth-required'].includes(t.status.state))) {
        await api.browserAgentControl(task.id, 'cancel', task.metadata?.promptId)
      }
    }
    if (session === assistant.sessionId) browserAgentActive.value = false
  } catch (e) { assistant.error = e instanceof Error ? e.message : '任务暂时无法停止' }
  finally { stoppingAll.value = false }
}
const historyExpanded = ref(false)
const now = ref(Date.now())
let clockTimer: number | undefined

type HistoryTurn = { id: string; user?: AssistantMessage; assistant: AssistantMessage[] }

function historicalBrowserTasks(turn: HistoryTurn) {
  const traces = new Set(turn.assistant.map(message => message.traceId))
  return browserTasks.value.filter(task =>
    ['completed', 'failed', 'canceled', 'rejected'].includes(task.status.state)
    && task.conversationTraceIds?.some(trace => traces.has(trace)))
}

const contextLabel = computed(() => assistant.selection?.range.join('、') || assistant.contextTitle || '项目概览')
const running = computed(() => !assistant.interrupted && (['QUEUED', 'RUNNING'].includes(assistant.run?.status ?? '') || assistant.streaming))
const waitingConfirmation = computed(() => assistant.needsConfirmation && (!assistant.run || assistant.run.status === 'WAITING_CONFIRMATION'))
const pendingApprovalSteps = computed(() => assistant.plan?.steps.filter(step => step.requiresConfirmation && step.status === 'PENDING') ?? [])
const rememberBrowserAuthorization = ref(true)
const hasBrowserAuthorization = computed(() => pendingApprovalSteps.value.some(step => ['browser.open', 'browser.commit', 'browser.delegate'].includes(step.tool)))
const hasDomainAuthorization = computed(() => pendingApprovalSteps.value.some(step => step.tool === 'browser.delegate'))
watch(() => assistant.plan?.planHash, () => { rememberBrowserAuthorization.value = true })
const working = ref(false)
const controlsLocked = computed(() => working.value || assistant.busy || waitingConfirmation.value
  || ['QUEUED', 'RUNNING'].includes(assistant.run?.status ?? ''))
const displayedExecutionMode = computed(() => running.value || waitingConfirmation.value
  ? assistant.activeExecutionMode || assistant.executionMode
  : assistant.executionMode)
const workflowReceipt = computed(() => {
  const receipt = assistant.workflowReceipt
  return receipt && assistant.run?.status === 'SUCCEEDED' && receipt.session === assistant.sessionId
    && receipt.run === assistant.run.result?.fixedRunId ? receipt : null
})
const taskState = computed(() => {
  const receipt = workflowReceipt.value
  if (receipt) return { code: receipt.status === 'SUCCEEDED' ? 'completed' : receipt.status === 'FAILED' ? 'failed'
    : receipt.status === 'CANCELED' ? 'canceled' : 'running', label: receipt.label, detail: receipt.message }
  if (assistant.stopping) return { code: 'running', label: '正在中断', detail: '正在停止后续处理' }
  if (assistant.interrupted) return { code: 'canceled', label: '已中断', detail: assistant.progressLabel || '已停止本次处理，可以继续发送新的要求' }
  if (assistant.error || assistant.run?.status === 'FAILED') return { code: 'failed', label: '未完成', detail: businessError(assistant.error || assistant.run?.resultSummary || '执行遇到问题') }
  if (assistant.run?.status === 'CANCELED') return { code: 'canceled', label: '已停止', detail: '后续步骤没有继续执行' }
  if (assistant.run?.status === 'ROLLED_BACK') return { code: 'completed', label: '已撤销', detail: '已恢复到执行前状态' }
  if (assistant.run?.status === 'SUCCEEDED' && assistant.run.result?.workStatus === 'REVIEW_ONLY') return { code: 'completed', label: '已核对资料', detail: '本轮未执行新的操作' }
  if (assistant.run?.status === 'SUCCEEDED' && assistant.run.result?.workStatus === 'DELEGATED') return { code: 'waiting', label: '网页操作', detail: '执行状态与需要你处理的事项显示在输入框上方' }
  if (assistant.run?.status === 'SUCCEEDED' && assistant.run.result?.workStatus === 'WAITING_INPUT') return { code: 'waiting', label: '需要你的输入', detail: assistant.run.resultSummary }
  if (assistant.run?.status === 'SUCCEEDED') return { code: 'completed', label: '本轮处理已结束', detail: '' }
  if (waitingConfirmation.value) return { code: 'waiting', label: '等待确认', detail: assistant.run?.resultSummary || '确认后会继续修改工作台' }
  if (assistant.run?.status === 'QUEUED') return { code: 'running', label: '准备执行', detail: assistant.progressLabel }
  if (assistant.streaming || assistant.busy) return { code: 'running', label: assistant.plan ? '正在执行' : '正在分析', detail: assistant.progressLabel }
  if (assistant.plan) return { code: 'ready', label: '计划就绪', detail: assistant.plan.summary }
  return { code: 'idle', label: '就绪', detail: '' }
})
const latestActivity = computed(() => assistant.timeline.at(-1))
const liveReply = computed(() => assistant.timeline.findLast(item => item.eventType === 'agent.message')?.detail || '')

const activeStep = computed(() => assistant.plan?.steps.find(step => stepState(step.order) === 'running'))

const elapsedLabel = computed(() => {
  return assistantElapsed(now.value, assistant.run, assistant.timeline, assistant.interruptedAt, waitingConfirmation.value)
})
const historyTurns = computed<HistoryTurn[]>(() => {
  const turns: HistoryTurn[] = []
  for (const message of assistant.history) {
    if (message.role === 'USER') {
      turns.push({ id: message.id, user: message, assistant: [] })
      continue
    }
    if (message.role !== 'ASSISTANT') continue
    const current = turns.at(-1)
    if (current) current.assistant.push(message)
    else turns.push({ id: message.id, assistant: [message] })
  }
  return turns
})

function stepState(order: number) {
  const persisted = assistant.plan?.steps.find(step => step.order === order)?.status
  if (persisted === 'SUCCEEDED') return 'completed'
  if (persisted === 'FAILED') return 'failed'
  if (persisted === 'CANCELED') return 'canceled'
  const status = assistant.run?.status
  const current = assistant.run?.currentStep ?? 0
  if (status === 'SUCCEEDED' || status === 'ROLLED_BACK') return 'completed'
  if (order < current) return 'completed'
  if (order === current && status === 'FAILED') return 'failed'
  if (order === current && status === 'CANCELED') return 'canceled'
  if (order === current && ['QUEUED', 'RUNNING'].includes(status ?? '')) return 'running'
  return 'pending'
}
function activityIcon(kind: string) {
  if (kind === 'planning') return ListChecks
  if (kind === 'skill') return History
  if (kind === 'tool') return Search
  if (kind === 'observation') return CheckCircle2
  if (kind === 'confirmation') return ShieldCheck
  if (kind === 'generation') return FileOutput
  if (kind === 'result') return CheckCircle2
  return BrainCircuit
}
function activityStatus(item: (typeof assistant.timeline)[number]) {
  if (item.error || item.status === 'failed') return '失败'
  if (item.status === 'waiting') return '待确认'
  if (item.status === 'completed' || item.tone === 'success') return '完成'
  return running.value && item.id === latestActivity.value?.id ? '进行中' : '已记录'
}
function lastAssistant(turn: HistoryTurn) { return turn.assistant.at(-1) }
function earlierAssistant(turn: HistoryTurn) { return turn.assistant.slice(0, -1) }
function insertPrompt(text: string) {
  if (!props.project || assistant.input || assistant.canInterrupt || assistant.sessionProjectId !== props.project.id) return
  assistant.input = text
  focusShared()
}
// Workspace-only reads must not become project messages or be forwarded to a project model.
const personalPanel = ref<InstanceType<typeof PersonalAnswer>>()
const goal = ref(false)
const personal = ref('')
const preferredTeam = ref('')
const personalTurn = ref(0)
let pendingQuestion = ''
let projectFollowup = false
function answered(turn: number, filter?: string) {
  if (turn === personalTurn.value) projectFollowup = filter === 'WETASK_PROJECTS'
  if (turn === personalTurn.value && assistant.input.trim() === pendingQuestion) assistant.input = ''
}
watch(() => [props.account, props.project?.id, props.shared, assistant.sessionId, assistant.currentRequest], () => {
  personal.value = preferredTeam.value = ''
})
function send() {
  if (!props.project || controlsLocked.value || assistant.stopping) return
  const text = assistant.input.trim()
  if (!text) return
  const query = workFollowup(text,meetingLookup(personal.value), !!personal.value && projectFollowup)
  const privateTurn = !props.shared && !assistant.selection && !assistant.busy && !waitingConfirmation.value
  const active = !!personal.value && goal.value
  const route = privateTurn ? personalRoute(query, active) : 'project'
  if (route === 'goal' && active) {
    if (personalPanel.value?.submit(text)) pendingQuestion = text
    return
  }
  if (route !== 'project') {
    goal.value = route === 'goal'
    projectFollowup = false
    personal.value = query
    personalTurn.value++
    pendingQuestion = text
    void nextTick(() => conversation.value?.latest(true))
    return
  }
  personal.value = ''
  void assistant.send(props.project.id, text)
}
async function continueBrowserTask(conversationId: string, browserSession: string) {
  if (!props.project || assistant.sessionId !== conversationId || controlsLocked.value || assistant.stopping) return
  const draft = assistant.input
  const pending = assistant.send(props.project.id,
    `我已完成网站中的人工操作，并通过平台按钮交还了浏览器控制权。请使用原浏览器会话 ${browserSession}，先观察并核验当前页面，再继续本对话的原任务；不要重新登录或重新打开网站，不要重复提交已执行的操作，对外提交仍按原授权规则确认。`)
  assistant.input = draft
  await pending
}
async function switchSession(event: Event) {
  const sessionId = (event.target as HTMLSelectElement).value
  await assistant.switchSession(sessionId)
  if (assistant.sessionId === sessionId && props.project?.id === assistant.sessionProjectId) emit('workSelected', sessionId)
}
function clock(value: string) {
  const date = new Date(value)
  return Number.isNaN(date.getTime()) ? '' : date.toLocaleTimeString('zh-CN', { hour: '2-digit', minute: '2-digit' })
}
function toggleActivities() { showEvents.value = !showEvents.value }
watch(() => assistant.open, open => { if (open) void conversation.value?.latest(true) })
watch(() => assistant.currentRequest, () => { showEvents.value = false })
watch(() => props.shared ? undefined : props.project?.id, projectId => {
  if (projectId && !props.deferSession && !assistant.canInterrupt) void assistant.ensureSession(projectId).catch(e => { assistant.error = e instanceof Error ? e.message : '对话未能打开' })
}, { immediate: true })
onMounted(() => {
  window.addEventListener('finflow:focus-shared-input', focusShared)
  window.addEventListener('finflow:focus-agent-input', focusShared)
  clockTimer = window.setInterval(() => { now.value = Date.now() }, 1000)

})
onBeforeUnmount(() => {
  window.removeEventListener('finflow:focus-shared-input', focusShared)
  window.removeEventListener('finflow:focus-agent-input', focusShared)
  if (clockTimer !== undefined) window.clearInterval(clockTimer)
})
</script>

<template>
  <button v-if="!assistant.open" class="assistant-launcher" type="button" title="打开 AI 助手" @click="assistant.open = true"><Sparkles :size="19"/></button>
  <aside v-show="assistant.open" class="assistant-drawer assistant-codex-panel agent-panel-restored" aria-label="AI 助手">
    <header class="assistant-header" :class="{ 'assistant-header-shared': shared }">
      <div class="assistant-heading-row">
        <div>
          <div class="assistant-title"><Bot :size="18" /> Agent</div>
          <p :title="shared ? sharedTitle : `${props.project?.name ?? ''} / ${contextLabel}`"><span class="assistant-context-status"></span><span class="assistant-context-label">{{ shared ? sharedTitle : `${props.project?.name ?? ''} / ${contextLabel}` }}</span></p>
        </div>
        <div class="assistant-header-actions">
          <div v-if="!shared" class="assistant-mode-switch" role="group" aria-label="Agent 执行模式">
            <button type="button" :class="{ active: displayedExecutionMode === 'AUTO' }" :disabled="controlsLocked" title="按需求自动推进工作，遇到网页示范、登录和验收时会提醒你" @click="assistant.setExecutionMode('AUTO')"><Zap :size="13" />自动执行</button>
            <button type="button" :class="{ active: displayedExecutionMode === 'APPROVAL' }" :disabled="controlsLocked" title="执行前逐步确认，网页操作按页面提示办理" @click="assistant.setExecutionMode('APPROVAL')"><ShieldCheck :size="13" />逐步确认</button>
          </div>
          <button class="icon-button assistant-collapse-button" type="button" title="收起助手" @click="assistant.open = false"><PanelRightClose :size="18" /></button>
        </div>
      </div>
      <div v-if="!shared" class="assistant-control-row">
        <label v-if="!shared" class="assistant-session-switcher">
          <History :size="14" />
          <select :value="assistant.sessionId" :disabled="controlsLocked" aria-label="历史对话" @change="switchSession">
            <option v-for="session in assistant.sessions" :key="session.id" :value="session.id">{{ session.title }} · {{ clock(session.updatedAt) }}</option>
          </select>
          <button type="button" title="新建工作流（当前项目）" aria-label="新建工作流" :disabled="creatingWork || controlsLocked || assistant.canInterrupt || assistant.stopping || !project" @click="createWork"><MessageSquarePlus :size="15" /></button>
        </label>
        <slot name="team-actions" />
        <AssistantModelSettings v-if="!shared" :session-id="assistant.sessionId" :members="!!crewDesk"
          @members="mentionMembers" @records="crewDesk?.openHistory()" :disabled="controlsLocked || waitingConfirmation || assistant.stopping" />
        <BrowserAuthorizations />
      </div>
    </header>

    <template v-if="shared">
      <AgentConversation :reset-key="shareState?.id" :update-key="[shareState?.fixed.runs, sharedTurns, sharedBusy]">
        <section v-if="!sharedRuns.length && !sharedTurns.length && !sharedBusy" class="assistant-empty"><span><Sparkles :size="21"/></span><strong>有什么需要我帮忙？</strong></section>
        <section v-for="run in sharedRuns" :key="run.id" class="assistant-history-group">
          <AgentMessage v-if="run.inputText" role="user" :author="run.actor === shareState?.viewer ? '你' : run.actor" :content="run.inputText" :time="clock(run.createdAt)"/>
          <AgentMessage role="assistant" :active="['QUEUED', 'RUNNING'].includes(run.status)" :error="run.status === 'FAILED'" :status="({QUEUED: '准备执行', RUNNING: '正在处理', SUCCEEDED: '已完成', FAILED: '未完成', CANCELED: '已中止', CANCEL_REQUESTED: '正在中止'} as Record<string, string>)[run.status] || run.status" :content="run.error || (run.status === 'SUCCEEDED' ? '本轮已完成，产物已更新到工序中。' : run.stages.find(s => s.status === 'RUNNING')?.title || '')"><template v-if="sharedArtifact(run)" #actions><button @click="emit('openSharedArtifact', sharedArtifact(run)!.resourceId)"><FileOutput :size="14"/>查看产物</button></template></AgentMessage>
        </section>
        <section v-for="turn in sharedTurns" :key="turn.id" class="assistant-history-group">
          <AgentMessage role="user" :content="turn.text" :time="clock(turn.createdAt)"/>
          <AgentMessage role="assistant" :content="turnReply(turn)" :active="turn.status === 'PENDING' || ['QUEUED', 'RUNNING'].includes(turnRun(turn)?.status ?? '')" :error="turn.status === 'FAILED' || turnRun(turn)?.status === 'FAILED'" :status="turn.status === 'PENDING' ? '正在理解你的要求' : turnRun(turn) ? ({ QUEUED: '准备处理', RUNNING: '正在处理', SUCCEEDED: '已完成', FAILED: '未完成', CANCELED: '已中止', WAITING_INPUT: '需要你的输入', CANCEL_REQUESTED: '正在中止' } as Record<string, string>)[turnRun(turn)!.status] : undefined">
            <template v-if="turnRun(turn) && sharedArtifact(turnRun(turn)!)" #actions><button @click="emit('openSharedArtifact', sharedArtifact(turnRun(turn)!)!.resourceId)"><FileOutput :size="14"/>查看本轮成果</button></template>
          </AgentMessage>
        </section>
        <AgentMessage v-if="sharedBusy && !sharedTurns.some(t => t.status === 'PENDING')" role="assistant" active status="正在理解你的要求"/>
      </AgentConversation>
      <p v-if="sharedError || shareState?.outdated" class="assistant-error" role="alert">{{ sharedError || '工序有新版本，请创建者更新分享后继续。' }}</p>
      <AgentComposer ref="composer" v-model="sharedInput" allow-while-running :disabled="sharedBusy || sharedTurns.some(t => t.status === 'PENDING')" :running="canStopShared" :context-label="sharedTitle" @send="sendShared" @stop="stopShared"/>
    </template>
    <template v-else>
    <AgentConversation ref="conversation" :reset-key="assistant.sessionId + assistant.currentRequest" :update-key="[assistant.timeline.at(-1)?.id, assistant.timeline.at(-1)?.detail, workflowReceipt?.message, assistant.assistantMessage, assistant.history.length, assistant.run?.status, browserTasks]">
      <section v-if="!personal && !assistant.currentRequest && !assistant.history.length" class="assistant-empty">
        <span><Sparkles :size="21"/></span>
        <strong>{{ assistant.input ? '发送前可以继续修改' : '今天想完成什么？' }}</strong>
        <p class="first-work-guide">{{ assistant.input ? '核对目标和引用的资料，点发送后开始处理。' : '说清想要的结果。需要使用资料时，可以先在项目中添加。' }}</p>
        <div v-if="!assistant.input && !controlsLocked && !assistant.busy && !assistant.selection && !waitingConfirmation" class="workspace-reads" aria-label="仅本人查看">
          <button v-if="!combinedInbox" type="button" @click="assistant.input = '我有哪些待办'; send()">我的待办</button>
          <button v-for="item in [{title:'今天的会议',query:'今天有哪些会议'}, {title:'WeTask 项目',query:'我有哪些 WeTask 项目'}]"
            :key="item.title" type="button" @click="assistant.input = item.query; send()">{{ item.title }}</button>
        </div>
        <details v-if="!assistant.input && assistant.sessionProjectId === project?.id && assistant.sessionId" class="ux-surface more-prompts">
          <summary>更多提问示例</summary>
          <div class="prompt-suggestions">
          <button type="button" @click="insertPrompt('梳理当前项目的内容，列出已有资料、缺失信息和可以开始的任务。先不要执行外部操作。')">梳理项目资料</button>
          <button type="button" @click="insertPrompt('根据我上传的资料生成一页摘要，注明关键结论的来源；资料不足时先说明缺什么。')">生成资料摘要</button>
          <button type="button" @click="insertPrompt('根据当前项目的业务资料进行完整的业务知识建模，识别业务对象、角色职责、业务规则、状态、数据关系和流程分支，输出业务流程图、业务缺口报告、业务梳理报告三个 Markdown 文件。所有结论须有原文依据，未明确的业务规则标记为待确认，不自行假设。')">业务知识建模</button>
          </div>
        </details>
      </section>

      <button v-if="historyTurns.length > 2" class="text-button" @click="historyExpanded = !historyExpanded">{{ historyExpanded ? '收起较早对话' : `查看较早的 ${historyTurns.length - 2} 轮对话` }}</button>
      <section v-for="turn in (historyExpanded ? historyTurns : historyTurns.slice(-2))" :key="turn.id" class="assistant-history-group">
        <AgentMessage v-if="turn.user" role="user" :time="clock(turn.user.createdAt)" :content="turn.user.content"/>
        <AgentMessage v-if="lastAssistant(turn)" role="assistant" :time="clock(lastAssistant(turn)!.createdAt)">
          <details v-if="earlierAssistant(turn).length" class="assistant-history-plan">
            <summary>查看当时计划</summary>
            <AssistantRichText v-for="message in earlierAssistant(turn)" :key="message.id" :content="message.content" />
          </details>
          <AssistantRichText :content="lastAssistant(turn)!.content" />
          <CanvasAction v-if="!shared && project && assistant.sessionProjectId===project.id"
            :session-id="assistant.sessionId" :message-id="lastAssistant(turn)!.id" />
          <BrowserAgentTasks :session-id="assistant.sessionId || ''" :items="historicalBrowserTasks(turn)" @open-viewer="emit('openBrowserView', $event)" />
        </AgentMessage>
      </section>
      <AgentMessage v-if="assistant.currentRequest" role="user" :content="assistant.currentRequest"/>

      <AgentMessage v-show="assistant.currentRequest || hasBrowserAgentTasks || waitingConfirmation" role="assistant" :status="assistant.run?.result?.workStatus === 'DELEGATED' ? '' : taskState.label" :active="taskState.code === 'running'" :error="taskState.code === 'failed'" :time="running || assistant.busy || waitingConfirmation ? elapsedLabel : undefined">
          <div v-if="running && liveReply" class="assistant-live-reply" aria-live="polite" aria-atomic="false">
            <AssistantRichText :content="liveReply" />
            <span class="assistant-live-cursor" aria-hidden="true"></span>
          </div>

          <section v-if="assistant.timeline.length || running || waitingConfirmation" class="assistant-work-process" aria-label="工作过程">
            <button type="button" class="assistant-process-toggle" :aria-expanded="showEvents" aria-controls="assistant-process-entries" @click="toggleActivities">
              <span><Activity :size="14" />工作过程 <small>{{ assistant.timeline.length }} 条进展</small></span>
              <span v-if="!showEvents && running" class="assistant-process-current" :title="latestActivity?.title || taskState.label">{{ latestActivity?.title || taskState.label }}</span>
              <ChevronDown v-if="showEvents" :size="15" /><ChevronRight v-else :size="15" />
            </button>
            <div v-show="showEvents" id="assistant-process-entries" class="assistant-process-entries">
              <template v-for="item in assistant.timeline" :key="item.id">
                <article v-if="item" class="assistant-activity-item" :data-tone="item.tone">
                  <span class="assistant-activity-icon"><component :is="activityIcon(item.kind)" :size="13" /></span>
                  <div>
                    <header><strong>{{ item.title }}</strong><time>{{ clock(item.time) }} · {{ activityStatus(item) }}</time></header>
                    <p>{{ item.detail }}</p>
                    <small v-if="item.resultSummary && item.resultSummary !== item.detail">结果：{{ businessText(item.resultSummary, '已收到这一步的处理结果') }}</small>
                    <small v-if="item.provenanceSummary">来源：{{ businessText(item.provenanceSummary, '已记录所用资料') }}</small>
                    <details v-if="item.toolName || item.technicalDetail !== item.detail" class="assistant-technical-detail"><summary>技术详情</summary><code>{{ item.toolName }}<template v-if="item.argumentSummary"> · {{ item.argumentSummary }}</template></code><pre>{{ item.technicalDetail }}</pre></details>
                    <details v-if="item.error" class="assistant-error-detail"><summary>错误详情</summary><pre>{{ item.error }}</pre></details>
                  </div>
                </article>
              </template>
              <p v-if="!assistant.timeline.length && (running || waitingConfirmation)">{{ businessText(activeStep?.description || taskState.detail) }}</p>
            </div>
          </section>

          <AssistantRichText v-if="assistant.assistantMessage && assistant.run?.status === 'SUCCEEDED' && assistant.run.result?.workStatus !== 'DELEGATED'" class="assistant-final-answer"  :content="workflowReceipt?.message || assistant.assistantMessage" />
          <CanvasAction v-if="!shared && project && assistant.sessionProjectId===project.id && !workflowReceipt && assistant.assistantMessage
            && assistant.run?.status==='SUCCEEDED' && assistant.run.result?.workStatus!=='DELEGATED'"
            :session-id="assistant.sessionId" :answer-run-id="assistant.run.id" />
          <div v-if="assistant.error" class="assistant-error"><AlertCircle :size="15" /><span>{{ businessError(assistant.error) }}</span><details><summary>问题详情</summary><pre>{{ assistant.error }}</pre></details></div>


          <div v-if="assistant.run?.status === 'SUCCEEDED' && assistant.run.result?.createdProjectId" class="result-actions">
            <button class="secondary-button" type="button" @click="assistant.rollback"><RotateCcw :size="15" />撤销本次操作</button>
          </div>
      <BrowserAgentTasks :session-id="assistant.sessionId || ''" :step-ids="assistant.plan?.steps.map(step => step.id) || []" @updated="updateBrowserTasks" @open-viewer="emit('openBrowserView', $event)" @present="hasBrowserAgentTasks = $event" @active="browserAgentActive = $event" />
      </AgentMessage>
      <PersonalAnswer v-if="personal" ref="personalPanel" :goal="goal" @locked="working = $event" :key="personalTurn" :project-id="project?.id" :turn="personalTurn" @answered="answered" :question="personal" :actor="account" :preferred="preferredTeam"
        @close="personal = ''" @selected="preferredTeam = $event" @updated="nextTick(() => conversation?.latest(true))"/>
    </AgentConversation>
    <div class="agent-interaction-dock">
      <BrowserTaskHandoff v-if="!hasBrowserAgentTasks" :session-id="assistant.sessionId || ''" :locked="controlsLocked || assistant.stopping" :waiting="taskState.code === 'waiting'" @continue="continueBrowserTask" />
      <div v-if="waitingConfirmation" class="assistant-confirm-inline" role="region" aria-label="待确认操作">
        <ShieldCheck :size="18" /><p><strong>需要你的确认</strong><span>{{ businessText(taskState.detail, '确认后执行待授权操作') }}</span></p>
        <button class="approval-action" type="button" :disabled="assistant.busy" @click="assistant.confirm(hasBrowserAuthorization && rememberBrowserAuthorization)">{{ assistant.busy ? '确认中…' : hasDomainAuthorization ? '允许访问' : '允许执行' }}</button>
        <p v-if="assistant.error" class="assistant-confirm-error">{{ businessError(assistant.error) }}</p>
        <details v-if="pendingApprovalSteps.length" class="assistant-approval-scope" open>
          <summary>本次确认范围</summary>
          <label v-if="hasBrowserAuthorization && !hasDomainAuthorization"><input v-model="rememberBrowserAuthorization" type="checkbox" /> 记住相同目标与范围，30天内有效；修改内容须重新确认</label>
          <pre v-for="step in pendingApprovalSteps" :key="step.id">{{ step.description }}</pre>
        </details>
      </div>
    </div>
    <RunTokenUsage turn v-if="!shared && project && assistant.sessionId && assistant.run" :project="project.id" :session="assistant.sessionId" :run="assistant.run.id" :live="assistant.canInterrupt"/>
    <AgentComposer :mentionable="canMention" @mention="mentionMembers"
      :placeholder="personal && goal ? '继续追问，关闭「我的工作」后返回项目' : canMention ? '交代任务，或输入 @ 选择 AI 成员' : undefined" :context-label="personal && goal ? '我的工作' : contextLabel" :mode-label="personal && goal ? '提交前确认' : displayedExecutionMode === 'AUTO' ? '自动执行' : '逐步确认'" ref="composer" v-model="assistant.input" :disabled="creatingWork || controlsLocked || assistant.stopping || !props.project" :running="assistant.canInterrupt || browserAgentActive" :stopping="assistant.stopping || stoppingAll" @send="send" @stop="stopCurrentTask"/>
    <AgentCrewDesk v-if="!shared && project && assistant.sessionProjectId === project.id && assistant.sessionId"
      ref="crewDesk" :project-name="project.name" :key="assistant.sessionId" :session-id="assistant.sessionId" :draft="assistant.input"
      :has-attachment="!!assistant.selection"
      :disabled="creatingWork || controlsLocked || assistant.stopping || assistant.canInterrupt || browserAgentActive"
      @append="appendCrew" @close="focusShared"/>
    </template>
  </aside>
</template>

<style scoped>
.assistant-empty > p.first-work-guide { font-size: var(--font-body); line-height: 1.5; }
.more-prompts { margin-top: 10px; width: 100%; }
.workspace-reads { display: flex; flex-wrap: wrap; justify-content: center; gap: 8px; margin: 4px 0; }
.workspace-reads button { min-height: 36px; padding: 7px 10px; border-radius: 8px; border: 1px solid var(--line); color: #2156a0; background: white; font-size: 14px; cursor: pointer; }
.workspace-reads button:hover, .workspace-reads button:focus-visible { background: #edf4ff; outline: 2px solid #215fc8; }
.more-prompts summary { cursor: pointer; min-height: 36px; padding-block: 8px; color: #215fc8; }
.more-prompts .prompt-suggestions { margin-top: 4px; }
.more-prompts .prompt-suggestions button { font-size: var(--font-control); line-height: 1.5; }
.more-prompts :is(button,summary):focus-visible { outline: 2px solid #215fc8; outline-offset: 2px; }
</style>
