<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, shallowRef, useId, watch } from 'vue'
import { Check, Copy, History, Play, Plus, Square, Trash2, X } from 'lucide-vue-next'
import { request } from '../api/client'
import { crewBrief } from '../domain/crewBrief'
import WeTaskFilesConsent from '../teamops/WeTaskFilesConsent.vue'
const fileGrant = ref<InstanceType<typeof WeTaskFilesConsent>>()
import { get as teamGet, requestId } from '../teamops/api'
import type { Crew } from '../domain/agentCrew'
import { appendIssue, crewInputLimit, suggestCrewBrief, finalOutput, compareFigures, figureSummary, pendingCrewWrite, prepareCrewRun, runStatus, stageStatus,
  canSubmitArtifact, deliveryReady, crewArtifacts, crewSubmission, requestsCrewFile, sameTaskVersion, type CrewGrant, type WorkSource, type WorkTarget, type TeamReport, type CrewRun, type RunSummary } from '../domain/agentCrewRun'
import AgentCrewEditor from './AgentCrewEditor.vue'
import CrewWorkOptions from './CrewWorkOptions.vue'
import CrewGoalSources from './CrewGoalSources.vue'
import { personalDesktop } from '../teamops/desktopScopes'
import CrewBrowserPermission from './CrewBrowserPermission.vue'
import CrewArtifactList from './CrewArtifactList.vue'
import CrewDeliveryCheck from './CrewDeliveryCheck.vue'
import CanvasAction from './CanvasAction.vue'
import { browserInputLimit, desktopConfirmation, requestsBrowser, suggestedBrowserPage, type BrowserGrant } from '../domain/crewBrowser'

const props = defineProps<{ sessionId: string; draft: string; hasAttachment: boolean; disabled: boolean;
  wetask?: {tenantId: string; title: string; description?: string; version: number; canSubmit: boolean}; target?: WorkTarget; description?: string; criteria?: string; deliveryBlock?: string; projectName?: string; initialTenant?: string; quickPrepare?: boolean }>()
const emit = defineEmits<{ append: [text: string]; selectArtifact: [run: CrewRun]; close: []; change: [] }>()
// Parent keys this component by private conversation. Discard all local data on a switch.
const root = '/api/assistant/sessions/' + encodeURIComponent(props.sessionId) + '/crew-runs'
const pending = pendingCrewWrite(requestId)
const id = useId()
const desk = ref<HTMLDialogElement>()
const taskBox = ref<HTMLTextAreaElement>()
const pane = ref<HTMLElement>()
const resultText = ref<HTMLElement>()
const editing = ref(false)
const view = ref<'draft' | 'history' | 'run'>('draft')
const members = shallowRef<Crew[]>([])
const task = ref('')
const summaries = shallowRef<RunSummary[]>([])
const run = shallowRef<CrewRun>()
const loading = ref(false)
const posting = ref(false)
const issue = ref('')
const confirming = ref<'delete' | 'submit' | 'retry'>()
const tools = ref(false)
const toolsPicked = ref(false)
const desktopReminder = computed(() => run.value?.status === 'RUNNING' ? desktopConfirmation(run.value.work?.browser?.tools) : '')
const artifacts = computed(() => crewArtifacts(run.value?.work))
const artifact = computed(() => artifacts.value[0])
const formats = computed(() => artifacts.value.map(file => file.label).join('、'))
const multiple = computed(() => artifacts.value.length > 1)
const submission = computed(() => crewSubmission(artifacts.value))
const sources = shallowRef<WorkSource[]>([])
const report = shallowRef<TeamReport>()
const autoSubmit = ref(false)
const browser = ref<BrowserGrant | null>()
const connections = ref<CrewGrant | null>()
const needsReview = computed(() => members.value.some(member => member.roles[0]?.acceptance))
const checkingSystems = ref(false)
watch(connections, next => {
  if (next !== undefined) { browser.value = undefined; autoSubmit.value = false }
})
watch(browser, next => {
  autoSubmit.value = false
  // Personal tasks can now start from a goal alone. Keep the explicit tools
  // off switch authoritative, regardless of task wording or saved systems.
  if (next !== undefined && !props.target && !props.wetask && !toolsPicked.value) tools.value = true
})
const draftTarget = shallowRef<WorkTarget>()
const working = computed(() => !!props.target || !!props.wetask || tools.value)
const suggestBrowser = computed(() => requestsBrowser(task.value) || requestsBrowser([
  props.target?.title, props.criteria, props.wetask?.title, props.wetask?.description,
].join('\n')))
const readOnly = computed(() => (!!props.target || !!props.wetask) && props.disabled)
const stale = computed(() => !sameTaskVersion(props.target, draftTarget.value))
type Handoff = { revision: string; entries: { label: string; text: string }[]; omitted: boolean }
const withHandoff = ref(false)
const handoff = shallowRef<Handoff>()
const handoffError = ref('')
const refreshHandoff = ref(0)
watch([stale, readOnly], () => { withHandoff.value = false })
watch([withHandoff, draftTarget, refreshHandoff], async ([enabled, target], _, cleanup) => {
  let staleResponse = false
  cleanup(() => { staleResponse = true })
  handoff.value = undefined
  handoffError.value = ''
  if (!enabled || !target || stale.value || readOnly.value) return
  autoSubmit.value = false
  checkingSystems.value = false
  try {
    const data = await teamGet<Handoff>(target.tenantId,
      '/tasks/' + encodeURIComponent(target.taskId) + '/crew-handoff', { version: target.version })
    if (staleResponse) return
    if (!/^[a-f0-9]{64}$/.test(data.revision)) throw new Error('依据版本无效，请重新读取。')
    if (data.entries.length) handoff.value = data
    else handoffError.value = '没有可用依据。取消勾选可直接按任务要求起草。'
  } catch (err) {
    if (!staleResponse) handoffError.value = (err as Error).message || '无法读取依据，请重试或取消勾选。'
  }
}, { flush: 'sync' })
const current = computed(() => props.wetask
  ? props.wetask.version === run.value?.work?.wetaskVersion
  : sameTaskVersion(props.target, run.value?.work?.target))
