<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { Share2, ArrowRight, Files, MessageSquare, Paperclip, RefreshCw, Pencil, Info, LoaderCircle } from 'lucide-vue-next'
import { api, type AgentWork, type FixedWorkState, type ArtifactRef, type CitationSource, type Project, type WorkspaceResource, type WorkRepairResult } from '../api/client'
import { feedbackContext, resolveArtifact, workStages, workStatus, workStatusLabels, preferredExecutionStage, primaryArtifacts, supportingArtifacts } from '../domain/agentWork'
import { useAssistantStore } from '../stores/assistant'
import ResourceWorkbench from './ResourceWorkbench.vue'
import NativeDocument from './NativeDocument.vue'
import WorkExecution from './WorkExecution.vue'
import { withFixedExecution } from '../domain/fixedWork'
import { isNativeDocument } from '../domain/nativeDocument'
import { ElMessageBox } from 'element-plus'
import { businessText } from '../domain/workProgress'
import type { WorkShareState } from '../api/workSharing'
import WorkShareDialog from './WorkShareDialog.vue'
import WorkResults from './WorkResults.vue'
import BrowserExecutionProgress from './BrowserExecutionProgress.vue'
import ProgressSteps from './ProgressSteps.vue'
import { businessProgressSteps } from '../domain/progressSteps'
import ExecutionReceipt from './ExecutionReceipt.vue'
import WorkApplicationInput from './WorkApplicationInput.vue'
import { readDraft, saveDraft } from '../domain/localDraft'
import { workResults } from '../domain/workResults'

const props = defineProps<{ project: Project; resources: WorkspaceResource[]; internal?: Set<string>; workId?: string; shared?: WorkShareState }>()
const emit = defineEmits<{ works: [works: AgentWork[]]; started: [sessionId: string]; openResource: [id: string]; addInput: []; resourcesChanged: []; openSource: [citation: CitationSource]; manageData: []; useAsInput: [resource: WorkspaceResource]; deleteResource: [resource: WorkspaceResource]; openBrowserView: [taskId: string] }>()
const assistant = useAssistantStore()
const works = ref<AgentWork[]>([]), stageId = ref(''), artifactId = ref('')
const error = ref(''), loading = ref(true)
const goalOpen = ref(false)
const execution = ref<InstanceType<typeof WorkExecution>>()
const repairing = ref(false)
async function repairWithAgent(result: WorkRepairResult) {
  if (!['CONTINUE_BUSINESS','RESUME_GENERATION'].includes(result.nextAction || '') || repairing.value || !work.value) return
  const project=props.project.id, session=work.value.sessionId
  repairing.value=true
  try {
    if (!await talk() || props.project.id!==project || work.value?.sessionId!==session) return
    if (assistant.canInterrupt) { error.value='当前任务正在处理，请稍候查看对话。'; return }
    const draft=assistant.input
    const request=result.nextAction === 'RESUME_GENERATION' ? '继续执行' : `继续完成原业务任务：${result.sourceGoal || work.value.goal}。原浏览器任务编号：${result.sourceTaskId || '请从当前对话核对'}。本次用户已选择继续业务。先读取已有成果和错误记录，仅补齐缺失内容；若数据变化则保证同一批结果的一致性。新增网站按正常授权流程处理，不重复已完成的对外提交。完成后系统自动保存可重复执行的工序。`
    await assistant.send(project,request)
    if (assistant.sessionId===session && draft && (!assistant.input || assistant.input===request)) assistant.input=draft
    if (assistant.error) error.value=assistant.error
    executionChanged()
  } catch(e) { error.value=e instanceof Error ? e.message : 'Agent 排查暂未完成' }
  finally { repairing.value=false }
}
function reviewSaved() { execution.value?.reviewSaved(); executionChanged() }
const sharing = ref(false)
const resultState = computed(() => props.shared?.fixed ?? (fixedState.value && fixedState.value.sessionId === baseWork.value?.sessionId ? fixedState.value.state : null))
async function talk() {
  if (props.shared) { assistant.open = true; window.dispatchEvent(new Event('finflow:focus-shared-input')); return true }
  const project = props.project.id, session = work.value?.sessionId
  try {
    if (assistant.canInterrupt && session && assistant.sessionId !== session) throw new Error('另一项工作正在处理，请先完成或停止后再切换对话。')
    await assistant.ensureSession(project)
    if (props.project.id !== project || work.value?.sessionId !== session) return false
    if (session && assistant.sessionId !== session) {
      if (!assistant.sessions.some(item => item.id === session)) assistant.sessions = (await api.listAssistantSessions()).filter(item => item.projectId === project)
      await assistant.switchSession(session)
      if (assistant.sessionId !== session) throw new Error('这项工作的对话暂时无法打开，请刷新后重试。')
    }
    const oldDraftKey = `work:${project}:${session}:owner`
    const oldDraft = readDraft(oldDraftKey)
    if (oldDraft && !assistant.input.trim()) {
      assistant.input = oldDraft
      saveDraft(`assistant:${project}:${assistant.sessionId}`, oldDraft)
      saveDraft(oldDraftKey, '')
    }
    assistant.open = true
    window.dispatchEvent(new Event('finflow:focus-agent-input'))
    return true
  } catch (e) { error.value = e instanceof Error ? e.message : '对话暂时无法打开'; return false }
}

