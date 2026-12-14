<script setup lang="ts">
import WorkflowSettings from './WorkflowSettings.vue'
import RunTokenUsage from "./RunTokenUsage.vue"
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { RefreshCw, Play, Square, ExternalLink, MoreHorizontal, Clock3 } from 'lucide-vue-next'
import { api, type AgentWork, type FixedWorkState, type AssistantEvent, type WorkspaceResource, type FixedRun, type WorkRepairResult } from '../api/client'
import { useAssistantStore } from '../stores/assistant'
import { executionStatus, workflowReadiness } from '../domain/executionExperience'
import { pendingRequest, clearPendingRequest, storedRequest } from '../domain/localDraft'
import ManualBrowserComponent from './ManualBrowserComponent.vue'
import BrowserApprovalDialog from './BrowserApprovalDialog.vue'
import { browserInteraction } from '../domain/browserInteraction'
import { workSharing, type WorkShareState } from '../api/workSharing'

import WorkScheduleDialog from './WorkScheduleDialog.vue'
import { workSchedule, type WorkSchedule } from '../api/business'

const props = defineProps<{ work: AgentWork; projectId: string; resources: WorkspaceResource[]; internal?: Set<string>; shared?: WorkShareState; repairing?: boolean }>()
const emit = defineEmits<{ executed: []; resourcesChanged: []; talk: []; repair: [result: WorkRepairResult]; state: [sessionId: string, state: FixedWorkState] }>()
const assistant = useAssistantStore()
const scheduleOpen = ref(false), scheduleBinding = ref<WorkSchedule>()
let scheduleGeneration=0, schedulePoll:ReturnType<typeof setInterval>|undefined
async function refreshSchedule(){const token=++scheduleGeneration;if(props.shared){scheduleBinding.value=undefined;return}try{const data=await workSchedule.state(props.projectId,props.work.sessionId);if(token===scheduleGeneration)scheduleBinding.value=data.binding}catch{/* Schedule status does not block business execution. */}}
watch([()=>props.projectId,()=>props.work.sessionId],()=>{scheduleOpen.value=false;scheduleBinding.value=undefined;void refreshSchedule()},{immediate:true})
onMounted(()=>{schedulePoll=setInterval(()=>void refreshSchedule(),10000)})
onBeforeUnmount(()=>{scheduleGeneration++;clearInterval(schedulePoll)})
const finalizationPending = '工序版本尚未就绪。系统会自动整理并保存，请查看对话中的固化状态。'
const open = ref(false), loading = ref(false), stopping = ref(false), error = ref('')
const events = ref<AssistantEvent[]>([]), runId = ref('')
const fixed = ref<FixedWorkState | null>(null), starting = ref(false), fixedLoading = ref(true)
const lastUpdated = ref(''), online = ref(navigator.onLine)
const preflightIssues = ref<Array<{ title: string; message: string }>>([])
watch(() => props.resources.map(resource => `${resource.id}:${resource.currentVersion}`).join(','), () => { preflightIssues.value = [] })
const readiness = computed(() => workflowReadiness(fixed.value, props.resources))
const fixedError = ref(''), historicalDefinitions = ref<Record<string, NonNullable<FixedWorkState['definition']>>>({})
const browserTasks = ref<Awaited<ReturnType<typeof api.browserAgentTasks>>>([])
const executionDetails = ref<Record<string, Awaited<ReturnType<typeof api.fixedExecutionDetails>>>>({})
async function loadExecution(id: string) {
  const project = props.projectId, session = props.work.sessionId
  try {
    const details = props.shared ? await workSharing.details(props.shared.id, id) : await api.fixedExecutionDetails(project, session, id)
    if (props.projectId === project && props.work.sessionId === session) executionDetails.value[id] = details
  } catch (e) { error.value = e instanceof Error ? e.message : '执行记录读取失败' }
}
const procedures = computed(() => browserTasks.value.filter(task => task.savedProcedure || task.procedureError || task.metadata?.procedureError))
async function loadDefinition(id: string) {
  const project = props.projectId, session = props.work.sessionId
  try {
    const definition = props.shared ? props.shared.fixed.definition! : await api.fixedWorkDefinition(project, session, id)
    if (props.projectId === project && props.work.sessionId === session) historicalDefinitions.value[id] = definition
  } catch (e) { error.value = e instanceof Error ? e.message : '实现版本读取失败' }
}
const pendingRuns = computed(() => (fixed.value?.runs ?? []).filter(r => ['QUEUED','RUNNING','WAITING_INPUT','CANCEL_REQUESTED'].includes(r.status)).slice().reverse())
const fixedRun = computed(() => pendingRuns.value.find(r => r.status !== 'QUEUED') ?? pendingRuns.value[0] ?? fixed.value?.runs[0])
const savedFiles = ref<Array<{id:string;name:string}>>([])
const downloadState = ref<'loading' | 'ready' | 'error'>('loading'), receiptRevision = ref(0)
const downloadRun = computed(() => props.shared ? '' : fixedRun.value?.id || '')
const workflowDescription = computed(() => {
  if (props.work.description?.trim()) return props.work.description.trim()
  // Older definitions already store model-authored business goals for their stages.
  const goals = fixed.value?.definition?.implementation.businessStages?.map(stage => stage.goal?.trim()).filter(Boolean) ?? []
  return [...new Set(goals)].join(' ')
})
watch(downloadRun, () => { savedFiles.value = []; downloadState.value = 'loading' }, {flush:'sync'})
watch([downloadRun, () => fixedRun.value?.status, receiptRevision], ([run, status], _, cleanup) => {
  if (!run) return
  let active = true, timer: ReturnType<typeof setTimeout> | undefined
  cleanup(() => { active = false; clearTimeout(timer) })
  const project = props.projectId, session = props.work.sessionId
  async function read() {
    try {
      const files = await api.savedRunDownloads(project, session, run)
      if (active) { savedFiles.value = files; downloadState.value = 'ready' }
    } catch { if (active) downloadState.value = 'error' }
    if (active && status === 'WAITING_INPUT' && fixedRun.value?.interaction?.kind === 'GUIDED_BROWSER') timer = setTimeout(read, 4000)
  }
  void read()
}, {immediate:true})
function fileSaved() {
  receiptRevision.value++
  emit('resourcesChanged')
}
const liveModelProgress = ref<{ runId: string; phase: string; attempt: number; elapsed: number } | null>(null)
let liveProgressGeneration = 0
async function syncLiveModelProgress() {
  const active = fixedRun.value, project = props.projectId, session = props.work.sessionId
  const share = props.shared?.id, version = ++liveProgressGeneration
  if (active?.status !== 'RUNNING') { liveModelProgress.value = null; return }
  try {
    const details = share ? await workSharing.details(share, active.id) : await api.fixedExecutionDetails(project, session, active.id)
    if (version !== liveProgressGeneration || props.projectId !== project || props.work.sessionId !== session || fixedRun.value?.id !== active.id) return
    const entry = details.steps.find((step: {status:string}) => step.status === 'DISPATCHING')
    const progress = entry?.progress as { phase?: string; attempt?: number; elapsedSeconds?: number } | undefined
    liveModelProgress.value = progress?.phase ? { runId: active.id, phase: progress.phase, attempt: progress.attempt || 1, elapsed: progress.elapsedSeconds || 0 } : null
  } catch { /* status polling remains available independently */ }
}
const liveModelLabel = computed(() => {
  const p = liveModelProgress.value
  if (!p || p.runId !== fixedRun.value?.id || fixedRun.value?.status !== 'RUNNING') return ''
  const phases: Record<string, string> = { starting: '正在连接模型', waiting: '等待模型响应', connected: '模型会话已建立', model_started: '请求已提交，等待生成', reasoning: '模型正在分析', generating: '正在生成成果', finishing: '正在完成并校验', retrying: '正在安全重试本步' }
  return `${phases[p.phase] || '正在处理'} · 第 ${p.attempt} 次尝试 · 最近进展于执行后 ${Math.floor(p.elapsed)} 秒`
})
const latestRun = computed(() => fixed.value?.runs[0])
const recoverableRun = computed(() => { const run=fixed.value?.runs[0]; return run && run.definitionId === fixed.value?.definition?.id && ['FAILED','CANCELED'].includes(run.status) ? run : undefined })
const reviewedRuns = ref<Record<string, boolean>>({})
function requiresVerification(run: FixedRun) {
  if(run.recoveryAction) return run.recoveryAction==='VERIFY'
  return ['FAILED', 'CANCELED'].includes(run.status) && /可能已经|尚未核实|先.*核验|不能自动重放/.test(run.resumeBlockedReason || '')
}
const verificationRun = computed(() => fixed.value?.runs.find(run => requiresVerification(run) && !reviewedRuns.value[run.id]))
const checking = ref(false), repairResult = ref<WorkRepairResult | null>(null)
const uncoveredBusinessStages = computed(() => {
  const implementation = fixed.value?.definition?.implementation
  if (!implementation || props.shared) return []
  const covered = new Set((implementation.businessStages?.length ? implementation.businessStages : implementation.steps).map(stage => stage.id))
  const stages = props.work.stages
  if (!stages.some(stage => covered.has(stage.id))) return [] // legacy plans may use a different grouping
  return stages.filter(stage => !covered.has(stage.id) && stage.status !== 'SUCCEEDED')
})
const readinessLabel = computed(()=>{
  const stages=fixed.value?.capture?.stages ?? []
  if(stages.some(s=>s.taskState==='GUIDED_DEMO'))return '待网页示范'
  if(stages.some(s=>s.taskState==='GUIDED_REPLAY'))return '示范已保存 · 待重放'
  return fixed.value?.definition?.verified?'已验证':'工作流已保存'
})
const reviewOpen=ref(false), reviewNote=ref(''), reviewBusy=ref(false)
watch(()=>verificationRun.value?.id,()=>{reviewOpen.value=false;reviewNote.value=''})
async function verify(outcome:'CONFIRMED'|'NOT_CONFIRMED'){
  const run=verificationRun.value, session=props.work.sessionId
  if(!run || reviewBusy.value || reviewNote.value.trim().length<5)return
  reviewBusy.value=true
  try{
    await api.saveExecutionReview(props.projectId,session,run.id,{
      requestId:crypto.randomUUID(),kind:'VERIFICATION',outcome,note:reviewNote.value.trim()
    })
    if(session===props.work.sessionId)reviewSaved()
  }catch(e){error.value=(e as Error).message}
  finally{reviewBusy.value=false}
}
const nextAction = computed(() => {
  if (checking.value || props.repairing) return { title: '正在自动处理', description: '系统正在检查执行条件并修复可确定的问题。', label: '', kind: 'wait' }
  if (running.value) return null
  if(!props.shared && verificationRun.value) return { title:'请核对上次操作',description:verificationRun.value.error || verificationRun.value.resumeBlockedReason, label:'核对结果',kind:'verify' }
  if (!props.shared && fixed.value?.preparation?.state === 'RESUME_GENERATION') return { title: fixed.value.capture ? '工作流已保存 · 生成待继续' : '生成阶段尚未完成', description: fixed.value.preparation.message, label: '继续执行', kind: 'generation' }
  const capture = !props.shared && fixed.value?.capture
  if (capture && capture.totalStages > capture.readyStages) {
    const counts = `已保存全部 ${capture.totalStages} 个工序，其中 ${capture.readyStages} 个可执行。`
    const pending = capture.stages.filter(stage => stage.state !== 'READY').map(stage => stage.title).join('、')
    if (capture.state === 'VERIFY_REQUIRED') return { title: '工作流已保存 · 待核验', description: `${counts}「${pending}」的输入与执行记录已保留，需核对上次实际结果，不会重复提交。`, label: '查看待核验工序', kind: 'talk' }
    if (capture.state === 'IN_PROGRESS') return { title: '工作流已保存 · 正在执行', description: `${counts}系统正在记录本轮操作。`, label: '查看进展', kind: 'talk' }
    if (capture.state === 'ARCHIVING') return { title: '工作流已保存 · 实现待整理', description: `${counts}已保留原执行记录，尚未形成可执行实现：${pending}。`, label: '查看进展', kind: 'talk' }
    const prep = fixed.value?.preparation
    return { title: '工作流已保存 · 继续完成', description: `${counts}尚待完成或整理：${pending}。已保存的工序不会丢失。`, label: prep?.state === 'CONTINUE_BUSINESS' ? '继续执行' : '查看剩余工序', kind: prep?.state === 'CONTINUE_BUSINESS' ? 'continue' : 'talk' }
  }
  if (!fixedLoading.value && !fixed.value?.definition && !fixedError.value) {
    const prep=fixed.value?.preparation
    if (prep?.state === 'CONTINUE_BUSINESS') return { title: '业务尚未完成', description: prep.message, label: '继续执行', kind: 'continue' }
    if (prep?.state === 'VERIFY_SOURCE') return { title: '业务需要核对', description: prep.message, label: '查看对话', kind: 'talk' }
    if (prep?.state === 'FINALIZING' || prep?.state === 'BUILDING') return { title: '正在自动保存工序', description: prep.message, label: '', kind: 'wait' }
    return { title: '尚未固化实现', description: prep?.message || '业务成果会保留，固定工序尚不可执行。', label: '查看对话', kind: 'talk' }
  }
  if (uncoveredBusinessStages.value.length) return { title: '已有成果已保存，剩余工序尚未固化', description: `尚未完成：${uncoveredBusinessStages.value.map(stage => stage.title).join('、')}。已固化的前序工序可以独立执行，剩余工序请通过原对话继续，不会自动重复外部提交。`, label: '查看剩余工序', kind: 'talk' }
  return null
})
function handleNextAction() {
  if(nextAction.value?.kind==='verify'){reviewOpen.value=!reviewOpen.value;return}
  if (nextAction.value?.kind === 'generation') emit('repair',{ready:false,definitionId:'',message:'从保存的生成断点继续',repaired:[],issues:[],nextAction:'RESUME_GENERATION'})
  else if (nextAction.value?.kind === 'talk') emit('talk')
  else if (nextAction.value?.kind === 'continue' && fixed.value?.preparation) {
    const prep=fixed.value.preparation
    emit('repair',{ready:false,definitionId:'',message:prep.message,repaired:[],issues:[],nextAction:'CONTINUE_BUSINESS',sourceTaskId:prep.sourceTaskId,sourceGoal:prep.sourceGoal})
  }
}
function reviewSaved() { reviewedRuns.value = {}; preflightIssues.value = []; error.value = ''; clearTimeout(pollTimer); void pollFixed() }
defineExpose({ reviewSaved })
const recoveryBusy = ref(false)
const recoveryKeys = new Map<string, string>()
function mayControl(run: FixedRun) { return !props.shared || props.shared.permission === 'OWNER' || props.shared.permission === 'RUN' && run.actor === props.shared.viewer }
function qualityLabel(run?: FixedRun) {
  return ({NOT_CONFIGURED:'尚未设置自动成果检查',PENDING:'成果检查待完成',PASSED:'成果检查通过',FAILED:'成果检查未通过'} as Record<string,string>)[run?.quality?.status ?? 'NOT_CONFIGURED']
}
async function refreshRuns(session = props.work.sessionId) {
  if(session !== props.work.sessionId) return
  if(props.shared) { const share=props.shared.id; const state=await workSharing.state(share); if(session!==props.work.sessionId || share!==props.shared?.id) return; fixed.value=state.fixed; emit('state',session,state.fixed) }
  else { clearTimeout(pollTimer); await pollFixed() }
  emit('executed')
}
async function resumeRun(run: FixedRun) {
  if(recoveryBusy.value || !run.canResume || !mayControl(run)) return
  const session=props.work.sessionId
  recoveryBusy.value=true; error.value=''
  const key=recoveryKeys.get(run.id) ?? pendingRequest(`resume:${session}:${run.id}`,run.definitionId); recoveryKeys.set(run.id,key)
  try {
    if(props.shared) await workSharing.resume(props.shared.id,run.id,key)
    else await api.resumeFixedWork(props.projectId,props.work.sessionId,run.id,key)
    clearPendingRequest(`resume:${session}:${run.id}`); recoveryKeys.delete(run.id); await refreshRuns(session)
  } catch(e) { if(session===props.work.sessionId) error.value=e instanceof Error ? e.message : '恢复失败，请重试' }
  finally { recoveryBusy.value=false }
}
async function cancelQueued(run: FixedRun) {
  if(!mayControl(run)) return
  const session=props.work.sessionId
  try {
    if(props.shared) await workSharing.cancel(props.shared.id,run.id)
    else await api.cancelFixedWork(props.projectId,props.work.sessionId,run.id)
    await refreshRuns(session)
  } catch(e) { if(session===props.work.sessionId) error.value=e instanceof Error ? e.message : '取消失败' }
}
const fixedActive = computed(() => Boolean(fixedRun.value && ['QUEUED', 'RUNNING', 'WAITING_INPUT', 'CANCEL_REQUESTED'].includes(fixedRun.value.status)))
const interactionBusy = ref(false)
const waiting = computed(() => fixedRun.value?.status === 'WAITING_INPUT' ? fixedRun.value.interaction : null)
async function interact(action: 'resume' | 'approve' | 'focus') {
  if (!waiting.value || !fixedRun.value || interactionBusy.value) return
  const project = props.projectId, session = props.work.sessionId
  const run = fixedRun.value.id, task = waiting.value.taskId, prompt = waiting.value.promptId
  interactionBusy.value = true; error.value = ''
  try {
    await api.controlFixedInteraction(project, session, run, task, prompt, action)
    if (project === props.projectId && session === props.work.sessionId) { clearTimeout(pollTimer); await pollFixed() }
  } catch (e) { if (project === props.projectId && session === props.work.sessionId) error.value = e instanceof Error ? e.message : '操作失败，请重试' }
  finally { interactionBusy.value = false }
}
let fixedGeneration = 0, pollTimer: ReturnType<typeof setTimeout> | undefined
let startKey = ''
function refreshConnection() { online.value = navigator.onLine; if (online.value) { clearTimeout(pollTimer); void pollFixed() } }
onMounted(() => { window.addEventListener('online', refreshConnection); window.addEventListener('offline', refreshConnection) })
onBeforeUnmount(() => { window.removeEventListener('online', refreshConnection); window.removeEventListener('offline', refreshConnection) })
async function pollFixed() {
  const generation = ++fixedGeneration, project = props.projectId, session = props.work.sessionId
  try {
    const state = props.shared ? props.shared.fixed : await api.fixedWorkState(project, session)
    if (generation !== fixedGeneration || session !== props.work.sessionId || project !== props.projectId) return
    const oldOutputs = JSON.stringify(fixed.value?.runs[0]?.stages.map(s => s.output))
    if (fixed.value && fixed.value.definition?.id !== state.definition?.id) {
      preflightIssues.value = []; repairResult.value = null; error.value = ''; startKey = ''
    }
    const pending = storedRequest(`start:${project}:${session}`)
    if (pending && state.runs.some(run => run.requestId === pending)) { clearPendingRequest(`start:${project}:${session}`); startKey = '' }
    fixed.value = state; emit('state', session, state)
    if (!props.shared) for (const run of state.runs.filter(requiresVerification)) {
      if (run.id in reviewedRuns.value) continue
      try {
        const reviews = await api.executionReviews(project, session, run.id)
        if (generation !== fixedGeneration || session !== props.work.sessionId) return
        const outcome = reviews.find(review => review.kind === 'VERIFICATION')?.outcome
        reviewedRuns.value[run.id] = outcome === 'CONFIRMED' || outcome === 'NOT_CONFIRMED'
      } catch { /* Keep the verification action available when records cannot be read. */ }
    }
    if (!props.shared) void syncLiveModelProgress()
    fixedError.value = ''; lastUpdated.value = new Date().toLocaleTimeString()
    if (state.definition && error.value === finalizationPending) error.value = ''
    if (oldOutputs !== JSON.stringify(state.runs[0]?.stages.map(s => s.output))) emit('executed')
    if (open.value && !props.shared) void api.browserAgentTasks(session).then(browser => {
      if (generation === fixedGeneration) browserTasks.value = browser
    }).catch(() => {})
  } catch (e) { if (generation === fixedGeneration) { fixedError.value = e instanceof Error ? e.message : '固定执行状态读取失败'; } }
  finally { if (generation === fixedGeneration) { fixedLoading.value = false; if (!props.shared) pollTimer = setTimeout(() => void pollFixed(), fixedActive.value ? 1500 : 4000) } }
}
watch(() => props.shared?.fixed, state => { if (state) { fixed.value = state; fixedLoading.value = false; void syncLiveModelProgress() } }, { immediate: true })
watch([() => props.projectId, () => props.work.sessionId], () => {
  executionDetails.value = {}; liveModelProgress.value = null; liveProgressGeneration++
  clearTimeout(pollTimer); fixedGeneration++; fixed.value = null; browserTasks.value = []; fixedLoading.value = true; startKey = ''; repairResult.value = null; checking.value = false; reviewedRuns.value = {}; preflightIssues.value = []; lastUpdated.value = ''; historicalDefinitions.value = {}; fixedError.value = ''
  void pollFixed()
}, { immediate: true })
onBeforeUnmount(() => { fixedGeneration++; liveProgressGeneration++; clearTimeout(pollTimer) })
let generation = 0
const running = computed(() => fixedActive.value || ['QUEUED', 'RUNNING', 'WAITING_CONFIRMATION'].includes(props.work.status))
const runIds = computed(() => [...new Set([props.work.id, ...events.value.map(e => e.runId).filter(Boolean)])])
const visibleEvents = computed(() => events.value.filter(e => e.runId === runId.value))
watch(() => props.work.id, () => {
  generation++; events.value = []; runId.value = props.work.id; error.value = ''; loading.value = false; repairResult.value = null
  if (open.value) void load()
}, { immediate: true })
async function load() {
  if (props.shared) return
  const request = ++generation, sessionId = props.work.sessionId
  loading.value = true; error.value = ''
  try {
    const result = await api.listAssistantEvents(sessionId)
    if (request === generation) events.value = result
  } catch (e) { if (request === generation) error.value = e instanceof Error ? e.message : '执行记录读取失败' }
  finally { if (request === generation) loading.value = false }
}
function toggle() { open.value = !open.value; if (open.value) void load() }
const settingsOpen=ref(false)
const runInputs=ref<Record<string,string>>({})
watch(()=>[props.work.sessionId,fixed.value?.definition?.id] as const,([session,id],[previous,oldId])=>{
  if(session!==previous || id!==oldId){settingsOpen.value=false;runInputs.value={}}
})
function selectInputs(inputs:Record<string,string>){
  runInputs.value=inputs
  startKey=''
  settingsOpen.value=false
}
async function workflowSaved(){
  settingsOpen.value=false
  runInputs.value={}
  await refreshRuns()
  emit('resourcesChanged')
}
async function startExecution() {
  if (starting.value || running.value || fixedLoading.value || props.shared?.permission === 'VIEW' || props.shared?.outdated) return
  if (recoverableRun.value?.canResume) { await resumeRun(recoverableRun.value); return }
  if (fixedError.value) { error.value = '执行服务暂不可用，请确认后端已更新并重试'; return }
  if (!fixed.value?.definition) {
    error.value = finalizationPending
    return
  }
  const project = props.projectId, session = props.work.sessionId
  let definitionId = fixed.value.definition.id
  starting.value = true; error.value = ''; preflightIssues.value = []
  try {
    if (!props.shared) {
      const check = await api.fixedPreflight(project, session)
      if (props.projectId !== project || props.work.sessionId !== session) return
      if (!check.ready || check.definitionId !== definitionId) {
        checking.value=true
        const repair=await api.checkAndRepairWork(project,session,check.definitionId || definitionId)
        if (props.projectId !== project || props.work.sessionId !== session) return
        repairResult.value=repair
        if (!repair.ready) { preflightIssues.value=repair.issues; error.value=repair.message; return }
        definitionId=repair.definitionId
        startKey=''
      }
    }
    const inputs=runInputs.value
    if(definitionId!==fixed.value?.definition?.id && Object.keys(inputs).length){
      error.value='工作流版本已更新，请重新选择本轮资料'
      return
    }
    startKey ||= pendingRequest(`start:${project}:${session}`,Object.keys(inputs).length?JSON.stringify([definitionId,inputs]):definitionId)
    if (props.shared) await workSharing.repeat(props.shared.id, startKey)
    else await api.startFixedWork(project, session, definitionId, startKey, inputs)
    if(props.work.sessionId===session) runInputs.value={}
    clearPendingRequest(`start:${project}:${session}`); startKey = ''
    if (props.projectId !== project || props.work.sessionId !== session) return
    clearTimeout(pollTimer)
    if (props.shared) { fixed.value = (await workSharing.state(props.shared.id)).fixed; emit('state', session, fixed.value) }
    else await pollFixed()
    emit('executed')
  } catch (e) { if (props.projectId === project && props.work.sessionId === session) error.value = e instanceof Error ? e.message : '执行未能开始' }
  finally { starting.value = false; checking.value=false }
}
async function stopExecution() {
  if (!running.value || stopping.value || fixedLoading.value) return
  const id = props.work.id, session = props.work.sessionId, project = props.projectId
  stopping.value = true; error.value = ''
  try {
    if (props.shared && fixedRun.value) await workSharing.cancel(props.shared.id, fixedRun.value.id)
    else if (fixedActive.value && fixedRun.value) await api.cancelFixedWork(props.projectId, props.work.sessionId, fixedRun.value.id)
    else await api.cancelAssistantRun(id)
    if (session !== props.work.sessionId || project !== props.projectId) return
    clearTimeout(pollTimer); await pollFixed()
    emit('executed')
  } catch (e) { if (session === props.work.sessionId && project === props.projectId) error.value = e instanceof Error ? e.message : '中止请求失败，请重试' }
  finally { stopping.value = false }
}
</script>