const ready = computed(() => deliveryReady(run.value?.work))
const correcting = ref(false)
const canCorrect = computed(() => !posting.value && !loading.value && !readOnly.value
  && (props.target ? current.value : !!props.wetask || !run.value?.work?.target && !run.value?.work?.wetaskVersion))
function correct() {
  const active = run.value
  if (!active || !canCorrect.value) return
  if (dirty.value && task.value !== active.input) {
    issue.value = '已有未提交的协作草稿，请先打开「新协作」保留或处理草稿。'
    return
  }
  resetWork()
  quotedVersion.value = undefined
  task.value = active.input
  sourceDraft.value = props.draft
  dirty.value = correcting.value = true
  compose()
  void nextTick(() => taskBox.value?.setSelectionRange(task.value.length, task.value.length))
}
const maySubmit = computed(() => !props.disabled && !props.deliveryBlock && canSubmitArtifact(props.target, run.value))
const mayRetry = computed(() => !props.disabled && run.value?.status === 'FAILED' && !run.value.work?.browser && !run.value.work?.connections && current.value
  && (!props.deliveryBlock || run.value.work?.target?.mode !== 'SUBMIT'))

function resetWork() {
  withHandoff.value = false
  sources.value = []
  report.value = undefined
  browser.value = connections.value = undefined
  autoSubmit.value = tools.value = toolsPicked.value = false
  draftTarget.value = props.target ? { ...props.target } : undefined
}
watch(tools, enabled => {
  if (!enabled) {
    sources.value = []
    report.value = undefined
    browser.value = connections.value = undefined
  }
})
watch([() => props.deliveryBlock, readOnly, stale], () => { autoSubmit.value = false })
watch([maySubmit, mayRetry], () => {
  if (confirming.value !== 'delete') confirming.value = undefined
})
const copied = ref('')
const output = computed(() => finalOutput(run.value))
const review = computed(() => run.value && output.value ? compareFigures(
  [run.value.input, run.value.work?.context].join('\n'), output.value,
  [run.value.work?.sourceText, run.value.work?.receipt?.summary, run.value.work?.batch?.comparison,
    ...run.value.work?.batch?.inputs.map(item => item.text) ?? []].join('\n'),
) : undefined)
const appendBlock = computed(() => appendIssue(props.draft, output.value))
const quotedVersion=ref<number>()
const reviewQuotes=computed(()=>quotedVersion.value!==undefined && quotedVersion.value!==props.target?.version)
function insertTaskPassages(next:string) {
  if (!props.target || stale.value || readOnly.value || posting.value || loading.value || reviewQuotes.value
      || !next.startsWith(task.value) || next.length>crewInputLimit) return
  const start=task.value.length
  task.value=next
  autoSubmit.value=false
  dirty.value=true
  quotedVersion.value=props.target.version
  void nextTick(()=>{
    taskBox.value?.focus()
    taskBox.value?.setSelectionRange(start,next.length)
  })
}
const workTenant = computed(() => props.target?.tenantId ?? props.wetask?.tenantId ?? report.value?.tenantId ?? props.initialTenant)
const briefContext = computed(() => props.target
  ? { title: props.target.title, description: props.description, criteria: props.criteria ?? '' }
  : props.wetask)
const brief = computed(() => crewBrief(task.value, briefContext.value))
const draftNeedsBrief = computed(() => !!briefContext.value && !!crewBrief('', briefContext.value))
watch(draftNeedsBrief, () => { autoSubmit.value = false })
const prepared = computed(() => {
  if (brief.value?.missing || autoSubmit.value && draftNeedsBrief.value) return
  if (working.value && browser.value && browser.value.tenantId !== (workTenant.value ?? personalDesktop)) return
  if (stale.value || reviewQuotes.value || autoSubmit.value && props.deliveryBlock || withHandoff.value && !handoff.value) return
  return prepareCrewRun(members.value, task.value, working.value ? {
    handoff: withHandoff.value ? handoff.value?.revision : undefined,
    connections: connections.value, wetaskVersion: props.wetask?.version, wetaskTenantId: props.wetask?.tenantId, browser: browser.value, report: report.value, sources: sources.value, target: draftTarget.value, autoSubmit: autoSubmit.value,
  } : undefined)
})
const canStart = computed(() => prepared.value && !props.disabled && !posting.value && !loading.value && !checkingSystems.value)
let ticket = 0
let timer = 0
const dirty = ref(false)
const sourceDraft = ref('')
const suggestion = computed(() => !brief.value && working.value && !readOnly.value && !stale.value
  ? suggestCrewBrief(task.value, sources.value.length, report.value?.tool, !!props.target || !!props.wetask) : undefined)
watch(task, () => {
  autoSubmit.value = false
  if (!props.target && !props.wetask && !toolsPicked.value && (props.initialTenant || requestsCrewFile(task.value) || requestsBrowser(task.value))) tools.value = true
})
function addBrief() {
  if (!suggestion.value || posting.value || props.disabled) return
  const start = task.value.length
  task.value = suggestion.value.next
  dirty.value = true
  void nextTick(() => {
    taskBox.value?.focus()
    taskBox.value?.setSelectionRange(start, task.value.length)
  })
}
function useCurrentDraft() {
  correcting.value = false
  quotedVersion.value=undefined
  sourceDraft.value = props.draft
  task.value = draftNeedsBrief.value ? '' : sourceDraft.value
  dirty.value = false
}

