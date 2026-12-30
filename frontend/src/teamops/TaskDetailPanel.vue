<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { ElMessageBox } from 'element-plus'
import { ArrowUpRight, CalendarClock, CircleCheck, FileText, GitBranch, MoreHorizontal, RefreshCw, Paperclip, Download, Sparkles } from 'lucide-vue-next'
import type { Activity, Directory, Task, TaskDetail } from './types'
import { get, write } from './api'
import { memberOptions } from './directory'
import { dateTime, namesOf, riskLabels, statusLabels } from './labels'
import { actionBody, actionLabels, evidenceLink, inScope, inconsistentProgress, message, needsReason, newAction, reviewersInScope, timeZone, unitPath } from './formSupport'
import AssigneeField from './AssigneeField.vue'
import type { WorkspaceResource } from '../api/client'
import PersonalEvidenceField from './PersonalEvidenceField.vue'
import { attachmentLabel, canAssist, evidenceFiles, personalTaskPath, type OutputChoice } from './personalEvidence'
import { reminderText, type TaskIntent } from './workload'
import TaskComposer from './TaskComposer.vue'
import TaskDelegation from './TaskDelegation.vue'
import HandoffPassages from './HandoffPassages.vue'
import ImpactSample from './ImpactSample.vue'
import { showSource } from './taskComposer'
import WeTaskFilesConsent from './WeTaskFilesConsent.vue'
const fileGrant = ref<InstanceType<typeof WeTaskFilesConsent>>()
import ConnectorAction from './ConnectorAction.vue'
import ExecutionAid from './ExecutionAid.vue'
import TaskGuide from './TaskGuide.vue'
import StagePanel from './StagePanel.vue'
import PrivateSnippet from './PrivateSnippet.vue'
import { useConnectors } from './useConnectors'
import { useAutomaticWeTask } from './useWeTaskWorkspace'
import { actionCue, deliveryBlock, handoffAction, handoffDraft, handoffRefs, memberActions, openDraft, progressLine, reviewedText, saveDraft, taskActions, type ActionDraft } from './taskActionDraft'
import { aidFields, detailActions, proposedTransfer, type AidDraft } from './taskDetailFlow'
import { currentNote, reception } from './taskReception'
import './forms.css'

const props = defineProps<{
  tenant: string; directory: Directory; actor: string; taskId: string; revision: number; intent?: TaskIntent | {id:string; version:number; action:'PROGRESS'|'BLOCK'}
  personalProjectId?: string; personalOutputs?: WorkspaceResource[]
}>()
const emit = defineEmits<{
  delegationChanged: []
  decide: [id: string]; capture: [id: string]; assist: [task: Task]; close: []; saved: [id: string]; open: [id: string]; create: [parent: Task]; meeting: [id: string]
}>()
const names = computed(() => namesOf(props.directory))
const { connectors, connectorError, retryConnectors } = useConnectors(() => props.directory)
const detail = ref<TaskDetail>()
const task = computed(() => detail.value?.task)
const automatic = useAutomaticWeTask(props.tenant, () => task.value?.projectId)
const source = computed(() => detail.value?.source)
const block = computed(() => detail.value && deliveryBlock(detail.value))
const actions = computed(() => task.value ? taskActions(task.value, !!block.value) : [])
const editorActions = computed(() => memberActions(actions.value))
const drafts = new Map<string, ActionDraft>()
// The immediate task watcher calls stopEditing() during setup, before the first request.
const originals = new Map<string, string>()
let deciding = false
const history = computed(() => [...(detail.value?.history || [])].sort((a, b) => b.version - a.version))
const guidance = computed(() => {
  if (task.value?.status !== 'BLOCKED') return
  const latest = history.value.find(h => ['GUIDANCE', 'BLOCK', 'ASSIGN', 'APPROVE_TRANSFER'].includes(h.action))
  return latest?.action === 'GUIDANCE' ? latest : undefined
})
const lastReminder = computed(() => history.value.find(e => e.action === 'REMIND' && e.owner === task.value?.owner))
const waitingReminder = computed(() => task.value?.owner === props.actor && lastReminder.value &&
  history.value.every(e => e.version <= lastReminder.value!.version || ['GUIDANCE','REMIND'].includes(e.action))
    ? lastReminder.value : undefined)
const intentNotice = ref('')
let prepared = false
const transfer = computed(() => task.value?.transferPending && history.value.find(h => h.action === 'REQUEST_TRANSFER'))
const pending = computed(() => task.value?.status === 'SUBMITTED' && history.value.find(h => h.action === 'SUBMIT'))
const progress = computed(() => {
  if (!['IN_PROGRESS', 'RETURNED_FOR_REVISION'].includes(task.value?.status ?? '')) return
  const item = history.value.find(h => ['PROGRESS', 'SUBMIT', 'RETURN', 'ASSIGN', 'APPROVE_TRANSFER', 'BLOCK', 'EXTEND'].includes(h.action))
  return item?.action === 'PROGRESS' ? item : undefined
})
const readiness = computed(() => actions.value.some(id => id === 'ACCEPT' || id === 'SUBMIT') ? block.value : '')
const maySplit = computed(() => task.value?.actions.includes('CANCEL')
  && !['DRAFT', 'PENDING_CONFIRMATION', 'SUBMITTED'].includes(task.value.status))
const actorName = (id: string) => props.actor === id ? '我' : names.value.person(id)
const loading = ref(true)
const busy = ref(false)
const delegating = ref(false)
const aiRunning = ref(false)
const aiAttention = ref(false)
const failure = ref('')
const receipt = ref<{ version: number; message: string }>()
const latest = ref<TaskDetail>()
const receiptSummary = computed(() => task.value && !latest.value && !failure.value
  ? reception(task.value, history.value, props.actor) : undefined)
const visibleNote = computed(() => task.value && currentNote(task.value, history.value, receiptSummary.value))
const cue = computed(() => task.value && !receiptSummary.value && !guidance.value && !readiness.value
  ? actionCue(task.value, props.actor, actions.value[0]) : '')