<template>
  <section class="work-execution-global" aria-label="工作执行">
    <WorkflowSettings v-if="settingsOpen && fixed?.definition && !shared" :key="fixed.definition.id" :project="projectId" :session="work.sessionId" :definition="fixed.definition" :resources="resources.filter(r=>!internal?.has(r.id))" :selected="runInputs" :locked="running || starting || checking" :resume="!!recoverableRun?.canResume" @close="settingsOpen=false" @saved="workflowSaved" @inputs="selectInputs"/>
    <WorkScheduleDialog v-if="scheduleOpen && !shared" :project-id="projectId" :session-id="work.sessionId" :title="work.title||work.goal" :definition-id="fixed?.definition?.id" :verified="!!fixed?.definition?.verified" :running="running" @close="scheduleOpen=false" @changed="refreshSchedule"/>
    <div class="execution-heading">
      <div class="execution-heading-main"><slot name="heading" /></div>
      <div class="execution-tools">
      <span v-if="!shared && fixed?.capture?.state === 'READY'" class="waiting-label" :title="readinessLabel">{{ readinessLabel }}</span>
      <span v-if="waiting" class="waiting-label">等待操作</span>
      <button v-if="waiting?.canFocus" class="execution-icon" title="打开操作窗口" aria-label="打开操作窗口" :disabled="interactionBusy" @click="interact('focus')"><ExternalLink :size="16"/></button>
      <button v-if="waiting && waiting.kind !== 'APPROVAL' && waiting.kind !== 'GUIDED_BROWSER'" class="execution-command" :disabled="interactionBusy || !!fixedError" @click="interact(browserInteraction(waiting.kind).action)"><Play :size="14"/>{{ interactionBusy ? '正在处理' : browserInteraction(waiting.kind).label }}</button>
      <button v-if="fixed?.definition && !shared" class="execution-command" title="更换本轮资料、修改工序或查看历史版本" @click="settingsOpen=true">工序与版本</button>
      <button v-if="!shared" class="execution-icon schedule-trigger" :class="{ 'schedule-enabled':scheduleBinding?.enabled }" :title="scheduleBinding?.enabled ? '自动调度已启用，点击设置' : '设置自动调度'" aria-label="设置自动调度" @click="scheduleOpen=true"><Clock3 :size="17"/><span v-if="scheduleBinding?.enabled" class="schedule-indicator"/></button>
      <button class="execution-icon" title="运行详情" aria-label="运行详情" :aria-expanded="open" @click="toggle"><MoreHorizontal :size="16"/></button>
      <button v-if="running && (!shared || shared.permission === 'OWNER' || fixedRun?.actor === shared.viewer && shared.permission === 'RUN')" class="execution-command" :disabled="stopping || fixedLoading || fixedRun?.status === 'CANCEL_REQUESTED'" @click="stopExecution"><Square :size="14"/>{{ stopping || fixedRun?.status === 'CANCEL_REQUESTED' ? '正在中止' : '中止' }}</button>
      <button v-if="!running && !nextAction && (!shared || shared.permission !== 'VIEW')" class="execution-command" :disabled="assistant.canInterrupt || starting || recoveryBusy || checking || repairing || fixedLoading || !online || shared?.outdated" title="使用当前输入执行，可重复运行" @click="startExecution"><Play :size="15"/>{{ starting ? '正在检查并启动' : recoveryBusy ? '正在恢复' : recoverableRun?.canResume ? '继续执行' : uncoveredBusinessStages.length ? '执行已固化部分' : '执行' }}</button>
      </div>
    </div>
    <p v-if="running || fixedError || !online" class="execution-health" role="status">{{ !online ? '网络已断开，显示上次同步状态。连接恢复后会自动更新。' : fixedError ? '暂时无法同步执行状态，正在尝试恢复连接。' : fixedRun?.status === 'QUEUED' ? `已接收，排队中（第 ${fixedRun.queuePosition || 1} 位）` : fixedRun?.status === 'CANCEL_REQUESTED' ? '已请求停止，正在等待当前操作结束；已提交的操作不会自动撤销。' : liveModelLabel || executionStatus(fixedActive ? fixedRun?.status : work.status) }}<span v-if="lastUpdated"> · 状态同步于 {{ lastUpdated }}</span><button v-if="online" class="text-button" @click="refreshRuns()">刷新</button></p>
    <p v-if="Object.keys(runInputs).length" class="interaction-message" role="status">仅本轮使用 {{ Object.values(runInputs).map(id => resources.find(r=>r.id===id)?.name).join('、') }} <button class="text-button" @click="selectInputs({})">恢复默认</button></p>
    <p v-if="recoverableRun?.canResume && !running" role="status" class="interaction-message">{{ recoverableRun.error }} 继续执行将保留已完成的成果，从未完成的步骤开始。</p>
    <p v-if="error && waiting?.kind !== 'APPROVAL'" role="alert">{{ error }}</p>
    <section v-if="nextAction" class="next-action" role="status" aria-label="下一步">
      <div><strong>{{ nextAction.title }}</strong><p>{{ nextAction.description }}</p></div>
      <button v-if="nextAction.label" class="next-action-button" :disabled="checking || repairing || assistant.canInterrupt || !online" @click="handleNextAction">{{ nextAction.label }}</button>
    </section>
    <section v-if="reviewOpen && verificationRun && !running && !shared" class="ux-surface verify-result">
      <label>请先到业务网站核对 {{ new Date(verificationRun.createdAt).toLocaleString() }} 这次操作，再填写核对依据
        <textarea v-model="reviewNote" rows="2" minlength="5" maxlength="2000" placeholder="至少 5 个字，请勿填写密码或验证码"/>
      </label>
      <p class="ux-caption">只记录结果，不会自动提交。无法确认时请保留待核对状态。</p>
      <button class="text-button" :disabled="reviewBusy || reviewNote.trim().length<5" @click="verify('CONFIRMED')">已确认办理成功</button>
      <button class="text-button" :disabled="reviewBusy || reviewNote.trim().length<5" @click="verify('NOT_CONFIRMED')">已确认未办理</button>
    </section>
    <p v-if="repairResult?.ready && !running" class="execution-health" role="status">{{ repairResult.message }}</p>
    <ManualBrowserComponent v-if="!shared && waiting?.kind === 'GUIDED_BROWSER'" :key="waiting.taskId" :task-id="waiting.taskId" :has-saved-files="savedFiles.length > 0" @resources-changed="fileSaved" @finished="refreshRuns()"/>
    <p v-if="workflowDescription" class="workflow-description" aria-label="工作流简述">{{ workflowDescription }}</p>
    <p v-if="downloadState === 'error'" role="status" class="execution-health">下载记录读取失败。<button class="text-button" @click="receiptRevision++">重试</button></p>
    <BrowserApprovalDialog v-if="waiting?.kind === 'APPROVAL'" :key="`${waiting.taskId}-${waiting.promptId}`" :content="waiting.message || ''" :error="error || fixedError" :busy="interactionBusy || stopping || !!fixedError" @approve="interact('approve')" @cancel="stopExecution" />
    <p v-if="waiting && waiting.kind !== 'APPROVAL' && waiting.kind !== 'GUIDED_BROWSER'" class="interaction-message" role="status">{{ waiting.message }}</p>
    <div v-if="open" class="execution-content">
      <RunTokenUsage v-if="!shared && fixedRun" :project="projectId" :session="work.sessionId" :run="fixedRun.id" :live="fixedActive" :stages="[...fixedRun.stages,...(fixedRun.businessStages || [])]"/>
      <p v-for="item in repairResult?.repaired || []" :key="item">{{ item }}</p>
      <p v-for="(issue,index) in repairResult?.issues || []" :key="`repair-${index}`">{{issue.title}}：{{issue.message}}</p>
      <p :title="readiness.detail">{{ fixed?.definition ? `已保存 v${fixed.definition.version} · ` : '' }}{{ readiness.label }}</p>
      <p v-if="latestRun?.quality && ['PASSED', 'FAILED'].includes(latestRun.quality.status)">{{ qualityLabel(latestRun) }}</p>
      <p v-if="recoverableRun?.resumeBlockedReason">{{ recoverableRun.resumeBlockedReason }}</p>
      <p v-for="(issue,index) in preflightIssues" :key="index">{{ issue.title }}：{{ issue.message }}</p>
      <details v-if="pendingRuns.length"><summary>待处理 {{ pendingRuns.length }} 轮提交</summary><p v-for="run in pendingRuns" :key="run.id">{{ executionStatus(run.status) }}<button v-if="run.status === 'QUEUED' && mayControl(run)" class="text-button" @click="cancelQueued(run)">取消本轮</button></p></details>
      <details v-if="latestRun?.quality?.status === 'FAILED'"><summary>查看未通过项</summary><p v-for="(check,index) in latestRun.quality.checks.filter(c => !c.passed)" :key="index">{{ check.message }}</p></details>
      <details v-for="task in procedures" :key="task.id"><summary>浏览器技术产物 · {{ task.savedProcedure ? '已保存' : '待整理' }}</summary>
        <p v-if="task.savedProcedure">{{ task.metadata?.procedure?.engine }} · {{ task.metadata?.procedure?.hash }}</p>
        <p v-if="task.savedProcedure?.notice || task.procedureError || task.metadata?.procedureError" role="status">{{ task.savedProcedure?.notice || task.procedureError || task.metadata?.procedureError }}</p>
        <a v-for="file in task.files?.filter(file => file.name === 'browser-procedure.json') || []" :key="file.url" :href="file.url" :download="file.name">下载固定浏览器脚本</a>
      </details>
      <template v-if="fixed?.definition"><p>实现 v{{ fixed.definition.version }} · {{ fixed.definition.verified ? '执行验证通过' : '尚未执行验证' }}</p><details v-for="step in fixed.definition.implementation.steps" :key="step.id"><summary>{{ step.title }} · {{ step.kind === 'SQL' ? '固定 SQL' : step.kind === 'TOOL' ? '固定工具调用' : '固定提示词' }}</summary><pre>{{ step.code }}</pre><pre>{{ JSON.stringify(step.inputs, null, 2) }}</pre></details><details><summary>实现校验值与模型配置</summary><pre>{{ fixed.definition.hash }}
{{ JSON.stringify(fixed.definition.implementation.modelSnapshot, null, 2) }}</pre></details></template>
      <p v-else>尚未固化实现</p>
      <details v-if="fixed?.artifacts?.length"><summary>已归档技术资源</summary>
        <p v-for="file in fixed.artifacts" :key="file.part"><a :href="shared ? workSharing.download(shared.id, file.resourceId, file.version) : `/api/files/${file.resourceId}/download?version=${file.version}`">{{ file.part === '@manifest' ? '实现清单' : file.part }} · 资源版本 {{ file.version }}</a></p>
      </details>
      <details v-for="run in fixed?.runs ?? []" :key="run.id"><summary>{{ new Date(run.createdAt).toLocaleString() }} · {{ run.status }} · {{ run.id.slice(0, 8) }}</summary><p v-if="run.error" role="alert">{{ run.error }}</p><pre>{{ JSON.stringify(run, null, 2) }}</pre>
        <div class="execution-actions"><button class="text-button" @click="loadDefinition(run.definitionId)">查看本轮实现版本</button><button class="text-button" @click="loadExecution(run.id)">查看步骤执行记录</button></div>
        <p v-for="step in run.stages.filter(s => s.output?.executionRecord)" :key="`${step.id}-record`"><a :href="shared ? workSharing.download(shared.id, step.output!.executionRecord!.resourceId, step.output!.executionRecord!.version) : `/api/files/${step.output!.executionRecord!.resourceId}/download?version=${step.output!.executionRecord!.version}`">{{ step.title }} · 执行说明</a></p>
        <pre v-if="historicalDefinitions[run.definitionId]">{{ JSON.stringify(historicalDefinitions[run.definitionId], null, 2) }}</pre>
        <template v-if="executionDetails[run.id]"><pre>{{ JSON.stringify(executionDetails[run.id].steps, null, 2) }}</pre>
          <template v-if="!shared"><p v-for="file in executionDetails[run.id].artifacts" :key="file.part"><a :href="`/api/files/${file.resourceId}/download?version=${file.version}`">下载执行记录</a></p></template>
        </template>
      </details>
      <details v-if="!shared"><summary>Agent 设计过程</summary>
      <div class="execution-actions"><label>执行记录 <select v-model="runId"><option v-for="id in runIds" :key="id" :value="id">{{ id === work.id ? '当前执行' : '历史执行' }} · {{ id }}</option></select></label><button class="text-button" :disabled="loading" @click="load"><RefreshCw :size="14"/>刷新</button></div>
      <RunTokenUsage v-if="runId && open" :project="projectId" :session="work.sessionId" :run="runId" :live="runId===work.id && running"/>
      <p v-if="loading" role="status">正在读取执行记录</p>
      <template v-else><p v-if="!visibleEvents.length">本轮暂无技术事件记录</p><details v-for="event in visibleEvents" :key="event.eventId"><summary>{{ event.payload.toolName || event.type }} · {{ new Date(event.createdAt).toLocaleString() }}</summary><pre>{{ JSON.stringify(event.payload, null, 2) }}</pre></details></template>
      <template v-if="runId === work.id"><p>{{ work.resultSummary }}</p><details><summary>全局工序与产物版本</summary><pre>{{ JSON.stringify(work.stages, null, 2) }}</pre></details><details><summary>执行结果与来源记录</summary><pre>{{ JSON.stringify(work.result, null, 2) }}</pre></details></template>
      </details>
    </div>
  </section>