function reset() {
  ticket++
  window.clearTimeout(timer)
  loading.value = false
  confirming.value = undefined
  copied.value = issue.value = ''
  return ticket
}
function dismiss() {
  reset()
  resetWork()
  desk.value?.close()
  // Unmount the source picker so the next visit rechecks available files and versions.
  view.value = 'history'
  run.value = undefined
  summaries.value = []
  editing.value = false
}
onBeforeUnmount(dismiss)
function close() {
  dismiss()
  emit('close')
}
function reveal(tab: typeof view.value) {
  view.value = tab
  if (!desk.value?.open) desk.value?.showModal()
  void nextTick(() => {
    if (pane.value) pane.value.scrollTop = 0
    if (tab === 'draft') taskBox.value?.focus()
    else pane.value?.focus({ preventScroll: true })
  })
}
function compose() {
  if (readOnly.value) return
  reset()
  if (!dirty.value) useCurrentDraft()
  if (!props.target && !props.wetask && !toolsPicked.value && (props.initialTenant || requestsCrewFile(task.value) || requestsBrowser(task.value))) tools.value = true
  if (!members.value.length) { editing.value = true; return }
  reveal('draft')
}
function newWork() {
  resetWork()
  compose()
}
function choose(value: Crew[]) {
  autoSubmit.value = false
  members.value = value
  if (!value.length) { close(); return }
  compose()
}
// Only offer the shortcut when starting from an already claimed team task.
// Build the request synchronously before mounting any optional source picker.
const quick = computed(() => editing.value && props.quickPrepare && !!props.target && !draftNeedsBrief.value && !desk.value?.open && !dirty.value
  && !props.disabled && !stale.value && !posting.value && !loading.value)
function prepareMatched(member: Crew) {
  if (desk.value?.open || !quick.value) return
  resetWork()
  editing.value = false
  choose([member])
  void act('start')
}
function editorClosed() {
  if (!editing.value) return
  editing.value = false
  if (!desk.value?.open || (view.value === 'draft' && !members.value.length)) close()
}
function openMembers() {
  if (editing.value || desk.value?.open) return
  if (readOnly.value) { openHistory(); return }
  resetWork()
  reset()
  editing.value = true
}
function openHistory() {
  if (editing.value || desk.value?.open) return
  summaries.value = []
  reveal('history')
  void history(true)
}
function openRun(id: string) {
  if (editing.value || desk.value?.open || !id) return
  summaries.value = []
  reveal('history')
  void inspect(id)
}
defineExpose({ openMembers, openHistory, openRun })
function errorMessage(error: unknown) {
  return error instanceof Error ? error.message : '暂时无法读取协作，请稍后重试。'
}
function date(value: string) {
  return new Date(value).toLocaleString('zh-CN', { month: 'numeric', day: 'numeric', hour: '2-digit', minute: '2-digit' })
}

async function history(initial = false) {
  const seq = reset()
  loading.value = true
  try {
    const list = await request<RunSummary[]>(root)
    if (seq !== ticket) return
    summaries.value = list
    if (initial && !list.length && !readOnly.value) {
      resetWork()
      editing.value = true
    }
    else reveal('history')
  } catch (e) {
    if (seq === ticket) {
      summaries.value = []
      issue.value = errorMessage(e)
      reveal('history')
    }
  } finally {
    if (seq === ticket) loading.value = false
  }
}

function showRun(data: CrewRun) {
  reset()
  run.value = data
  reveal('run')
  if (data.status === 'RUNNING') schedule(data.id, ticket)
}
function schedule(id: string, seq: number) {
  timer = window.setTimeout(async () => {
    if (seq !== ticket) return
    if (!document.hidden) {
      try {
        const data = await request<CrewRun>(root + '/' + encodeURIComponent(id))
        if (seq !== ticket) return
        const previous = run.value
        run.value = data
        if (previous?.status !== data.status || previous?.work?.target?.version !== data.work?.target?.version)
          emit('change')
        issue.value = ''
        if (data.status !== 'RUNNING') return
      } catch (e) {
        if (seq !== ticket) return
        issue.value = errorMessage(e)
        if ([401, 403, 404].includes((e as {status?: number})?.status ?? 0)) {
          run.value = undefined
          summaries.value = []
          reveal('history')
          return
        }
      }
    }
    schedule(id, seq)
  }, issue.value ? 6000 : 2000)
}
async function inspect(id: string) {
  const seq = reset()
  loading.value = true
  try {
    const data = await request<CrewRun>(root + '/' + encodeURIComponent(id))
    if (seq === ticket) showRun(data)
  } catch (e) {
    if (seq === ticket) { issue.value = errorMessage(e); reveal('history') }
  } finally {
    if (seq === ticket) loading.value = false
  }
}