const action = ref('')
const form = ref(newAction(0))
const controls = computed(() => detailActions(actions.value))
const handoff = computed(() => task.value && handoffAction(action.value,task.value))
const sharedHandoff = computed(() => {
  const item = history.value.find(h => ['APPROVE_TRANSFER','ASSIGN','HANDOVER'].includes(h.action))
  return item?.note?.trim() ? item : undefined
})
const proposed = ref('')
const candidates = computed(() => {
  const t = task.value
  return !t || action.value !== 'REQUEST_TRANSFER' ? [] : memberOptions(inScope(props.directory,t.unitId,t.projectId)
    .filter(m => m.username !== t.owner && m.username !== t.reviewer))
})
const transferSummary = computed(() => proposedTransfer(form.value.note, proposed.value, candidates.value))
const log = ref<HTMLDetailsElement>()
const inspecting = ref<number>()
const fromReception = ref(false)
function backToSummary() {
  const selector = fromReception.value
    ? '[data-reception-version="' + inspecting.value + '"]'
    : 'textarea[aria-label="交接摘要"],.confirmed-handoff summary'
  const target = content.value?.querySelector<HTMLElement>(selector)
    ?? content.value?.querySelector<HTMLElement>('.task-title')
  target?.focus({preventScroll:true})
  target?.scrollIntoView({block:'center'})
  inspecting.value = undefined
}
async function inspect(version:number,fromBrief=false) {
  const idx = history.value.findIndex(h => h.version === version)
  if (idx < 0) return
  if (log.value) log.value.open = true
  fromReception.value = fromBrief
  inspecting.value = version
  activityLimit.value = Math.max(activityLimit.value,idx + 1)
  await nextTick()
  const row = content.value?.querySelector<HTMLElement>('[data-history-version="' + version + '"]')
  row?.focus({preventScroll:true})
  row?.scrollIntoView({block:'center'})
}
const editedProgress = ref(false)
const aidSource = ref('')
function prepareAid(draft: AidDraft) {
  if (!task.value || action.value || busy.value || latest.value || failure.value) return
  const fields = aidFields(draft, task.value, props.actor, !!block.value)
  if (!fields || !actions.value.includes(draft.action)) return
  begin(draft.action)
  aidSource.value = draft.action
  editedProgress.value = draft.action === 'PROGRESS'
  form.value = fields
}
function insertPassages(text:string) {
  if (busy.value || latest.value || !actions.value.includes(action.value)) return
  if (action.value==='PROGRESS') editedProgress.value=true
  form.value.note=text
}
const report = computed(() => {
  const parts = progressLine(form.value.note, form.value.nextStep)
  if (aidSource.value !== 'PROGRESS') return parts
  // Keep an AI suggestion as verbatim text. Only the signer sets progress and next steps.
  return { ...parts, note: form.value.note, nextStep: form.value.nextStep, separate: false }
})
const discrepancy = computed(() => action.value === 'PROGRESS'
  ? inconsistentProgress(report.value.note, form.value.progress) : undefined)
const lowering = computed(() => action.value === 'PROGRESS' && Number.isInteger(form.value.progress)
  && form.value.progress >= 0 && form.value.progress < (task.value?.progress ?? 0))
watch(lowering, active => {
  if (!active && action.value === 'PROGRESS') form.value.reason = ''
})
const progressBlocked = computed(() => discrepancy.value != null
  || (lowering.value && (props.actor !== task.value?.owner || !form.value.reason.trim())))
const rechecked = ref(false)
const editor = ref<HTMLElement>()
const content = ref<HTMLElement>()
const personalEvidence = ref(false)
const output = ref<OutputChoice>()
// Draft only a factual statement about the attachment. The picker never uploads
// content before confirmation or derives a completion percentage from a filename.
let attachmentNote = ''
const recover = computed(() => task.value && latest.value && !failure.value &&
  reviewedText(action.value, task.value, latest.value.task, form.value, attachmentNote))
watch(output, choice => {
  if (form.value.note && form.value.note !== attachmentNote) return
  attachmentNote = choice ? (action.value === 'SUBMIT'
    ? '提交第 ' + choice.version + ' 版成果，请按验收标准核对。'
    : '本次进展附第 ' + choice.version + ' 版成果。') : ''
  form.value.note = attachmentNote
})
function togglePersonal() {
  output.value = undefined
  personalEvidence.value = !personalEvidence.value
}
watch(() => props.personalProjectId, () => {
  personalEvidence.value = false
  output.value = undefined
})
const comment = ref('')
const activityLimit = ref(20)
const dateChange = computed(() => ['APPROVE_EXTENSION', 'DENY_EXTENSION'].includes(action.value))
const showNote = computed(() => ['PROGRESS', 'SUBMIT', 'ACCEPT', 'APPROVE_EXTENSION', 'GUIDANCE', 'REMIND'].includes(action.value))
const showEvidence = computed(() => ['SUBMIT', 'ACCEPT', 'RETURN'].includes(action.value))
const label = (id: string) => id === 'CONFIRM' ? '编辑草稿' : id === 'ASSIGN' && task.value?.owner ? '改派负责人' : actionLabels[id] || id
function actionTitle(key: string) {
  if (key === 'BLOCK') return '求助'
  return key === 'REQUEST_TRANSFER' ? '@同事 · 申请转派' : label(key)
}
function unavailable(key: string) {
  return busy.value || !!failure.value || (!!readiness.value && ['ACCEPT','SUBMIT'].includes(key))
}
const negative = ['DENY_TRANSFER', 'DENY_EXTENSION', 'RETURN', 'CANCEL', 'REJECT']
let context = 0
onBeforeUnmount(() => { context++; epoch++ })
const reviewers = computed(() => {
  const t = task.value
  if (!t) return []
  const contributors = new Set(history.value
    .filter(h => ['CLAIM','PROGRESS','SUBMIT'].includes(h.action)).map(h => h.actor))
  return memberOptions(reviewersInScope(props.directory, t.unitId, t.projectId)
    .filter(m => m.username !== t.owner && !contributors.has(m.username)))
})
const collaborators = computed(() => {
  const t = task.value
  if (!t) return []
  return memberOptions(inScope(props.directory, t.unitId, t.projectId)
    .filter(m => m.username !== t.owner && m.username !== form.value.reviewer))
})
function accountLabel(id: string) {
  const name = names.value.person(id)
  return name === id ? name : name + '（' + id + '）'
}
let epoch = 0
const path = () => '/tasks/' + encodeURIComponent(props.taskId)

watch([() => props.taskId, () => props.tenant, () => props.actor], () => {
  context++
  prepared = false
  intentNotice.value = ''
  delegating.value = false
  aiAttention.value = aiRunning.value = false
  busy.value = false
  failure.value = ''
  detail.value = latest.value = undefined
  stopEditing()
  activityLimit.value = 20
  if (log.value) log.value.open = false
  if (content.value?.parentElement) content.value.parentElement.scrollTop = 0
  void load()
}, { immediate: true })
watch(() => props.revision, () => { if (!busy.value) void load() })
watch(report, value => {
  if (action.value !== 'PROGRESS' || editedProgress.value) return
  form.value.progress = value.percent ?? task.value?.progress ?? 0
})

async function load() {
  const marker = ++epoch
  loading.value = !detail.value
  try {
    const result = await get<TaskDetail>(props.tenant, path())
    if (marker !== epoch) return
    failure.value = ''
    if (!action.value) {
      detail.value = result
      const intent = props.intent
      // Shortcuts may open an editor. Never submit an action on navigation.
      if (!prepared && intent && intent.id === result.task.id) {
        prepared = true
        if (intent.version !== result.task.version || !actions.value.includes(intent.action)) {
          intentNotice.value = '任务或权限刚刚变化，请核对最新进展后选择操作。'
        } else if (['BLOCK','ASSIGN','REMIND','GUIDANCE','PROGRESS'].includes(intent.action)) {
          begin(intent.action, 'dependency' in intent && !!intent.dependency)
        }
      }
    }
    else if (result.task.version !== task.value?.version || !result.task.actions.includes(action.value)) latest.value = result
    else if (detail.value) {
      // A dependency or child can change without incrementing the parent's version.
      detail.value.dependencies = result.dependencies
      detail.value.children = result.children
      detail.value.task.risks = result.task.risks
    }
  } catch (e) {
    if (marker !== epoch) return
    failure.value = message(e)
    if ([401, 403, 404].includes((e as {status?: number}).status || 0)) {
      detail.value = latest.value = undefined
      stopEditing()
    }
  } finally { if (marker === epoch) loading.value = false }
}