</template>

<style scoped>
.workflow-description { margin: 12px 0; color: var(--text-muted); font-size: var(--font-body); line-height: 1.5; overflow-wrap: anywhere; }


.verify-result{padding:14px;background:var(--surface-subtle);border-radius:8px}
.verify-result textarea{display:block;width:100%;box-sizing:border-box;margin-top:8px}
.verify-result button{margin-right:12px}
.next-action{display:flex;align-items:center;justify-content:space-between;gap:20px;padding:18px 0;margin:12px 0 0;border-top:1px solid #e8edf4;line-height:1.7;color:#334155}.next-action>div{min-width:0}.next-action strong{font-size:14px}.next-action p{margin:5px 0 0;color:#728096;overflow-wrap:anywhere}.next-action-button{flex-shrink:0;border:0;border-radius:7px;padding:10px 16px;background:#246bce;color:white;font:inherit;cursor:pointer}.next-action-button:disabled{opacity:.5}@media(max-width:600px){.next-action{align-items:flex-start;flex-direction:column;gap:12px}}
.execution-health{font-size:12px;color:#748399;line-height:1.7;margin:8px 0}.execution-health button{margin-left:10px}.preflight-issues{font-size:12px;padding:12px;border-left:2px solid #c99244;background:#fffcf6;overflow-wrap:anywhere}

.version-label { font-size: 12px; color: var(--text-muted, #64748b); white-space: nowrap; }
.execution-command{display:inline-flex;align-items:center;gap:5px;height:32px;padding:0 8px;border:0;border-radius:4px;background:transparent;color:#236dcc;white-space:nowrap;cursor:pointer}.execution-command:hover{background:#f0f4f8}.execution-command:disabled{opacity:.5;cursor:default}
.execution-content{max-height:480px;overflow:auto;scrollbar-gutter:stable}
.execution-content p{overflow-wrap:anywhere;min-width:0}
.work-execution-global{border-block:1px solid #e4eaf1;margin:16px 0;padding:12px 0;font-size:12px;min-width:0}.execution-actions{display:flex;align-items:center;gap:20px;flex-wrap:wrap}.text-button{display:inline-flex;align-items:center;gap:6px;border:0;background:none;color:#236dcc;cursor:pointer;padding:6px 0}.text-button:disabled{opacity:.5;cursor:default}.repeat-work,.execution-content{padding:16px 0}.repeat-work h2{font-size:16px}.repeat-work textarea{box-sizing:border-box;display:block;width:100%;margin:8px 0 16px;padding:12px;border:1px solid #dce4ee;border-radius:6px;font:inherit;resize:vertical}.repeat-work fieldset{border:1px solid #e4eaf1;max-height:220px;overflow:auto}.input-choice{display:flex;gap:8px;padding:8px 0;align-items:flex-start;overflow-wrap:anywhere}.repeat-work p{color:#627895;line-height:1.8}.execution-content label{min-width:0;max-width:100%}select{max-width:100%;padding:6px;border:1px solid #dce4ee;background:white}details{margin:12px 0}summary{cursor:pointer;overflow-wrap:anywhere}pre{padding:12px;background:#f6f8fb;white-space:pre-wrap;overflow-wrap:anywhere;max-height:420px;overflow:auto}button:focus-visible,select:focus-visible{outline:2px solid #236dcc;outline-offset:3px}

.schedule-trigger{position:relative}.schedule-trigger.schedule-enabled{color:#236dcc}.schedule-indicator{position:absolute;right:1px;top:1px;width:6px;height:6px;background:#289b72;border-radius:50%;border:1px solid white}
</style>

<style scoped>
.work-execution-global{border:0;margin:0;padding:0}
.execution-heading{display:flex;align-items:flex-start;gap:12px}
.execution-heading-main{flex:1;min-width:0}
.execution-tools{display:flex;gap:4px;flex-shrink:0;padding-top:8px}
.waiting-label{align-self:center;color:#865d20;white-space:nowrap}.interaction-message{white-space:pre-wrap;overflow-wrap:anywhere;max-height:120px;overflow:auto;color:#65756d;margin:6px 0;line-height:1.6}
@media(max-width:600px){.execution-heading{flex-wrap:wrap;gap:4px}.execution-heading-main{flex-basis:100%}.execution-tools{flex-wrap:wrap;max-width:100%;padding-top:0;margin-left:auto}}
.execution-icon{display:inline-flex;align-items:center;justify-content:center;width:32px;height:32px;padding:0;border:0;border-radius:4px;background:transparent;color:#738195;cursor:pointer}
.execution-icon:hover,.execution-icon[aria-expanded="true"]{background:#f0f4f8;color:#236dcc}
.execution-icon:disabled{opacity:.4;cursor:default}
</style>

<style scoped>
.queue-summary,.quality-summary,.recovery-summary{font-size:12px;color:#61748a;margin:8px 0}.queue-summary summary{cursor:pointer}.queue-summary p{display:flex;align-items:center;gap:8px;flex-wrap:wrap}
</style>