async function act(action: 'start' | 'retry' | 'cancel' | 'delete' | 'submit') {
  const active = run.value
  if (posting.value || loading.value) return
  if (action === 'start' && !canStart.value) return
  if (action === 'retry' && (!mayRetry.value || (active?.work?.target?.mode === 'SUBMIT' && confirming.value !== 'retry'))) return
  if (action === 'submit' && (!submission.value || !maySubmit.value || confirming.value !== 'submit')) return
  if (action === 'cancel' && active?.status !== 'RUNNING') return
  if (action === 'delete' && (!active || active.status === 'RUNNING' || confirming.value !== 'delete')) return
  const fileConsent = action === 'submit' ? fileGrant.value?.selection() : undefined
  const seq = reset()
  const path = action === 'start' ? root : root + '/' + encodeURIComponent(active!.id)
  const command = action === 'start' ? prepared.value! : {}
  const id = action === 'start' || action === 'retry' ? pending.id({ action, path, command }) : ''
  posting.value = true
  try {
    if (action === 'delete') {
      await request<void>(path, { method: 'DELETE' })
      if (seq === ticket) {
        run.value = undefined
        summaries.value = []
        emit('change')
        void history()
      }
      return
    }
    const endpoint = action === 'submit' ? submission.value!.action : action
    const data = await request<CrewRun>(action === 'start' ? path : path + '/' + endpoint, {
      method: 'POST', body: id ? JSON.stringify({ ...command, requestId: id }) :
        action === 'submit' ? JSON.stringify({...submission.value!.body,...fileConsent}) : undefined,
    })
    if (id) pending.acknowledge(id)
    if (seq === ticket) {
      if (action === 'start') {
        quotedVersion.value=undefined
        dirty.value = correcting.value = false
        resetWork()
      }
      showRun(data)
      emit('change')
    }
  } catch (e) {
    if (seq !== ticket) return
    const status = (e as { status?: number })?.status
    if (status && status < 500 && id) pending.acknowledge(id)
    issue.value = errorMessage(e)
    if (action === 'cancel') schedule(active!.id, seq)
    if (action === 'submit') emit('change')
  } finally { posting.value = false }
}

async function copy() {
  const seq = ticket
  try {
    await navigator.clipboard.writeText(output.value)
    if (seq === ticket) copied.value = '结果已复制'
  } catch {
    if (seq !== ticket) return
    const node = resultText.value
    if (node) {
      const range = document.createRange()
      range.selectNodeContents(node)
      window.getSelection()?.removeAllRanges()
      window.getSelection()?.addRange(range)
    }
    copied.value = '浏览器未允许直接复制，请复制已选文字。'
  }
}
function selectArtifact() {
  const active = run.value
  if (!props.wetask?.canSubmit || props.disabled || !artifact.value || !active?.work?.wetaskVersion ||
      active.work.target || !ready.value || !output.value || posting.value || loading.value) return
  emit('selectArtifact', active)
  close()
}
function append() {
  if (props.disabled || props.target || props.wetask || run.value?.work?.target || appendBlock.value) return
  emit('append', output.value)
  close()
}
</script>