// Do not persist task text or attachment grants in browser storage. Switching action
// tabs retains their distinct fields in memory until an explicit discard or success.
async function leaveEditor(close: boolean) {
  if (busy.value || deciding) return
  const active = context
  const changed = (key: string, fields: ReturnType<typeof newAction>) =>
    originals.has(key) && originals.get(key) !== JSON.stringify(fields)
  const dirty = action.value && (proposed.value || output.value || changed(action.value, form.value)
    || [...drafts].some(([key, draft]) => key !== action.value && changed(key, draft.fields)))
  if (dirty) {
    deciding = true
    const discard = await ElMessageBox.confirm('本次填写的进展、求助或其他操作还未提交，退出会清空这些内容。', '还有未提交的内容', {
      confirmButtonText: '继续编辑', cancelButtonText: '放弃草稿', distinguishCancelAndClose: true,
      closeOnClickModal: false,
    }).then(() => false, reason => reason === 'cancel').finally(() => { deciding = false })
    if (!discard || active !== context || busy.value) return
  }
  if (close) emit('close')
  else stopEditing()
}

function stopEditing() {
  originals.clear()
  inspecting.value = undefined
  action.value = comment.value = proposed.value = aidSource.value = ''
  receipt.value = undefined
  drafts.clear()
  editedProgress.value = personalEvidence.value = rechecked.value = false
  output.value = undefined
  attachmentNote = ''
  form.value = newAction(0)
  if (latest.value) detail.value = latest.value
  latest.value = undefined
}

function followNote() {
  if (report.value.percent == null || busy.value || latest.value) return
  form.value.progress = report.value.percent
  editedProgress.value = false
}

function reviewWithText() {
  const draft = recover.value
  if (!draft || busy.value) return
  const id = action.value
  stopEditing()
  action.value = id
  originals.set(id, JSON.stringify(newAction(draft.progress)))
  // Start from the latest shared percentage even if an older note contains one.
  editedProgress.value = rechecked.value = true
  form.value = draft
  content.value?.scrollIntoView({ block: 'start' })
}

function extraAction(id: string) {
  if (busy.value || failure.value || latest.value || !task.value || action.value) return
  if (id === 'SPLIT' && maySplit.value) emit('create', task.value)
  else if (controls.value.more.includes(id)) begin(id)
}

function begin(id: string, dependency=false) {
  if (!task.value || busy.value || failure.value || latest.value || !actions.value.includes(id) || action.value === id) return
  if (action.value) {
    if (![action.value, id].every(name => editorActions.value.includes(name))) return
    drafts.set(action.value, saveDraft(form.value, personalEvidence.value, attachmentNote))
  }
  const draft = openDraft(id, task.value.progress, drafts, history.value, props.actor)
  action.value = id
  inspecting.value = undefined
  rechecked.value = false
  attachmentNote = ''
  personalEvidence.value = draft.personalEvidence && !!props.personalProjectId
  output.value = undefined
  comment.value = ''
  form.value = draft.fields
  if (handoffAction(id,task.value)) form.value.note = handoffDraft(id,task.value,history.value)
  if (id === 'HANDOVER') {
    form.value.reviewer = reviewers.value.some(m => m.value === task.value?.reviewer) ? task.value.reviewer : ''
    form.value.collaborators = task.value.collaborators.filter(id => collaborators.value.some(m => m.value === id))
  }
  if (id === 'REMIND') form.value.note = dependency
    ? '请核对本项交付时间能否满足后续安排，反馈预计可验收时间、当前卡点和需要协调的资源。'
    : reminderText(task.value)
  if (!originals.has(id)) originals.set(id, JSON.stringify(form.value))
  intentNotice.value = ''
  if (['CLAIM', 'RESUME'].includes(id)) void execute()
  else void nextTick(() => {
    if (action.value !== id || !editor.value) return
    const field = editor.value.querySelector<HTMLElement>('textarea, input:not([type="hidden"])')
    field?.focus({ preventScroll: true })
    editor.value.scrollIntoView({ block: 'nearest' })
  })
}

async function execute() {
  if (busy.value || !task.value || latest.value || failure.value || progressBlocked.value || !actions.value.includes(action.value)) return
  const id = action.value
  if (['SUBMIT', 'ACCEPT'].includes(id) && readiness.value) return
  const active = context
  busy.value = true
  comment.value = ''
  ++epoch
  try {
    if (personalEvidence.value && (!output.value?.consent || output.value.projectId !== props.personalProjectId)) {
      throw new Error('请先选择个人成果并确认共享此版本')
    }
    if (id === 'REQUEST_TRANSFER' && transferSummary.value.error) throw new Error(transferSummary.value.error)
    const values = id === 'REQUEST_TRANSFER' ? { ...form.value, note: transferSummary.value.note }
      : id === 'PROGRESS' && report.value.separate
      ? { ...form.value, note: report.value.note, nextStep: report.value.nextStep } : form.value
    const body = actionBody(id, task.value, values, personalEvidence.value ? output.value : undefined)
    if (id==='SUBMIT' && personalEvidence.value && body.output && fileGrant.value)
      Object.assign(body.output,fileGrant.value.selection())
    if (id === 'HANDOVER') {
      const next = form.value
      const prior = task.value
      const changes = [
        '验收人　' + accountLabel(prior.reviewer) + ' → ' + accountLabel(next.reviewer),
        '协作人　' + (prior.collaborators.map(accountLabel).join('、') || '无') + ' → ' + (next.collaborators.map(accountLabel).join('、') || '无'),
      ]
      const ok = await ElMessageBox.confirm(changes.join('。') + '。请核对交接后的任务访问范围。', '核对交接安排', {
        confirmButtonText: '确认交接', cancelButtonText: '继续修改', closeOnClickModal: false,
      }).then(() => true, () => false)
      if (!ok || context !== active) return
    }
    const result = await write<TaskDetail>(props.tenant, path() + '/actions', body)
    if (context !== active) return
    detail.value = result
    stopEditing()
    receipt.value = {
      version: result.task.version,
      message: id === 'GUIDANCE' ? '协调意见已写入负责人工作台，尚未确认已读' : id === 'REMIND' ? '催办已写入负责人工作台，尚未确认已读'
        : id === 'CLAIM' ? '已认领，进展会同步到团队工作台。'
        : id === 'PROGRESS' ? '进度已同步到团队工作台。'
        : (statusLabels[result.task.status] || '任务已更新') + ' · 已保存到团队工作台',
    }
    emit('saved', result.task.id)
  } catch (e) {
    if (context !== active) return
    comment.value = message(e)
    if ([401, 403, 404, 409].includes((e as {status?: number}).status || 0)) await load()
  } finally { if (context === active) busy.value = false }
}

function confirmed(id: string) {
  stopEditing()
  emit('saved', id)
  void load()
}

function historyLabel(entry: Activity) {
  if (entry.action === 'APPROVE_TRANSFER') return '同意转派给 ' + names.value.person(entry.owner)
  if (entry.action === 'SAVE_DRAFT') return '修改草稿'
  if (entry.action === 'ASSIGN') return '指派给 ' + names.value.person(entry.owner)
  return actionLabels[entry.action] || statusLabels[entry.toStatus] || entry.action
}
</script>