let generation = 0, timer: ReturnType<typeof setTimeout> | undefined
const baseWork = computed(() => props.shared?.work ?? (props.workId ? works.value.find(w => w.sessionId === props.workId || w.id === props.workId) : works.value[0]))
const fixedState = ref<{ sessionId: string; state: FixedWorkState } | null>(null)
const work = computed(() => baseWork.value ? withFixedExecution(baseWork.value, props.shared?.fixed ?? (fixedState.value?.sessionId === baseWork.value.sessionId ? fixedState.value.state : null)) : undefined)
function fixedUpdated(sessionId: string, state: FixedWorkState) { fixedState.value = { sessionId, state } }
// Show the outcome of the exact delegated run, never that of a later manual execution.
watch([resultState, () => assistant.run?.result?.fixedRunId, () => assistant.sessionId], ([state, id, session]) => {
  if (props.shared || !state || !id || !session || baseWork.value?.sessionId !== session || typeof id !== 'string') return
  const index = state.runs.findIndex(item => item.id === id)
  const run = state.runs[index]
  if (!run || run.definitionId !== state.definition?.id || run.interaction) return
  const stages = run.businessStages ?? []
  if (!stages.length || !state.definition.implementation.steps.some(step => {
    if (step.kind !== 'TOOL') return false
    try { return JSON.parse(step.code).tool === 'object.progress' } catch { return false }
  })) return
  const previous = state.runs.slice(index + 1).find(r => r.definitionId === run.definitionId && r.status === 'SUCCEEDED')
  const primary = stages.flatMap(s => s.outputs.filter(o => o.role === 'PRIMARY'))
  const prior = previous?.businessStages?.flatMap(s => s.outputs.filter(o => o.role === 'PRIMARY')) ?? []
  const unchanged = primary.length > 0 && primary.length === prior.length && primary.every(o =>
    prior.some(p => p.resourceId === o.resourceId && p.version === o.version))
  const status = run.status
  const receipt = { session, run:id, status }
  if (status === 'SUCCEEDED') {
    assistant.workflowReceipt = { ...receipt, label:'处理完成', message: unchanged
      ? '已核对，这份记录已处理过。任务表和简报沿用原版本，没有重复记账。'
      : '任务表和进展简报已保存。打开简报可查看进度变化、待协调事项和每个人的剩余工时。' }
  } else if (status === 'FAILED' || status === 'CANCELED') {
    assistant.workflowReceipt = { ...receipt, label:status === 'FAILED' ? '未完成' : '已停止', message:'请在「我的工作」查看已保存的成果和未完成的步骤。' }
  } else {
    assistant.workflowReceipt = { ...receipt, label:'工作流处理中', message:'正在核对任务记录并整理简报。' }
  }
}, {immediate:true})
function executionChanged() { emit('resourcesChanged'); clearTimeout(timer); void refresh() }
const workTitle = computed(() => work.value?.title || work.value?.stages.at(-1)?.title || '未命名工作')
async function renameWork() {
  if (!work.value) return
  const current = work.value
  try {
    const result = await ElMessageBox.prompt('概括这项工作的核心目标', '重命名工作', { inputValue: workTitle.value, inputValidator: value => Boolean(value?.trim()) && value.length <= 40 || '请输入1到40个字符', confirmButtonText: '保存', cancelButtonText: '取消' })
    await api.renameWork(props.project.id, current.sessionId, result.value.trim()); clearTimeout(timer); await refresh()
  } catch (e) { if (e instanceof Error) error.value = e.message }
}
const browserSummary = ref('')
const browserRun = computed(() => resultState.value?.runs[0])
const hasBrowserExecution = computed(() => resultState.value?.definition?.implementation.steps.some(s => s.kind === 'TOOL' && /\"tool\"\s*:\s*\"browser\.replay\"/.test(s.code)))
watch(() => `${props.project.id}:${baseWork.value?.sessionId}:${browserRun.value?.id}`, () => { browserSummary.value = '' })
const stages = computed(() => work.value ? workStages(work.value) : [])
const progressSteps = computed(() => businessProgressSteps(stages.value))
const awaitingActiveWork = computed(() => !props.shared && assistant.canInterrupt && !!props.workId && props.workId === assistant.sessionId && !baseWork.value)
const stage = computed(() => stages.value.find(s => s.id === stageId.value) ?? (work.value ? preferredExecutionStage(work.value) : undefined))
const stageResults = computed(() => work.value && stage.value ? workResults(work.value, resultState.value, stage.value.id) : [])
const outputRefs = computed(() => primaryArtifacts(stage.value?.outputs ?? []))
const supportingRefs = computed(() => supportingArtifacts(stage.value?.outputs ?? []))
const selectedRef = computed(() => outputRefs.value.find(r => r.resourceId === artifactId.value) ?? outputRefs.value[0])
const selected = computed(() => selectedRef.value ? resolveArtifact(selectedRef.value, props.resources) : null)
const status = computed(() => work.value ? workStatusLabels[workStatus(work.value)] ?? work.value.status : '')
const question = computed(() => stages.value.find(s => s.status === 'WAITING_INPUT' && s.question)?.question)


async function refresh(initial = false) {
  if (props.shared) { loading.value = false; return }
  const current = ++generation, projectId = props.project.id
  if (initial) loading.value = true
  try {
    const nextWorks = await api.listWorks(projectId)
    if (generation !== current || props.project.id !== projectId) return
    works.value = nextWorks; emit('works', nextWorks); error.value = ''
  } catch (e) { if (generation === current) error.value = e instanceof Error ? e.message : '工作没有加载' }
  finally { if (generation === current) { loading.value = false; timer = setTimeout(() => void refresh(), 4000) } }
}
watch(() => props.project.id, () => {
  clearTimeout(timer); works.value = []; stageId.value = ''; artifactId.value = ''
  void refresh(true)
}, { immediate: true })
watch(() => work.value?.id, () => { stageId.value = ''; artifactId.value = '' })
onBeforeUnmount(() => { generation++; clearTimeout(timer) })


async function requestFeedback(text = '') {
  if (!work.value || !stage.value) return
  if (assistant.canInterrupt && assistant.sessionId !== work.value.sessionId) { error.value = '请先完成当前对话再切换工作'; return }
  try {
    if (!await talk()) return
    if (!props.shared && !assistant.input.trim()) assistant.input = feedbackContext(work.value, stage.value, outputRefs.value, text || '我想补充或修改：')
  } catch (e) { error.value = e instanceof Error ? e.message : '对话没有打开' }
}
function title(ref: ArtifactRef) { return props.resources.find(r => r.id === ref.resourceId)?.name ?? '资料尚未同步或已删除' }
function readable(text: string) {
  let value = businessText(text).replace(/\bREADY\b/g, '可用')
  for (const resource of props.resources) value = value.replaceAll(resource.id, resource.name)
  return value
}
</script>

<template>
  <section class="agent-work-overview">
    <WorkShareDialog v-if="sharing && work" :project-id="project.id" :session-id="work.sessionId" @close="sharing = false" @saved="emit('resourcesChanged')"/>
    <p v-if="error" role="alert" class="work-error">{{ error }}</p>
    <div v-if="loading" class="resource-state">正在读取工作记录</div>
    <template v-else-if="work">
      <WorkExecution ref="execution" :internal="internal" :repairing="repairing" :shared="shared" :work="baseWork || work" :project-id="project.id" :resources="resources" @resources-changed="emit('resourcesChanged')" @executed="executionChanged" @state="fixedUpdated" @talk="talk" @repair="repairWithAgent">
        <template #heading>
      <header class="agent-work-heading compact-heading"><div class="work-title-line"><h1>{{ workTitle }}</h1><button v-if="!shared" class="text-button compact-icon" title="重命名工作" aria-label="重命名工作" @click="renameWork"><Pencil :size="14"/></button><span class="work-status">{{ status }}</span><button class="text-button compact-icon" title="原始要求" aria-label="原始要求" :aria-expanded="goalOpen" @click="goalOpen = !goalOpen"><Info :size="15"/></button><button v-if="!shared" class="text-button compact-icon" title="分享工作流" aria-label="分享工作流" @click="sharing = true"><Share2 :size="15"/></button></div></header>
        </template>
      </WorkExecution>
      <p v-if="goalOpen" class="stage-summary">{{ work.goal }}</p>
      <WorkApplicationInput v-if="shared || !resultState?.definition && !assistant.open" :input-guide="resultState?.definition?.implementation.inputGuide" :fixed="!!resultState?.definition" :work="work" :project-id="project.id" :shared="shared" @changed="executionChanged" @attach="emit('addInput')"/>

      <div class="work-progress-row">
        <details v-if="stages.length" class="work-progress-disclosure work-disclosure" :key="work.sessionId" open>
          <summary><span class="progress-label">工作进展</span><strong>{{ stage?.title }}</strong><span v-if="stages.length > 1" class="progress-count">{{ stages.filter(s => s.status === 'SUCCEEDED').length }}/{{ stages.length }}</span></summary>
          <ProgressSteps :steps="progressSteps" label="业务工序" selectable :selected-id="stage?.id" @select="stageId = $event; artifactId = ''"/>

        </details>
        <span v-else class="progress-label">当前成果</span>
        <button class="text-button progress-talk" @click="talk"><MessageSquare :size="14"/>{{ assistant.open ? '修改要求' : '打开对话' }}</button>
      </div>
      <div v-if="question && stage?.status !== 'WAITING_INPUT'" class="work-question" role="status"><span>{{ question }}</span><button class="text-button" @click="talk">补充说明<ArrowRight :size="14"/></button></div>
      <template v-if="stage">
        <div v-if="stage.question && stage.status === 'WAITING_INPUT'" class="work-question"><strong>需要你的输入</strong><p>{{ stage.question }}</p><button class="text-button" @click="requestFeedback()">补充输入<ArrowRight :size="14"/></button></div>
        <template v-if="stage">
          <WorkResults v-if="stageResults.length" :work="work" :state="resultState" :stage-id="stage.id" :resources="resources" :share-id="shared?.id" @talk="talk" @open-resource="emit('openResource', $event)" @resources-changed="emit('resourcesChanged')" @open-source="emit('openSource', $event)" @manage-data="emit('manageData')" @use-as-input="emit('useAsInput', $event)" @delete-resource="emit('deleteResource', $event)"/>
          <template v-else>
          <div v-if="!outputRefs.length && !stage.summary" class="work-empty">{{ stage.status === 'SUCCEEDED' ? '已完成，本步没有文件成果。' : stage.status === 'RUNNING' ? '正在处理，成果将在这里展示。' : stage.status === 'FAILED' ? '本步未完成，详情请查看对话。' : '完成后，成果将在这里展示。' }}</div>
          <div v-else-if="outputRefs.length" class="artifact-bar"><label class="artifact-select"><Files :size="14"/><select :value="selectedRef?.resourceId" aria-label="工序产物" @change="artifactId = ($event.target as HTMLSelectElement).value"><option v-for="item in outputRefs" :key="item.resourceId" :value="item.resourceId">{{ title(item) }} · v{{ item.version }}</option></select></label><template v-if="selectedRef && selected && !selected.stale && !selected.missing"><button class="text-button compact-icon" title="展开阅读" aria-label="展开阅读" @click="emit('openResource', selectedRef.resourceId)"><ArrowRight :size="15"/></button></template></div>
          <template v-if="selectedRef && selected">
            <section v-if="selected.stale" class="work-question">产物已更新为第 {{ selected.resource?.currentVersion }} 版。此工序引用第 {{ selectedRef.version }} 版，需重新核对。<button class="text-button" @click="emit('openResource', selectedRef.resourceId)">查看当前版本</button><button v-if="!shared" class="text-button" @click="requestFeedback(`请核对${title(selectedRef)}的最新版本，确认其输入与后续工序仍然有效后更新工序引用。保留旧版本和检查记录。`)">核对新版并更新工序</button><details v-if="selected.resource && isNativeDocument(selected.resource.name, selected.resource.mediaType)"><summary>查看引用的第 {{ selectedRef.version }} 版</summary><NativeDocument :share-id="shared?.id" :key="`${selectedRef.resourceId}-${selectedRef.version}`" :resource-id="selectedRef.resourceId" :requested-version="selectedRef.version" :kind="selected.resource.resourceType === 'DELIVERABLE' ? 'deliverables' : 'files'" /></details></section>
            <p v-else-if="selected.missing" class="work-empty">资料尚未同步或已删除。<button class="text-button" @click="emit('resourcesChanged')"><RefreshCw :size="14"/>同步资料</button></p>
            <template v-else-if="selected.resource">
              <div class="stage-resource-preview"><ResourceWorkbench :share-id="shared?.id" compact :key="`${selected.resource.id}-${selected.resource.currentVersion}`" :resource="selected.resource" :location="`第 ${selected.resource.currentVersion} 版`" @open-source="emit('openSource', $event)" @resources-changed="emit('resourcesChanged')" @manage-data="emit('manageData')" @use-as-input="emit('useAsInput', $event)" @delete-resource="emit('deleteResource', $event)" /></div>
            </template>
          </template>
          </template>
        </template>
          <details v-if="supportingRefs.length" class="supporting-artifacts work-disclosure"><summary>辅助材料 · {{ supportingRefs.length }}</summary><button v-for="item in supportingRefs" :key="item.resourceId" class="stage-input" @click="emit('openResource', item.resourceId)"><Paperclip :size="14"/>{{ title(item) }} · v{{ item.version }}</button></details>
          <details v-if="stage.summary && outputRefs.length" class="stage-summary-disclosure work-disclosure"><summary>工序摘要</summary><p class="stage-summary">{{ readable(stage.summary) }}</p></details><template v-else-if="stage.summary && (stage.summary.length > 240 || stage.status === 'FAILED')"><p v-if="stage.status !== 'FAILED'" class="stage-summary">{{ stage.status === 'FAILED' ? '本次任务未完成，请核对实际结果，不要重复提交。' : '本次处理记录已保存，可展开查看。' }}<template v-if="/旧值|错值|旧报价|正文.*不一致/.test(stage.summary)"> 正文数据可能与本次查询不一致，需要核对。</template></p><details class="stage-summary-disclosure work-disclosure"><summary>查看详细记录</summary><p class="stage-summary">{{ readable(stage.summary) }}</p></details></template><p v-else-if="stage.summary" class="stage-summary">{{ readable(stage.summary) }}</p>
        <details v-if="stage.inputs.length" class="supporting-artifacts work-disclosure"><summary>参考资料<span v-if="stage.inputs.length"> · {{ stage.inputs.length }}</span></summary><div v-for="item in stage.inputs" :key="item.resourceId" class="stage-input"><Paperclip :size="16"/><span>{{ title(item) }}<small>第 {{ item.version }} 版{{ resolveArtifact(item, resources).stale ? ' · 来源已变化' : '' }}</small></span><button class="text-button" :disabled="resolveArtifact(item, resources).missing" @click="emit('openResource', item.resourceId)">查看</button></div><p v-if="!stage.inputs.length" class="work-empty">此步尚未登记输入，可从左侧资料选择补充。</p><details v-if="!shared"><summary>从项目资料选择</summary><button v-for="resource in resources" :key="resource.id" class="stage-input" @click="emit('useAsInput', resource)"><Paperclip :size="15"/>{{ resource.name }} · 第 {{ resource.currentVersion }} 版<ArrowRight :size="14"/></button></details><button v-if="!shared" class="text-button" @click="emit('addInput')"><Paperclip :size="15"/>上传新资料到项目</button></details>
      </template>
      <details v-if="!shared && hasBrowserExecution && browserRun && baseWork" class="browser-progress-detail work-disclosure" :key="`${baseWork.sessionId}:${browserRun.id}`">
            <summary><span>技术执行记录 · 浏览器</span><span v-if="browserSummary" class="browser-progress-summary">{{ browserSummary }}</span></summary>
            <BrowserExecutionProgress :project-id="project.id" :session-id="baseWork.sessionId" :run="browserRun" @summary="browserSummary = $event" @open-viewer="emit('openBrowserView',$event)"/>
      </details>
      <ExecutionReceipt @saved="reviewSaved" v-if="!shared && browserRun && baseWork" :project-id="project.id" :session-id="baseWork.sessionId" :run="browserRun" :runs="resultState?.runs"/>
    </template>
    <template v-else-if="awaitingActiveWork"><header class="agent-work-heading"><h1>正在执行</h1></header><div class="work-start-empty" role="status"><LoaderCircle class="pending-work-spinner" :size="20"/>正在同步当前工作进展，成果将在这里展示。</div></template>
    <template v-else><header class="agent-work-heading"><h1>开始一项工作</h1></header><div class="work-start-empty"><button class="text-button" @click="talk"><MessageSquare :size="18"/>与 Agent 对话</button><button class="text-button" @click="emit('addInput')"><Paperclip :size="16"/>添加资料</button></div></template>
  </section>
</template>

<style scoped>
.work-start-empty{display:flex;align-items:center;justify-content:center;gap:24px;min-height:260px;flex-wrap:wrap}
.agent-work-overview .compact-heading .work-title-line{display:flex;align-items:center;gap:8px;flex-wrap:wrap}
.work-status{font-size:11px;color:#7b8794}
.compact-icon{flex-shrink:0;justify-content:center;width:28px;height:28px}
.agent-work-overview .business-tabs{align-items:center;margin:0;gap:20px}
.business-tabs .stage-feedback{margin-left:auto}
.artifact-bar{display:flex;align-items:center;gap:12px;flex-wrap:wrap;padding:8px 0}
.artifact-select{display:flex;align-items:center;gap:6px;flex:1;min-width:0}
.artifact-select select{max-width:100%;min-width:0;width:100%;border:0;background:transparent;padding:6px 0;color:#536273;font:inherit;font-size:12px;text-overflow:ellipsis}
.artifact-bar>.text-button{flex-shrink:0}

.agent-work-overview{background:white;min-height:100%;padding:28px;letter-spacing:0}.agent-work-heading{display:flex;justify-content:space-between;align-items:flex-start;gap:16px}.agent-work-heading>div{min-width:0}.agent-work-heading small{color:#8491a3;font-size:11px}.agent-work-heading h1{font-size:21px;line-height:1.5;margin:8px 0;overflow-wrap:anywhere;white-space:pre-wrap}.agent-work-heading p{color:#947135;font-size:12px}.business-stage-title{display:flex;align-items:center;justify-content:space-between;gap:14px;margin:22px 0 8px}h2{font-size:16px;margin:0;overflow-wrap:anywhere}.business-tabs{display:flex;gap:24px;border-bottom:1px solid #e4eaf1;margin-bottom:20px}.business-tabs button{display:flex;align-items:center;gap:6px;padding:12px 0;background:none;border:0;border-bottom:2px solid transparent;color:#8090a3;cursor:pointer;font-size:12px}.business-tabs .active{color:#236dcc;border-color:#236dcc}.text-button{display:inline-flex;gap:6px;align-items:center;background:none;border:0;color:#236dcc;font-size:12px;cursor:pointer;padding:6px 0}.text-button:disabled{opacity:.5;cursor:default}.work-question{border-left:3px solid #c5a363;background:#fdf9f1;padding:14px 16px;font-size:12px;margin:16px 0;line-height:1.8}.stage-summary{font-size:13px;line-height:1.9;white-space:pre-wrap;overflow-wrap:anywhere}.work-empty{padding:25px 0;color:#8390a2;font-size:12px}.artifact-switcher{display:flex;gap:16px;overflow:auto;border-bottom:1px solid #e5eaf1;margin-top:18px}.artifact-switcher button{display:flex;gap:7px;align-items:center;background:none;border:0;border-bottom:2px solid transparent;padding:12px 0;color:#77869a;white-space:nowrap;cursor:pointer;font-size:12px}.artifact-switcher button.active{color:#236dcc;border-color:#236dcc}.artifact-actions{display:flex;justify-content:space-between;align-items:center;gap:12px;padding:12px 0}.review-success{display:flex;gap:6px;align-items:center;color:#29816b;font-size:12px}.stage-resource-preview{height:650px;min-height:420px;border-top:1px solid #e4eaf1;overflow:hidden}.stage-resource-preview :deep(.resource-workbench){height:100%;min-width:0}.stage-input{display:flex;align-items:center;gap:10px;padding:14px 0;border:0;border-bottom:1px solid #e4eaf1;background:none;width:100%;text-align:left;font-size:12px}.stage-input span{flex:1;min-width:0;overflow-wrap:anywhere}.stage-input small{display:block;color:#8190a2;font-size:10px;margin-top:4px}.work-execution{display:grid;grid-template-columns:80px minmax(0,1fr);font-size:12px;gap:12px}.work-execution dt{color:#8794a4}.work-execution dd{margin:0;overflow-wrap:anywhere}details{margin:18px 0;font-size:12px}summary{cursor:pointer;color:#627895}pre{padding:15px;background:#f6f8fb;white-space:pre-wrap;overflow-wrap:anywhere;max-height:420px;overflow:auto;font-size:11px}.new-agent-work{margin:22px 0 36px}.new-agent-work label,.work-feedback label{display:block;font-size:13px}.new-agent-work textarea,.work-feedback textarea{display:block;box-sizing:border-box;width:100%;resize:vertical;padding:12px;border:1px solid #dce4ee;border-radius:6px;margin:10px 0;font:inherit;line-height:1.8}.new-agent-work>div{display:flex;justify-content:space-between;gap:12px}.work-feedback{padding:15px 0;border-bottom:1px solid #e4eaf1}.work-feedback p,.work-error{font-size:12px;color:#b65858}.existing-resources{border-top:1px solid #e4eaf1;padding-top:24px}.existing-resources button{cursor:pointer}@media(max-width:620px){.agent-work-overview{padding:20px 16px}.agent-work-heading h1{font-size:19px}.stage-resource-preview{height:560px}.business-tabs{gap:18px}}

.agent-work-overview{padding:24px;max-width:1200px;margin:0 auto}
.agent-work-overview .compact-heading h1{font-size:19px;line-height:1.5;margin:0}
.work-status{padding:3px 7px;background:#f3f5f8;border-radius:5px;color:#778598;white-space:nowrap}
.work-progress-row{display:flex;align-items:flex-start;gap:16px;padding:14px 0;border-top:1px solid #edf0f4;border-bottom:1px solid #edf0f4}
.work-progress-disclosure{flex:1;min-width:0;margin:0}
.work-progress-disclosure>summary{align-items:center;gap:8px;min-height:36px}
.pending-work-spinner{color:#236dcc;animation:pending-work-spin 1.1s linear infinite}
@keyframes pending-work-spin{to{transform:rotate(360deg)}}
@media(prefers-reduced-motion:reduce){.pending-work-spinner{animation:none}}
.progress-label{font-size:12px;color:#627895;white-space:nowrap;line-height:28px}
.browser-progress-detail{margin:12px 0 0;padding-top:8px;border-top:1px solid #edf0f4}.browser-progress-detail>summary{display:flex;align-items:center;gap:8px;flex-wrap:wrap}.browser-progress-summary{font-size:11px;color:#748399;overflow-wrap:anywhere}
.work-progress-disclosure>summary>strong{font-size:12px;font-weight:500;color:#43566d;overflow-wrap:anywhere}
.progress-count{font-size:12px;color:#8a97a7;white-space:nowrap}
.progress-talk{margin-left:auto;white-space:nowrap;color:#71849b}
.work-empty{padding:32px 16px;text-align:center;background:#fafbfd;border-radius:8px;margin:16px 0;color:#8a97a7}
@media(max-width:620px){.agent-work-overview{padding:18px 14px}.work-progress-row{gap:8px}.work-progress-disclosure>summary{flex-wrap:wrap;gap:4px 8px}}
</style>

<style scoped src="../styles/workDisclosure.css"></style>