<template>
  <Teleport to="body">
    <dialog ref="desk" class="crew-desk ux-surface" aria-label="AI 成员协作" @cancel.prevent="close">
      <header>
        <h2 class="ux-section-title">AI 成员协作</h2>
        <button v-if="view !== 'history'" type="button" class="flat" :disabled="loading || posting" @click="history()">
          <History :size="16"/>协作记录
        </button>
        <button v-else-if="!readOnly" type="button" class="flat" :disabled="loading || posting" @click="newWork">
          <Plus :size="16"/>新协作
        </button>
        <button type="button" class="flat" aria-label="关闭协作" @click="close"><X :size="18"/></button>
      </header>
      <div ref="pane" class="pane" tabindex="-1" :aria-busy="loading || posting">
        <template v-if="view === 'draft' && members.length">
          <section v-if="draftTarget" class="plan">
            <strong>{{ draftTarget.title }}</strong>
            <p>如果任务尚未认领，AI 成员会代你认领，再按任务说明、期限和验收标准选择成果格式。AI 步骤仅你可见，不会改写任务进度。</p>
          </section>
          <section v-if="wetask" class="plan">
            <strong>{{ wetask.title }}</strong>
            <p>开始后，模型会读取这张工单的标题、说明、状态、优先级、进度和截止时间。成果格式按工单与协作要求选择，由你核对并确认提交到 WeTask。</p>
          </section>
          <div class="line">
            <h3 class="ux-section-title">按以下顺序协作</h3>
            <button type="button" class="flat" :disabled="posting || loading" @click="editing = true">更换成员</button>
          </div>
          <ol class="roles" aria-label="执行顺序">
            <li v-for="(member, index) in members" :key="index"><span>{{ index + 1 }}</span>{{ member.name }}</li>
          </ol>
          <div class="line">
            <label :for="id + '-task'">协作任务</label>
            <span class="ux-caption" :class="{ danger: task.length > crewInputLimit }">{{ task.length }} / {{ crewInputLimit }}</span>
          </div>
          <p v-if="correcting" role="status" class="notice">已带回原要求。请填入修正后的事实和依据，再按需选择资料或授权。旧成果仍保留，本次不会沿用自动提交。</p>
          <div v-if="brief" class="crew-brief" :id="id + '-brief'" role="status" :data-state="brief.missing ? 'missing' : 'review'">
            <p>{{ brief.message }}</p>
            <p v-if="brief.missing">例如，整理本周采购差异表，列出每笔订单、负责人和缺口。</p>
          </div>
          <textarea ref="taskBox" :id="id + '-task'" v-model="task" :disabled="posting" :rows="brief ? 4 : 7"
            :maxlength="crewInputLimit" :placeholder="brief ? '用一句话补充要求。拿不准时，先向交办人确认。' : '写下要完成的工作，粘贴所需资料，说明希望得到的结果。'"
            :aria-describedby="brief ? id + '-brief' : id + '-scope'" :aria-invalid="brief?.missing" @input="dirty = true"/>
          <div v-if="reviewQuotes && !stale && !readOnly" class="line">
            <span role="alert">所引记录来自任务 v{{quotedVersion}}，请先核对当前任务和草稿内容。</span>
            <button type="button" @click="quotedVersion=target?.version;autoSubmit=false">已重新核对摘录</button>
            <button type="button" @click="useCurrentDraft">恢复默认任务要求</button>
          </div>
          <slot v-if="target" name="task-passages" :text="task" :limit="crewInputLimit"
            :blocked="stale || readOnly || posting || loading || reviewQuotes" :insert="insertTaskPassages"/>
          <p v-if="task.length > crewInputLimit" class="danger" role="alert">原草稿较长，请精简至 {{ crewInputLimit }} 字以内。原草稿保留不变。</p>
          <p v-if="task.includes('\0')" class="danger" role="alert">请移除内容中的空字符。</p>
          <div class="line" v-if="dirty && sourceDraft !== draft && draft">
            <span>已保留上次未提交的协作任务。</span>
            <button type="button" :disabled="posting" @click="useCurrentDraft">替换为当前个人草稿</button>
          </div>
          <label v-if="!target && !wetask" class="tools">
            <input v-model="tools" type="checkbox" aria-label="用工具完成" @change="toolsPicked = true" :disabled="posting"/>
            用工具完成
            <span>查询邮件和纪要、使用常用系统、操作网页、生成文件</span>
          </label>
          <p v-if="working && needsReview">已设置成员验收标准，请在成果生成后逐项核对。</p>
          <p v-if="working">可按任务生成 Word、Excel、PPT、PDF。要多份成果，可写「交付 Excel 明细表和 PPT 汇报」。</p>
          <p v-if="hasAttachment" class="notice">对话附件不会自动带入。{{ working ? '如需分析，请在下方授权。' : '可勾选「用工具完成」并选择授权资料。' }}</p>
          <template v-if="target && !readOnly && !stale && connections === undefined && browser === undefined && !report">
            <label class="tools">
              <input v-model="withHandoff" type="checkbox" aria-label="带上项目依据" :disabled="posting"/>
              带上项目依据
              <span>仅本次 · 进展、相关决策、项目目标与已审核方法</span>
            </label>
            <div v-if="withHandoff" class="handoff">
              <p v-if="handoffError" role="alert" class="danger">{{ handoffError }}</p>
              <details v-else-if="handoff">
                <summary>核对 {{ handoff.entries.length }} 条脱敏依据 · 开始后交给模型</summary>
                <p v-for="entry in handoff.entries" :key="entry.label"><strong>{{ entry.label }}</strong> {{ entry.text }}</p>
                <p v-if="handoff.omitted">仅列部分可用内容。敏感或过长的记录已略去。</p>
              </details>
              <p v-else role="status">正在核对当前权限与资料版本…</p>
              <button v-if="handoffError || handoff" type="button" class="flat" :disabled="posting" @click="refreshHandoff++">重新读取依据</button>
            </div>
          </template>
          <CrewGoalSources v-if="working && !withHandoff" v-model="connections" :members="members" :goal="task" :disabled="posting || readOnly || stale"
            :tenant-id="workTenant"/>
          <CrewBrowserPermission v-if="!withHandoff && connections === undefined && (working || !toolsPicked)" v-model="browser" @busy="checkingSystems = $event"
            :tenant-id="workTenant" :disabled="posting || readOnly || stale"
            :suggested="suggestBrowser" :suggested-page="suggestedBrowserPage(task)"/>
          <CrewWorkOptions v-if="working" :brief-required="draftNeedsBrief" :with-handoff="withHandoff" :has-browser="browser !== undefined || connections !== undefined || needsReview" v-model:report="report"
            v-model:sources="sources" v-model:auto-submit="autoSubmit"
            :team="!!target" :independent="!!wetask" :project-name="projectName" :root="root" :disabled="posting || readOnly || stale" :delivery-block="deliveryBlock"/>
          <p v-if="browser !== undefined && task.trim().length > browserInputLimit" role="alert" class="danger">使用本机浏览器时，请将任务描述精简至 {{ browserInputLimit }} 字以内。</p>
          <button v-if="suggestion" type="button" class="flat brief" :disabled="posting || disabled"
            @click="addBrief">补充要求 · {{ suggestion.label }}</button>
          <p v-if="working" :id="id + '-scope'">模型可使用计算和日期工具，仅接收任务、成员职责、授权资料与工具结果。{{ target ? '个人对话和原文件不会自动分享。' : '成果保存在当前个人项目。' }}</p>
          <p v-else :id="id + '-scope'">服务器模型只接收本次任务文字、成员职责和前序结果。不会读取对话历史或附件、调用工具、发送消息或提交团队任务。</p>
        </template>
        <template v-else-if="view === 'history'">
          <h3 class="ux-section-title">本对话的协作记录</h3>
          <p v-if="!summaries.length && !issue && !loading">还没有协作记录。{{ readOnly ? '' : '点「新协作」选择或创建助手。' }}</p>
          <p v-else-if="summaries.length" class="ux-caption">最近 20 条 · 仅自己可见</p>
          <button v-for="item in summaries" :key="item.id" type="button" class="crew-row" :disabled="loading"
            @click="inspect(item.id)">
            <strong :title="item.name">{{ item.name }}</strong>
            <span class="ux-caption">{{ date(item.createdAt) }} · {{ runStatus[item.status] }} {{ item.completed }}/{{ item.total }}</span>
            <span class="subject">{{ item.title }}</span>
          </button>
          <button v-if="issue || summaries.some(s => s.status === 'RUNNING')" type="button" :disabled="loading" @click="history()">刷新记录</button>
        </template>
        <article v-else-if="view === 'run' && run" :key="run.id" class="crew-run">
          <h3 class="ux-section-title" :title="run.name">{{ run.name }}</h3>
          <div class="line">
            <strong class="crew-status" role="status">{{ runStatus[run.status] }} · 已完成 {{ run.completed }}/{{ run.total }}</strong>
            <span class="ux-caption">{{ date(run.createdAt) }}</span>
          </div>
          <section v-if="run.work" class="plan">
            <strong v-if="run.work.phase && !['FAILED', 'CANCELED'].includes(run.status)" role="status">{{ run.work.phase }}</strong>
            <p v-if="desktopReminder" class="notice">{{ desktopReminder }}</p>
            <ol v-if="run.work.log.length" class="work-log" aria-label="工具执行记录">
              <li v-for="(item, index) in run.work.log" :key="index">{{ item }}</li>
            </ol>
            <CrewArtifactList v-if="artifact" :path="root + '/' + encodeURIComponent(run.id)" :files="artifacts" :allow-archive="run.status === 'SUCCEEDED'"/>
            <p v-else-if="run.work.output" role="alert" class="danger">无法核对成果格式，请刷新记录或重新委派。</p>
            <CrewDeliveryCheck v-if="artifact && (target || wetask || !run.work.target && !run.work.wetaskVersion) && run.status === 'SUCCEEDED' && !run.work.submitted"
              :key="run.id" :path="root + '/' + encodeURIComponent(run.id)" :run="run" :disabled="!canCorrect"
              @verified="showRun" @correct="correct"/>
            <template v-if="run.work.target">
              <p v-if="run.work.submitted" class="complete">已提交验收，验收结果请查看原任务。</p>
              <p v-else-if="run.status === 'RUNNING'">{{ run.work.target.mode === 'SUBMIT' ? '已授权单文件自动提交。多份附件或数字待核对时，会等你确认。' : '完成后先由你核对成果，不会自动提交。' }}</p>
              <p v-else-if="run.status === 'SUCCEEDED'" class="notice" role="status">尚未提交验收。{{ !target ? '请回到原团队任务查看。' : deliveryBlock || (!current || readOnly ? '任务已更新，请查看最新任务详情。' : ready ? '请逐份核对文件，确认后再提交。' : '请先处理上方的核验问题。') }}</p>
              <p v-else>本次未提交成果。已认领的任务仍由你负责。</p>
            </template>
          </section>
          <p v-if="run.status === 'RUNNING'">关闭后会在后台继续，可在「协作记录」查看。</p>
          <p v-if="run.status === 'FAILED' || run.error" class="danger" role="alert">{{ run.error || '本次未完成，请检查工作台模型服务。' }}</p>
          <p v-if="run.work?.connections">本次查询主题「{{ run.work.connections.keyword }}」，仅用于本次协作。请对照来源和资料缺口核对成果。</p>
          <p v-if="run.status === 'FAILED' && run.work?.browser">本次浏览器授权已结束。请先核对原网站的操作结果，如需继续，请新建协作并重新授权。</p>
          <p v-else-if="run.status === 'FAILED' && run.work?.batch">如资料已更新、不可用或超出限制，请新建协作并重新选择资料。</p>
          <p v-else-if="run.status === 'FAILED'">{{ current ? '继续时会保留已完成的结果。若成员或资料已修改，请新建协作。' : '任务版本已变化，请回到最新任务核对。' }}</p>
          <details>
            <summary>查看原任务</summary>
            <p class="crew-result">{{ run.input }}</p>
          </details>
          <details v-if="run.work?.context">
            <summary>{{ wetask ? '核对工单要求' : '核对团队任务要求' }}</summary>
            <p class="crew-result">{{ run.work.context }}</p>
          </details>
          <details v-if="run.work?.receipt">
            <summary>核对项目统计 · {{ run.work.receipt.label }}</summary>
            <p class="crew-result">{{ run.work.receipt.projectName }} · {{ run.work.report?.access === 'MANAGE' ? '管理范围' : '成员可见范围' }}</p>
            <p class="crew-result">{{ run.work.receipt.summary }}</p>
            <p class="ux-caption crew-result">工具回执 {{ run.work.receipt.traceId }}</p>
          </details>
          <template v-if="run.work?.batch?.inputs.length">
            <details v-if="run.work.batch.comparison" class="crew-compare">
              <summary>核对同名列差额</summary>
              <p class="crew-result">{{ run.work.batch.comparison }}</p>
            </details>
            <details v-for="(item, index) in run.work.batch.inputs" :key="'material-' + index" class="crew-material">
              <summary>资料 {{ index + 1 }} · 第 {{ item.version }} 版 · {{ item.name }}</summary>
              <p class="crew-result">{{ item.text }}</p>
              <p class="ux-caption crew-result">文件校验值 {{ item.checksum }}</p>
            </details>
          </template>
          <details v-if="run.work?.sourceText">
            <summary>核对授权资料摘要和统计</summary>
            <p class="crew-result">{{ run.work.sourceText }}</p>
          </details>
          <details v-for="(role, index) in run.crew.roles" :key="index" class="crew-stage">
            <summary>{{ index + 1 }}. {{ role.name }} · {{ stageStatus(run, index) }}</summary>
            <p class="instructions">{{ role.instructions }}</p>
            <p v-if="role.deliverable" class="instructions">预期交付　{{ role.deliverable }}</p>
            <p v-if="role.acceptance" class="instructions">验收标准　{{ role.acceptance }}</p>
            <p v-if="run.outputs[index]" class="crew-result">{{ run.outputs[index] }}</p>
          </details>
          <template v-if="output">
            <template v-for="(role,index) in run.crew.roles" :key="index">
              <p v-if="role.acceptance" class="crew-result criteria"><strong>{{ role.name }} · 验收标准</strong>　{{ role.acceptance }}</p>
            </template>
            <div class="line">
              <h4 class="ux-section-title">最终结果</h4>
              <CanvasAction v-if="!target && !wetask && !run.work?.target && !run.work?.report && !run.work?.browser && !run.work?.connections && run.status==='SUCCEEDED'"
                :session-id="sessionId" :run-id="run.id" />
              <button type="button" class="flat" @click="copy"><Copy :size="15"/>复制结果</button>
            </div>
            <p v-if="target && criteria && run.work?.target && !run.work.submitted" class="crew-result criteria">
              <strong>{{ current ? '验收标准' : '任务已变更，请对照最新验收标准' }}</strong>　{{ criteria }}
            </p>
            <div v-if="review && (review.added.length || review.omitted.length)" class="review" role="status">
              <p v-if="review.added.length">结果新增了 {{ figureSummary(review.added) }}，请核对单位或计算依据。</p>
              <p v-if="review.omitted.length">原任务中的 {{ figureSummary(review.omitted) }} 未在结果中列出，请核对是否需要保留。</p>
            </div>
            <p v-if="artifact" class="ux-caption">以下为协作结果文字。请预览或下载 {{ formats }} 核对各文件的内容和排版。</p>
            <p ref="resultText" class="crew-final crew-result" tabindex="0">{{ output }}</p>
            <p role="status" v-if="copied">{{ copied }}</p>
            <p v-if="wetask && artifact && ready">{{ !current ? '工单已更新，请核对这份成果是否仍适用。' : '' }}{{ wetask.canSubmit ? (multiple ? '选用后可添加说明，确认后会一并提交全部 ' + artifacts.length + ' 份附件。' : '选用后可添加说明，确认后才会提交。') : '工单目前不允许提交，可稍后再从协作记录查看。' }}</p>
            <p v-else-if="!initialTenant && !target && !wetask && !run.work?.target">{{ appendBlock || '请核对结果。追加会保留原草稿，不会自动发送。' }}</p>
          </template>
        </article>
        <p role="status" v-if="loading">正在读取记录…</p>
      </div>
      <footer v-if="view !== 'history' || issue">
        <p v-if="issue" role="alert" class="danger">{{ issue }}</p>
        <p v-if="(target || wetask) && view === 'draft' && (stale || disabled)" class="danger" role="alert">任务状态已变化，请关闭后重新核对任务。</p>
        <p v-if="!target && !wetask && disabled && view !== 'history'">普通助手正在工作，结束后可以开始协作或追加结果。</p>
        <div v-if="view === 'draft'" class="actions">
          <span v-if="target && autoSubmit" class="notice">完成后自动提交成果文件</span>
          <button v-if="!readOnly" type="button" class="primary" :disabled="!canStart" @click="act('start')"><Play :size="15"/>开始协作</button>
        </div>
        <template v-else-if="view === 'run' && run">
          <div class="actions" v-if="run.status === 'RUNNING'">
            <button type="button" class="danger" :disabled="posting || loading" @click="act('cancel')"><Square :size="14"/>停止协作</button>
          </div>
          <template v-else-if="confirming === 'submit' || confirming === 'retry'">
            <WeTaskFilesConsent v-if="confirming==='submit' && target" :key="run.id" ref="fileGrant"
              :tenant="target.tenantId" :task-id="target.taskId" :revision="target.version" :count="artifacts.length" :disabled="posting"/>
            <p role="alert">
              <template v-if="confirming === 'retry'">继续执行后，单份文件可自动提交，多份附件仍需手动确认。</template>
              <template v-else-if="multiple">确认将 {{ formats }} 共 {{ artifacts.length }} 份附件一并提交验收？</template>
              <template v-else>确认将「{{ artifact?.name }}」第 {{ artifact?.version }} 版提交验收？</template>
              「{{ target?.title }}」的任务可见者可下载副本。请确认内容可以共享。
            </p>
            <div class="actions">
              <button type="button" @click="confirming = undefined">取消</button>
              <button v-if="confirming === 'submit'" type="button" class="primary" :disabled="!maySubmit" @click="act('submit')">确认提交验收</button>
              <button v-else type="button" class="primary" :disabled="!mayRetry" @click="act('retry')">确认继续</button>
            </div>
          </template>
          <template v-else-if="confirming === 'delete'">
            <p role="alert">删除这条协作记录及所有成员结果？此操作无法撤销。{{ run.work?.submitted ? '团队已收到的副本仍保留。' : '' }}</p>
            <div class="actions">
              <button type="button" @click="confirming = undefined">取消</button>
              <button type="button" class="danger" @click="act('delete')">确认删除</button>
            </div>
          </template>
          <div v-else class="actions">
            <button type="button" class="flat danger remove" aria-label="删除记录" title="删除记录" :disabled="posting || loading" @click="confirming = 'delete'"><Trash2 :size="16"/></button>
            <button v-if="!readOnly" type="button" :disabled="posting || loading" @click="newWork">新协作</button>
            <button v-if="mayRetry" type="button" class="primary" :disabled="posting || loading"
              @click="run.work?.target?.mode === 'SUBMIT' ? confirming = 'retry' : act('retry')">从失败处继续</button>
            <button v-if="maySubmit" type="button" class="primary" :disabled="posting || loading" @click="confirming = 'submit'">提交验收</button>
            <button v-if="wetask?.canSubmit && ready && output && run.work?.wetaskVersion && artifact && !run.work.target" type="button" class="primary"
              :disabled="posting || loading || disabled" @click="selectArtifact"><Check :size="16"/>{{ multiple ? '选用全部 ' + artifacts.length + ' 份成果' : '选用这份成果' }}</button>
            <button v-if="output && !initialTenant && !target && !wetask && !run.work?.target" type="button" class="primary" :disabled="posting || loading || disabled || !!appendBlock" @click="append">
              <Check :size="16"/>追加到个人草稿
            </button>
          </div>
        </template>
      </footer>
    </dialog>
    <AgentCrewEditor v-if="editing" :quick-prepare="quick" @prepare="prepareMatched" :goal="[task || draft, target?.title, criteria, wetask?.title, wetask?.description].join(' ')" :selected="members" :team="!!target || !!wetask" @choose="choose" @updated="members = $event" @close="editorClosed"/>
  </Teleport>