<template>
  <el-drawer :model-value="true" append-to-body class="tf-drawer" title="任务详情" size="min(580px, 100vw)"
    :close-on-click-modal="!action && !delegating" :close-on-press-escape="!busy && !delegating" :show-close="!busy" :before-close="() => leaveEditor(true)">
    <div ref="content" class="ux-surface tf-form tf-stack">
      <p v-if="loading" class="tf-meta" role="status">正在读取任务…</p>
      <div v-if="failure" class="tf-row tf-error" role="alert">{{ failure }}
        <button class="tf-link" @click="load"><RefreshCw :size="14" />重试</button>
      </div>
      <template v-if="task">
        <div class="tf-row tf-between">
          <span class="tf-meta">{{ unitPath(directory, task.unitId) }}<template v-if="task.projectId"> · {{ names.project(task.projectId) }}</template></span>
          <slot v-if="!action && !busy && !loading && !failure && !latest && !comment" name="next-item" />
        </div>
        <h2 class="task-title" tabindex="-1">{{ task.title }}</h2>
        <div class="tf-row">
          <span class="tf-chip" :class="{done: task.status === 'ACCEPTED'}">{{ statusLabels[task.status] || task.status }}</span>
          <span class="tf-chip">{{ task.priority }}</span>
          <span v-for="risk in task.risks" :key="risk" class="tf-chip warn">{{ riskLabels[risk] || risk }}</span>
          <span v-if="task.plannedStartAt" class="tf-meta">计划开始 {{ dateTime(task.plannedStartAt) }}</span>
          <span class="tf-meta tf-row"><CalendarClock :size="14" />{{ task.dueAt ? dateTime(task.dueAt) + ' 截止' : '尚无期限' }}</span>
        </div>
        <dl class="tf-grid task-people">
          <div><dt>负责人</dt><dd>{{ actorName(task.owner) }}<span v-if="task.owner && task.owner !== actor && actorName(task.owner) !== task.owner" class="tf-meta"> · {{ task.owner }}</span></dd></div>
          <div><dt>验收人</dt><dd>{{ actorName(task.reviewer) }}<span v-if="task.reviewer && task.reviewer !== actor && actorName(task.reviewer) !== task.reviewer" class="tf-meta"> · {{ task.reviewer }}</span></dd></div>
          <div v-if="task.collaborators.length" class="wide"><dt>协作人</dt><dd>{{ task.collaborators.map(accountLabel).join('、') }}</dd></div>
        </dl>
        <section v-if="receiptSummary" class="tf-card reception" :aria-label="receiptSummary.title">
          <h3 class="ux-section-title">{{ receiptSummary.title }}</h3>
          <p>{{ receiptSummary.next }}</p>
          <div v-for="fact in receiptSummary.facts" :key="fact.version">
            <button class="tf-link" type="button" :data-reception-version="fact.version"
              @click="inspect(fact.version,true)">{{ fact.label }} · {{ actorName(fact.actor) }} · v{{ fact.version }}</button>
            <p v-if="fact.reason" class="tf-pre">{{ fact.reason }}</p>
          </div>
          <div v-if="receiptSummary.sources.length" class="tf-row">
            <button v-for="item in receiptSummary.sources" :key="item.version" class="tf-link" type="button"
              :data-reception-version="item.version" @click="inspect(item.version,true)">{{ item.label }} · v{{ item.version }}</button>
          </div>
        </section>
        <template v-if="task.description && task.description !== task.title && task.description !== source?.text">
          <details v-if="task.description.length > 240 || task.description.split('\n').length > 5">
            <summary>任务说明 · {{ task.description.length }} 字</summary>
            <p class="tf-pre">{{ task.description }}</p>
          </details>
          <p v-else class="tf-pre">{{ task.description }}</p>
        </template>
        <p v-if="task.criteria && !pending" class="tf-hint tf-pre"><strong>验收标准</strong>　{{ task.criteria }}</p>
        <details v-if="sharedHandoff && !action" :key="sharedHandoff.version" :open="task.status === 'PENDING_CLAIM'"
          class="tf-card handoff confirmed-handoff" aria-label="最近交接摘要">
          <summary>交接摘要 · {{ actorName(sharedHandoff.actor) }} · v{{ sharedHandoff.version }}</summary>
          <p class="tf-pre">{{ sharedHandoff.note }}</p>
          <div class="tf-row">
            <button v-for="v in handoffRefs(sharedHandoff.note,history)" :key="v" class="tf-link" type="button"
              @click="inspect(v)">核对 v{{ v }}</button>
          </div>
          <p class="ux-caption">交接时的记录，当前进展以最新活动为准。</p>
        </details>
        <div class="tf-stack task-progress">
          <div class="tf-between tf-row">
            <div class="tf-row">
              <span class="tf-meta">人工进度</span>
              <button v-if="connectorError" class="tf-link" @click="retryConnectors">重新读取任务服务</button>
              <ConnectorAction v-if="connectors?.wetask && !action && task.projectId && task.owner && !['DRAFT', 'PENDING_CONFIRMATION'].includes(task.status)"
                :key="task.id" destination="wetask" :tenant="tenant" :id="task.id" :version="task.version" :automatic="automatic"
                :task="{ title: task.title, owner: accountLabel(task.owner), project: names.project(task.projectId) }"
                :revision="revision" @refresh="load" />
            </div>
            <strong>{{ task.progress }}%</strong>
          </div>
          <progress :value="task.progress" max="100" aria-label="人工进度" />
          <p v-if="transfer" class="tf-alert tf-pre">转派申请待审批 · {{ transfer.reason }}</p>
          <details v-if="transfer && transfer.note && !action" class="handoff">
            <summary>申请人交接摘要 · v{{ transfer.version }}</summary>
            <p class="tf-pre">{{ transfer.note }}</p>
          </details>
          <p v-if="task.delegatedReview" class="tf-hint">受 {{ accountLabel(task.reviewer) }} 委托，可代理验收或退回。操作将记录你的身份。</p>
          <p v-if="task.risks.includes('TEAM_INACTIVE')" class="tf-alert">
            {{ actions.includes('HANDOVER') ? '请通过「交接验收与协作」更换已停用的验收人或移除无效协作人。' : '验收人或协作人已停用，需要管理者调整分工。' }}
          </p>
          <p v-if="task.risks.includes('OWNER_INACTIVE')" class="tf-alert">负责人已停用。{{actions.includes('ASSIGN') ? '请改派负责人。' : '等待管理者改派。'}}已有进度和记录会保留。</p>
          <p v-if="task.requestedDueAt" class="tf-alert">申请延期至 {{ dateTime(task.requestedDueAt) }}</p>
          <section v-if="pending" class="tf-card tf-stack delivery" aria-label="本次交付">
            <h3 class="ux-section-title">验收标准</h3>
            <p class="tf-pre">{{ task.criteria }}</p>
            <div class="tf-row tf-between tf-section">
              <h3 class="ux-section-title">提交说明</h3>
              <span class="ux-caption">{{ actorName(pending.actor) }} · {{ dateTime(pending.createdAt) }}</span>
            </div>
            <p class="tf-pre">{{ pending.note }}</p>
            <p v-if="pending.attachments && pending.attachments.length > 1">本次共提交 {{ pending.attachments.length }} 份附件，请逐份核对后验收。</p>
            <a v-for="link in evidenceFiles(tenant, task.id, pending)" :key="link.href" class="tf-link snapshot" :aria-label="'下载交付物 ' + link.file.name"
              :download="link.file.name" :href="link.href">
              <Download :size="15" />下载交付物 · {{ attachmentLabel(link.file) }}
            </a>
            <a v-if="evidenceLink(pending.evidenceUrl)" class="tf-link" target="_blank" rel="noopener noreferrer"
              :href="evidenceLink(pending.evidenceUrl)">查看本次交付物<ArrowUpRight :size="14" /></a>
            <p v-else-if="pending.noEvidenceReason" class="tf-meta">无需交付物 · {{ pending.noEvidenceReason }}</p>
          </section>
          <p v-else-if="visibleNote && visibleNote !== sharedHandoff?.note" class="tf-pre">{{ visibleNote }}</p>
          <p v-if="progress?.nextStep" class="tf-meta tf-pre"><strong>下一步</strong>　{{ progress.nextStep }}</p>
          <p v-if="progress?.eta" class="tf-meta">预计完成 · {{ dateTime(progress.eta) }}</p>
          <div v-if="guidance" class="tf-hint">
            <strong>{{ actorName(guidance.actor) }}的协调意见</strong>
            <p class="tf-pre">{{ guidance.note }}</p>
            <small>{{ task.owner === actor ? '问题解决后，请点「解除阻塞」并更新进展。' : '等待负责人确认恢复执行' }}</small>
          </div>
        </div>
        <p v-if="!action && receipt?.version === task.version" class="tf-row task-receipt" role="status">
          <CircleCheck :size="16" />{{ receipt.message }}
        </p>
        <div v-if="waitingReminder && !action" class="tf-hint">
          <strong>{{actorName(waitingReminder.actor)}} 请你反馈进展 · {{dateTime(waitingReminder.createdAt)}}</strong>
          <p class="tf-pre">{{waitingReminder.note || '请更新任务进展。'}}</p>
        </div>
        <p v-if="intentNotice" class="tf-alert" role="status">{{intentNotice}}</p>
        <p v-if="!action && readiness" class="tf-alert">{{ readiness }}</p>
        <p v-else-if="!action && !aiRunning && cue" class="tf-meta">{{ cue }}</p>
        <div v-if="!action && actions.length" class="tf-row task-actions" role="group" aria-label="处理任务">
          <button v-for="(name, i) in controls.direct" :key="name" class="tf-btn" type="button"
            :class="{ primary: !aiRunning && !aiAttention && !i && !negative.includes(name) && !unavailable(name) }"
            :disabled="unavailable(name)" :title="name === 'BLOCK' ? '上报阻塞，请求协助' : undefined"
            @click="begin(name)">{{ actionTitle(name) }}</button>
          <el-dropdown v-if="controls.more.length || maySplit" trigger="click" @command="extraAction">
            <button class="tf-btn" title="更多操作" aria-label="更多操作"><MoreHorizontal :size="17" /></button>
            <template #dropdown>
              <el-dropdown-menu>
                <el-dropdown-item v-if="maySplit" command="SPLIT" :disabled="busy || !!failure">
                  <GitBranch :size="15" />拆分子任务
                </el-dropdown-item>
                <el-dropdown-item v-for="name in controls.more" :key="name" :command="name" :disabled="unavailable(name)" :divided="name === 'CANCEL'">
                  {{ label(name) }}
                </el-dropdown-item>
              </el-dropdown-menu>
            </template>
          </el-dropdown>
        </div>
        <div v-if="!action" class="tf-row collaborators" role="group" aria-label="协作与分工">
          <button v-for="name in controls.people" :key="name" class="tf-link" type="button" :disabled="unavailable(name)"
            :title="name === 'HANDOVER' ? '选择协作人，核对后才会变更权限' : '建议接手人，提交后由管理者决定'"
            @click="begin(name)">{{ actionTitle(name) }}</button>
          <TaskDelegation v-if="task.owner === actor && !['DRAFT','PENDING_CONFIRMATION'].includes(task.status)"
            :key="JSON.stringify([actor, tenant, task.id])" :actor="actor" :tenant="tenant" :task="task" :history="history"
            :revision="revision" :project-id="personalProjectId" :disabled="busy || !!failure" :delivery-block="block"
            @dialog="delegating = $event" @running="aiRunning = $event" @attention="aiAttention = $event" @changed="emit('delegationChanged')" @refresh="load"/>
          <template v-if="!aiRunning && canAssist(task, actor)">
            <button v-if="personalProjectId !== undefined" class="tf-link" @click="emit('assist', task)">
              <Sparkles :size="15" />交给个人 Agent
            </button>
            <a v-else class="tf-link" :href="personalTaskPath(tenant, task.id)">在个人工作台处理</a>
          </template>
          <template v-if="!['DRAFT','PENDING_CONFIRMATION'].includes(task.status)
            && (task.owner === actor || directory.managedProjects.includes(task.projectId)
            || directory.managedUnits.includes(task.unitId) || ['ADMIN','LEADER'].includes(directory.tenant.role))">
            <button v-if="task.status !== 'CANCELLED'" class="tf-link" @click="emit('decide', task.id)">{{ task.status === 'ACCEPTED' ? '关联决策' : '发起或查看决策' }}</button>
            <button class="tf-link" v-if="task.status === 'ACCEPTED' && task.projectId
              && (task.owner === actor || directory.managedProjects.includes(task.projectId))" @click="emit('capture', task.id)">整理为项目方法</button>
          </template>
        </div>
        <ExecutionAid v-if="!['DRAFT','PENDING_CONFIRMATION','CANCELLED'].includes(task.status) && (task.owner === actor || task.reviewer === actor)"
          v-show="!action" :key="JSON.stringify([actor, tenant, task.id, task.unitId, task.projectId, task.owner, task.reviewer])"
          :tenant="tenant" :task="task" :actor="actor" :revision="revision" :blocked="!!block"
          :disabled="!!action || busy || !!failure || !!latest" @prepare="prepareAid"/>
        <template v-if="!action && !['DRAFT','PENDING_CONFIRMATION','CANCELLED'].includes(task.status)">
          <ImpactSample v-if="task.status === 'ACCEPTED' && task.owner === actor" :key="tenant + '/' + task.id" :tenant="tenant" :task-id="task.id"/>
          <TaskGuide v-if="!failure && task.status !== 'ACCEPTED' && task.projectId &&
            directory.projects.some(p=>p.id===task?.projectId && p.status==='ACTIVE')" :actor="actor"
            :tenant="tenant" :task="task" :revision="revision"/>
          <StagePanel :task="task" :directory="directory" :actor="actor" :revision="revision" @changed="emit('saved', task.id)"/>
        </template>
        <TaskComposer v-if="action === 'CONFIRM'" :actor="actor" :draft="task" :directory="directory" :tenant="tenant"
          @close="stopEditing" @saved="confirmed" />
        <div v-else-if="action" ref="editor" class="tf-card tf-stack task-editor">
          <div class="tf-row tf-between">
            <div v-if="editorActions.length > 1 && editorActions.includes(action)"
              class="tf-row task-actions" role="group" aria-label="切换操作草稿">
              <button v-for="name in editorActions" :key="name" class="tf-btn" :aria-pressed="action === name"
                :disabled="busy || !!latest" @click="begin(name)">{{ name === 'BLOCK' ? '求助' : label(name) }}</button>
            </div>
            <h3 v-else class="ux-section-title">{{ label(action) }}</h3>
            <button class="tf-link" :disabled="busy" @click="leaveEditor(false)">返回</button>
          </div>
          <div v-if="latest" class="tf-alert" role="alert">
            <p>编辑期间任务有更新，请先核对最新进展。</p>
            <p>v{{ task.version }} → v{{ latest.task.version }} · {{ statusLabels[latest.task.status] }} · {{ latest.task.progress }}%</p>
            <p v-if="latest.task.lastNote" class="tf-pre">当前记录　{{ latest.task.lastNote }}</p>
            <div class="tf-row">
              <button v-if="recover" class="tf-link" :disabled="busy" @click="reviewWithText">保留文字并核对新版</button>
              <button class="tf-link" :disabled="busy" @click="leaveEditor(false)">查看最新版本</button>
            </div>
          </div>
          <p v-if="aidSource === action || (aidSource === 'PROGRESS' && ['SUBMIT', 'BLOCK'].includes(action))" class="tf-hint" role="status">
            已带入 AI 初稿，尚未同步。请核实内容和进度，确认后任务参与人可见。
          </p>
          <p v-if="rechecked" class="tf-hint" role="status">已切到最新版本，仅保留本次操作的文字。请核对进度，需要时重新添加成果。</p>
          <p v-if="action === 'REQUEST_TRANSFER'" class="tf-hint">只需说明工作原因，请勿填写私人信息。管理者同意并改派前仍由你负责，可以继续更新或撤回。提交验收会结束申请。</p>
          <p v-if="action === 'APPROVE_TRANSFER'" class="tf-hint">新负责人将收到待认领任务，并可查看本任务的历史与交付物。原负责人的参与权限将移除。</p>
          <p v-if="action === 'WITHDRAW_TRANSFER'" class="tf-hint">撤回后仍由你负责，已有进展将保留。</p>
          <AssigneeField v-if="action === 'ASSIGN' || action === 'APPROVE_TRANSFER'" v-model="form.owner" :tenant="tenant" :directory="directory"
            :unit-id="task.unitId" :project-id="task.projectId" :query="task.title"
            :excluded="task.status === 'REJECTED_CLAIM' ? [task.reviewer] : [task.owner, task.reviewer]" />
          <p v-if="action === 'ASSIGN' && !task.owner && automatic !== false" class="tf-hint">
            {{ automatic ? '' : '若项目已启用 WeTask 自动派单，' }}指派负责人后将在 WeTask 自动建单。
          </p>
          <template v-if="action === 'HANDOVER'">
            <p class="tf-hint">交接后保留负责人和任务进展。请核对完整协作名单，停用或已离开当前范围的成员已取消勾选。</p>
            <div class="tf-field"><span>交接后的验收人</span>
              <el-select-v2 v-model="form.reviewer" :options="reviewers" filterable aria-label="交接后的验收人" placeholder="请选择验收人"
                no-data-text="没有可选验收人" no-match-text="未找到成员" :disabled="busy"
                @change="form.collaborators = form.collaborators.filter(id => id !== form.reviewer)" />
            </div>
            <div class="tf-field"><span>保留或添加协作人</span>
              <el-select-v2 v-model="form.collaborators" :options="collaborators" multiple filterable clearable
                :multiple-limit="30" :disabled="busy" no-data-text="没有可选成员" no-match-text="未找到成员"
                aria-label="保留或添加协作人" placeholder="不选择将清空协作人" />
            </div>
          </template>
          <p v-if="dateChange" class="tf-hint">原期限 {{ dateTime(task.dueAt) }} → 新期限 {{ dateTime(task.requestedDueAt) }}</p>
          <label v-if="action === 'EXTEND'" class="tf-field"><span>申请延期至</span>
            <input v-model="form.dueAt" type="datetime-local" :title="timeZone" />
          </label>
          <label v-if="needsReason(action, task.owner)" class="tf-field"><span>{{ action === 'BLOCK' ? '遇到什么困难，需要谁协助？' : '原因' }}</span>
            <textarea v-model="form.reason" rows="2" maxlength="2000" />
          </label>
          <section v-if="handoff" class="tf-stack" aria-label="准备交接">
            <div v-if="action === 'REQUEST_TRANSFER' && (candidates.length || proposed)" class="tf-field">
              <span>建议接手人（可选）</span>
              <el-select-v2 v-model="proposed" :options="candidates" filterable clearable :disabled="busy || !!latest"
                aria-label="建议接手人" placeholder="选择后随摘要提交" />
              <p v-if="transferSummary.error" class="tf-error" role="alert">{{ transferSummary.error }}</p>
              <p v-else-if="proposed" class="tf-meta" role="status">摘要末尾将附上「{{ transferSummary.note.split('\n').at(-1) }}」，清空选择即可取消。</p>
            </div>
            <label class="tf-field"><span>交接摘要（可修改或清空）</span>
              <textarea v-model="form.note" aria-label="交接摘要" rows="6" maxlength="2000" :disabled="busy || !!latest"
                placeholder="交代已确认的结论、尚待解决的问题和下一步" />
            </label>
            <p class="ux-caption">提交后本任务可见者都能阅读，新增成员也可查看历史记录。清空摘要仍保留原活动。私人对话和未提交附件不会随交接转移。</p>
            <p v-if="action==='REQUEST_TRANSFER'" class="tf-meta">建议接手人不会因此获得访问权限，须由管理者确认转派。</p>
            <p v-if="(action==='ASSIGN' || action==='APPROVE_TRANSFER') && form.owner" class="tf-meta">接手人 {{accountLabel(form.owner)}} 可在认领前查看任务与交接内容。</p>
            <p class="tf-meta">{{transferSummary.note.length}} / 2000 字 · 请核对已做事项、结论、阻塞和下一步，省略号表示截断。</p>
            <div v-if="form.note" class="tf-row">
              <button v-for="v in handoffRefs(form.note,history)" :key="v" class="tf-link" type="button"
                @click="inspect(v)">核对 v{{ v }}</button>
            </div>
          </section>
          <div v-if="action === 'REMIND'" class="tf-hint">
            <p>催办写入 {{accountLabel(task.owner)}} 的工作台，并保留在活动记录。负责人更新前，10 分钟内不重复发送相同内容。</p>
            <p v-if="lastReminder">上次催办 · {{dateTime(lastReminder.createdAt)}} · {{actorName(lastReminder.actor)}}</p>
          </div>
          <p v-if="action === 'BLOCK'" class="tf-hint">确认后任务将标为阻塞，并通知相关管理者和任务参与人。请写明影响、需要的支持和最晚协调时间。</p>
          <label v-if="showNote" class="tf-field">
            <span>{{ action === 'PROGRESS' ? '进展说明' : action === 'SUBMIT' ? '提交说明' : action === 'GUIDANCE' ? '协调意见' : action === 'REMIND' ? '催办说明' : '处理意见（可选）' }}</span>
            <textarea v-model="form.note" :placeholder="action === 'PROGRESS' ? '例如，已完成 65%，下一步：核对余额' : action === 'GUIDANCE' ? '写明决定、可用资源或下一步安排。负责人会收到通知。' : ''"
              rows="3" maxlength="2000" />
          </label>
          <HandoffPassages v-if="handoff || action==='GUIDANCE' || action==='PROGRESS'"
            :task="task" :actor="actor" :history="history" :action="action" :disabled="busy || !!latest || !!failure"
            :text="form.note" :limit="2000" @insert="insertPassages"/>
          <PrivateSnippet v-if="action === 'PROGRESS' || action === 'SUBMIT'" :tenant="tenant" :key="task.id + action"
            :chat="connectors?.chat" :project-id="task.projectId" :targets="directory.projects" :disabled="busy || !!latest" :current="form.note" :max="2000" @insert="form.note = $event" />
          <div v-if="action === 'PROGRESS'" class="tf-stack quick-progress">
            <div class="tf-row tf-between">
              <label class="tf-field progress-input"><span>人工进度（%）</span>
                <input v-model.number="form.progress" type="number" inputmode="numeric" min="0" max="100" @input="editedProgress = true" />
              </label>
              <div class="tf-row" role="group" aria-label="快捷设置进度">
                <button v-for="value in [25, 50, 75, 100]" :key="value" class="tf-btn" :aria-pressed="form.progress === value"
                  :disabled="busy || !!latest" @click="editedProgress = true; form.progress = value">{{ value }}%</button>
              </div>
            </div>
            <div v-if="discrepancy != null" class="tf-row tf-alert" role="alert">
              <span>说明中的 {{ discrepancy }}% 与填写的进度不一致。请修改说明或调整进度。</span>
              <button v-if="report.percent === discrepancy" class="tf-link" :disabled="busy || !!latest" @click="followNote">采用说明中的进度</button>
            </div>
            <div v-else-if="editedProgress && report.percent != null && report.percent !== form.progress" class="tf-row tf-alert" role="status">
              <span>说明里是 {{ report.percent }}%，将以手动设置为准。</span>
              <button class="tf-link" :disabled="busy || !!latest" @click="followNote">采用说明中的进度</button>
            </div>
            <p v-if="report.separate" class="tf-hint tf-pre">已从说明中分出下一步 · {{ report.nextStep }}</p>
            <p v-if="form.progress === 100" class="tf-meta">{{ actions.includes('SUBMIT') ? '更新到 100% 仍需提交验收。可直接切换到「提交验收」。' : '更新到 100% 后，仍需负责人提交验收。' }}</p>
            <template v-else-if="lowering">
              <label v-if="task.owner === actor" class="tf-field">
                <span>下调原因（{{ task.progress }}% → {{ form.progress }}%）</span>
                <textarea v-model="form.reason" aria-label="下调原因" rows="2" maxlength="2000" placeholder="例如，去除重复订单后重新计算" />
              </label>
              <p v-else class="tf-alert" role="alert">只有负责人能下调任务进度。可保留现有进度，在说明中反馈差异。</p>
              <button type="button" class="tf-link" :disabled="busy || !!latest" @click="editedProgress = true; form.progress = task.progress">保留当前 {{ task.progress }}%</button>
            </template>
          </div>
          <details v-if="action === 'PROGRESS'" :open="!!(form.eta || form.nextStep || (!personalEvidence && form.evidenceUrl))">
            <summary>{{ personalEvidence ? '补充时间或下一步' : '补充时间、下一步或成果链接' }}</summary>
            <div class="tf-stack">
              <label class="tf-field"><span>预计完成时间（可选）</span><input v-model="form.eta" type="datetime-local" :title="timeZone" /></label>
              <label v-if="!report.separate" class="tf-field"><span>下一步（可选）</span><input v-model="form.nextStep" maxlength="2000" /></label>
              <label v-if="!personalEvidence" class="tf-field"><span>成果链接（可选）</span>
                <input v-model="form.evidenceUrl" type="url" maxlength="1800" placeholder="https://" />
              </label>
            </div>
          </details>
          <div v-if="personalProjectId && ['PROGRESS', 'SUBMIT'].includes(action)" class="tf-stack">
            <button type="button" class="tf-link source-toggle" :disabled="busy" @click="togglePersonal">
              <Paperclip :size="15" />{{ personalEvidence ? '改用成果链接' : '选择个人成果' }}
            </button>
            <PersonalEvidenceField v-if="personalEvidence" v-model="output" :tenant="tenant" :task-id="task.id"
              :project-id="personalProjectId" :resources="personalOutputs || []" :disabled="busy" />
            <WeTaskFilesConsent v-if="action==='SUBMIT' && personalEvidence && output?.consent && connectors?.wetask"
              ref="fileGrant" :key="output.checksum" :tenant="tenant" :task-id="task.id" :revision="task.version" :count="1" :disabled="busy"/>
          </div>
          <label v-if="showEvidence && !personalEvidence" class="tf-field"><span>成果链接{{ action === 'SUBMIT' ? '' : '（可选）' }}</span>
            <input v-model="form.evidenceUrl" type="url" maxlength="1800" placeholder="https://" />
          </label>
          <label v-if="action === 'SUBMIT' && !personalEvidence && !form.evidenceUrl.trim()" class="tf-field">
            <span>无需交付物时请说明原因</span><input v-model="form.noEvidenceReason" maxlength="2000" />
          </label>
          <p v-if="action === 'SUBMIT'" class="tf-meta">提交后，等待 {{ actorName(task.reviewer) }}<span v-if="task.reviewer && task.reviewer !== actor && actorName(task.reviewer) !== task.reviewer" class="tf-meta"> · {{ task.reviewer }}</span> 验收。</p>
          <p v-if="action === 'ACCEPT'" class="tf-hint">确认交付物已满足验收标准后，任务将记为完成。</p>
          <p v-if="action === 'CANCEL'" class="tf-alert">取消后无法继续处理，任务历史会保留。</p>
          <p v-if="readiness && ['SUBMIT', 'ACCEPT'].includes(action)" class="tf-alert" role="status">{{ readiness }}</p>
          <p v-if="comment" class="tf-error" role="alert">{{ comment }}</p>
          <div class="tf-buttons">
            <button class="tf-btn" :class="negative.includes(action) ? 'danger' : 'primary'"
              :disabled="busy || !!latest || !!failure || !!transferSummary.error || progressBlocked || (personalEvidence && !output?.consent) || (!!readiness && ['SUBMIT', 'ACCEPT'].includes(action))" @click="execute">
              {{ busy ? '同步中…' : action === 'HANDOVER' ? '核对交接' : action === 'REMIND' ? '确认催办' : '确认' + label(action) }}
            </button>
          </div>
        </div>
        <div v-if="detail?.parent || detail?.dependencies?.length" class="tf-row tf-meta">
          <button v-if="detail.parent" class="tf-link" :disabled="!!action" @click="emit('open', detail.parent.id)">父任务 · {{ detail.parent.title }}</button>
          <button v-for="dep in detail.dependencies" :key="dep.id" class="tf-link" :disabled="!!action" @click="emit('open', dep.id)">
            前置任务 · {{ dep.title }} · {{ statusLabels[dep.status] }}
          </button>
        </div>
        <details v-if="detail?.children?.length" :open="!!readiness && detail.children.some(child => !['ACCEPTED','CANCELLED'].includes(child.status))">
          <summary>子任务 · {{ detail.children.length }}{{ detail.children.length === 100 ? '（显示前 100 项）' : '' }}</summary>
          <div v-for="child in detail.children" :key="child.id" class="tf-row tf-between">
            <button class="tf-link" :disabled="!!action" @click="emit('open', child.id)">{{ child.title }}</button>
            <span class="tf-meta">{{ statusLabels[child.status] }}</span>
          </div>
        </details>
        <p v-if="task.sourceType && task.sourceType !== 'manual' && !source?.text" class="tf-meta">来源 · {{ showSource(task) }}</p>
        <details v-if="source?.text">
          <summary>会议依据 · {{ source.verifiedSpeaker ? accountLabel(source.verifiedSpeaker) : source.speaker || '发言人未标注' }} {{ source.at }}</summary>
          <blockquote>{{ source.text }}</blockquote>
          <p v-if="task.sourceType === 'welink_auto' && source.verifiedSpeaker && source.authorizingHost" class="tf-meta">
            由已核验的参会人交办，主持人 {{ accountLabel(source.authorizingHost) }} 授权并负责初始验收。原文第 {{ source.speakerLine }} 行 · 授权版本 {{ source.grantVersion }}
          </p>
          <p v-else-if="task.sourceType === 'welink_auto'" class="tf-meta">已根据主持人授权自动派发。此处仅展示相关发言。</p>
          <button v-else class="tf-link" :disabled="!!action" @click="emit('meeting', source.meetingId)"><FileText :size="14" />受邀成员可查看完整记录</button>
        </details>
        <details ref="log" class="tf-section">
          <summary>活动记录 · {{ history.length }} 条　<span class="tf-meta">{{ names.person(task.creator) }} 创建</span></summary>
          <ol class="task-log">
            <li v-for="h in history.slice(0, activityLimit)" :key="h.version" tabindex="-1" :data-history-version="h.version">
              <CircleCheck :size="16" :color="h.action === 'ACCEPT' ? '#13805e' : '#859cb5'" />
              <div>
                <div class="tf-row tf-between">
                  <strong>{{ actorName(h.actor) }} · {{ historyLabel(h) }}{{ h.action === 'PROGRESS' ? ' ' + h.progress + '%' : '' }}</strong>
                  <time class="tf-meta">v{{ h.version }} · {{ dateTime(h.createdAt) }}</time>
                </div>
                <details v-if="h.criteria != null && ['DRAFT','SAVE_DRAFT'].includes(h.action)">
                  <summary>当时的安排</summary>
                  <p class="tf-meta">负责人 {{ names.person(h.owner) }} · 开始 {{ dateTime(h.plannedStartAt) }} · 截止 {{ dateTime(h.dueAt) }}</p>
                  <p class="tf-pre">验收标准 · {{ h.criteria || '待补充' }}</p>
                </details>
                <p v-if="h.action === 'CONFIRM' && h.criteria" class="tf-pre">验收标准 · {{ h.criteria }}</p>
                <button v-if="inspecting === h.version" type="button" class="tf-link" @click="backToSummary">{{ fromReception ? '返回任务要点' : '返回交接摘要' }}</button>
                <p v-if="h.reason" class="tf-pre"><strong v-if="h.action === 'PROGRESS'">调整原因　</strong>{{ h.reason }}</p>
                <p v-if="h.note && h.note !== h.reason" class="tf-pre">{{ h.note }}</p>
                <p v-if="h.nextStep" class="tf-meta">下一步 · {{ h.nextStep }}</p>
                <p v-if="h.eta" class="tf-meta">预计完成 · {{ dateTime(h.eta) }}</p>
                <p v-if="h.action === 'EXTEND'" class="tf-meta">申请延期至 {{ dateTime(h.requestedDueAt) }}</p>
                <a v-for="link in evidenceFiles(tenant, task.id, h)" :key="link.href" class="tf-link snapshot" :aria-label="'下载交付物 ' + link.file.name"
                  :download="link.file.name" :href="link.href">
                  <Download :size="14" />下载交付物 · {{ attachmentLabel(link.file) }}
                </a>
                <a v-if="evidenceLink(h.evidenceUrl)" class="tf-link" :href="evidenceLink(h.evidenceUrl)"
                  target="_blank" rel="noopener noreferrer">查看成果<ArrowUpRight :size="14" /></a>
                <p v-if="h.noEvidenceReason" class="tf-meta">无需交付物 · {{ h.noEvidenceReason }}</p>
              </div>
            </li>
          </ol>
          <button v-if="history.length > activityLimit" class="tf-link" @click="activityLimit += 20">展开更早记录</button>
        </details>
      </template>
    </div>
  </el-drawer>