</template>

<style scoped>
.crew-result.criteria { margin: 0; white-space: pre-wrap; overflow-wrap: anywhere; }
.crew-desk {
  padding: 0; width: min(620px, calc(100vw - 24px)); max-width: none;
  max-height: min(88dvh, 880px); border: 0; border-radius: 14px; background: white;
  box-shadow: 0 12px 52px #17263a33; overflow: hidden; overflow-wrap: anywhere;
}
.plan { background: var(--surface-subtle); padding: 12px; border-radius: 8px; }
.plan > * + * { margin-top: 6px; }
.work-log { margin-bottom: 0; padding-left: 21px; max-height: 18dvh; overflow-y: auto; }
.work-log li + li { margin-top: 4px; }
.complete { color: #07684b; }
.crew-brief { padding:10px 12px; border-radius:8px; background:var(--surface-subtle); overflow-wrap:anywhere; }
.crew-brief[data-state="missing"] { color:#7c410f; background:#fff5e6; }
.crew-brief p { margin:0; line-height:1.6; }
.handoff { display:grid; gap:8px; padding:12px; border-radius:8px; background:#f4f7fc; overflow-wrap:anywhere; }
.handoff summary { min-height:36px; cursor:pointer; }
.handoff button { justify-self:start; }
.tools { display: flex; align-items: center; min-height: 36px; gap: 8px; cursor: pointer; }
.brief { align-self: flex-start; color: #1857aa; min-height: 36px; }
.tools { flex-wrap: wrap; }
.tools input { width: 16px; height: 16px; margin: 0; }
.tools span { color: #52627a; font-weight: 400; }
.crew-material summary, .crew-compare summary { overflow-wrap: anywhere; }
.review { overflow-wrap: anywhere; padding: 8px 12px; border-radius: 6px; background: #fff8eb; color: #834509; }
.crew-desk[open] { display: flex; flex-direction: column; }
.crew-desk::backdrop { background: #10213a52; }
.crew-desk * { box-sizing: border-box; }
header, .actions, .line, .roles, .roles li, .crew-desk button { display: flex; align-items: center; gap: 8px; }
header, footer { padding: 12px 20px; flex: none; }
header { border-bottom: 1px solid #e2e8f0; }
header > button:first-of-type { margin-left: auto; }
.remove { margin-right: auto; }
footer { border-top: 1px solid #e2e8f0; max-height: 40dvh; overflow-y: auto; }
.actions { flex-wrap: wrap; justify-content: flex-end; }
.line { flex-wrap: wrap; justify-content: space-between; }
.pane { min-height: 0; overflow: auto; overscroll-behavior: contain; padding: 18px 20px; }
.pane:focus { outline: none; }
.pane > * + *, .crew-run > * + *, footer > * + * { margin-top: 10px; }
p, .roles { margin: 0; }
.crew-desk button {
  border: 1px solid #d5dfeb; min-height: 36px; background: white; padding: 6px 12px;
  border-radius: 7px; gap: 5px; max-width: 100%; cursor: pointer; justify-content: center;
}
.crew-desk button.flat { border: none; background: transparent; padding: 6px 8px; color: #165eb6; }
.crew-desk button:hover { background: var(--surface-hover); }
.crew-desk button.primary { border-color: #1967c3; background: #1967c3; color: white; }
.crew-desk button.primary:hover { background: #1357ac; }
.crew-desk button:disabled { opacity: .5; cursor: not-allowed; }
.crew-desk .danger, .crew-desk button.danger { color: #a53030; }
.danger, .notice { white-space: pre-wrap; }
.notice { color: #924b06; }
.roles { padding: 0; flex-wrap: wrap; list-style: none; }
.roles li { border-radius: 6px; padding: 5px 8px; background: #edf5ff; color: #14579b; max-width: 100%; }
.roles li span { font-variant-numeric: tabular-nums; color: #3a658e; }
label { font-weight: 600; }
textarea {
  display: block; width: 100%; border: 1px solid #c2cedd; border-radius: 8px; padding: 10px;
  resize: vertical; min-height: 120px; max-height: 50dvh; background: white;
}
.crew-desk button.crew-row {
  width: 100%; display: grid; grid-template-columns: minmax(0, 1fr) auto;
  justify-content: stretch; padding: 12px; text-align: left; gap: 4px 10px;
}
.crew-row strong, .crew-run h3 {
  display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden;
}
.subject { grid-column: 1 / -1; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
details { border: 1px solid #dfe6ee; border-radius: 8px; padding: 8px 12px; }
summary { cursor: pointer; padding: 4px 0; }
.instructions { margin-top: 8px; color: #586b83; white-space: pre-wrap; }
.crew-result {
  margin-top: 8px; padding: 12px; border-radius: 8px; background: var(--surface-subtle);
  white-space: pre-wrap; max-height: 32dvh; overflow: auto;
}
@media (max-width: 540px) {
  header, footer { padding: 10px 12px; }
  header, .actions { gap: 4px; }
  .pane { padding: 12px; }
  .crew-desk button { padding: 6px 8px; }
  .crew-desk button.crew-row { grid-template-columns: minmax(0, 1fr); }
  .crew-desk { max-height: 94dvh; }
}
</style>