</template>

<style scoped>
.task-log li:focus { outline: 2px solid #215fc8; outline-offset: 2px; }
.handoff .tf-pre { margin:8px 0; }
.tf-form .reception { display: grid; gap: 8px; grid-template-columns: minmax(0,1fr); background: var(--surface-hover); }
.tf-form .reception .tf-link { max-width: 100%; justify-content: flex-start; text-align: left; }
.tf-form .reception .tf-link:focus-visible, .task-title:focus { outline: 2px solid #215fc8; outline-offset: 2px; }
.tf-form .task-actions .tf-btn { padding-inline: 10px; }
.tf-form :is(.quick-progress, .task-actions) .tf-btn[aria-pressed="true"] { color: var(--el-color-primary); border-color: currentColor; background: var(--surface-hover); }
.tf-form .quick-progress .tf-btn { padding-inline: 10px; }
.tf-form .task-editor { scroll-margin-block: 16px; }
.tf-form .progress-input { display: flex; align-items: center; gap: 8px; }
.tf-form .progress-input input { width: 80px; }
.tf-form .delivery, .tf-form .quick-progress { gap: 8px; }
.tf-form .delivery .tf-section { margin-top: 4px; padding-top: 12px; }
.tf-form .delivery .tf-link { justify-self: start; }
.tf-form .task-receipt { color: #13775e; }
.tf-form :is(.task-actions, .task-editor) button:focus-visible { outline: 2px solid #215fc8; outline-offset: 2px; }
.tf-form .tf-link.snapshot { max-width: 100%; text-align: left; margin-top: 5px; }
.tf-form .source-toggle { justify-self: start; }
.tf-form .collaborators { column-gap: 16px; row-gap: 4px; }
.tf-form .collaborators:empty { display: none; }
.tf-form summary { min-height: 36px; padding-block: 7px; }
.tf-form :is(summary, .tf-link):focus-visible { outline: 2px solid var(--el-color-primary); outline-offset: 2px; }
.task-people { gap: 8px; }
.task-people > div { display: flex; gap: 10px; }
.task-people .wide { grid-column: 1 / -1; }
.task-people dt { color: #62748a; flex-shrink: 0; }
.task-progress { gap: 8px; }
.task-progress progress { width: 100%; border: 0; height: 6px; border-radius: 4px; background: #eaf0f8; }
.task-progress progress::-webkit-progress-bar { background: #eaf0f8; border-radius: 4px; }
.task-progress progress::-webkit-progress-value { background: #276bcc; border-radius: 4px; }
.task-log { list-style: none; padding: 0; }
.task-log li { display: grid; grid-template-columns: 18px minmax(0, 1fr); gap: 9px; position: relative; padding: 0 0 19px; }
.task-log li > svg { margin-top: 3px; }
.task-log li:not(:last-child)::after { content: ''; width: 1px; background: #e1e8f1; position: absolute; top: 22px; bottom: 1px; left: 8px; }
.task-log li > div { font-size: var(--font-body); }
.task-log p { margin-top: 4px; }
</style>
