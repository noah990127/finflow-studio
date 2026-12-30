<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { ExternalLink, Paperclip, RefreshCw, X } from 'lucide-vue-next'
import { ElMessage } from 'element-plus'
import { desktopConfirmation } from '../domain/crewBrowser'
import { request } from '../api/client'
import { requestId } from './api'
import { dateTime } from './labels'
import { automationBusy, automationLabel, grantedTools, weTaskHref, type WeTaskItem, type WeTaskSource } from './weTaskInbox'
import {
  allowedWork, awaitingSource, pendingWork, pendingWorkRequest, workActions, workBody, workCommand,
  takeOverCommand, retryAutomationCommand, workFeedback, workActionPath, workFileIssue, workIdentity, workLocked, workVersion, type WorkAction, type WorkArtifact,
  type WorkEdit, type WorkStatus,
} from './weTaskWork'
import WeTaskCrew from './WeTaskCrew.vue'
import WeTaskReview from './WeTaskReview.vue'
import CrewArtifactList from '../components/CrewArtifactList.vue'
import WeTaskScope from './WeTaskScope.vue'
import './forms.css'

const props = defineProps<{ item: WeTaskItem; source?: WeTaskSource; loading: boolean; projectId?: string; refreshedAt?: string | null }>()
const emit = defineEmits<{ close: []; refresh: []; recheck: [] }>()
const root = '/api/teamops/my-wetask-inbox'
const href = computed(() => weTaskHref(props.item.url))
const actions = computed(() => allowedWork(props.item))
const status = shallowRef<WorkStatus>()
const checking = ref(false)
const posting = ref(false)
const inDesk = ref(false)
const issue = ref('')
const statusError = ref('')
const edit = ref<WorkEdit>()
const auto = computed(() => props.item.automation)
const review = computed(() => auto.value?.state === 'REVIEW')
const busy = computed(() => automationBusy(auto.value))
const takeover = computed(() => takeOverCommand(props.item))
const retry = computed(() => retryAutomationCommand(props.item))
const savingScope = ref(false)
const editingScope = ref(false)
const retryEnabled = computed(() => props.source?.tenantId === props.item.tenantId && props.source.automatic === true)
const scopeLocked = computed(() => savingScope.value || editingScope.value || props.loading || !retryEnabled.value)
const browserAction = computed(() => auto.value?.sources?.some(key => key.startsWith('BROWSER_')))
const desktopReminder = computed(() => auto.value?.state === 'GATHERING' ? desktopConfirmation(auto.value.sources) : '')
const sources = computed(() => grantedTools(auto.value?.sources).map(t => t.name).join('、'))
const stopping = ref(false)
const stopError = ref('')
const stale = computed(() => edit.value && (props.item.version !== edit.value.version || !actions.value.includes(edit.value.action) ||
  busy.value || (review.value && (edit.value.artifact?.runId !== auto.value?.runId ||
    edit.value.artifact?.sessionId !== auto.value?.sessionId))))
const locked = computed(() => busy.value || stopping.value || !!statusError.value || posting.value ||
  workLocked(props.item, status.value, props.refreshedAt))
const running = computed(() => status.value && pendingWork(status.value.state))
const feedback = computed(() => status.value && workFeedback(props.item, status.value))
const command = computed(() => edit.value && workCommand(props.item, edit.value))
const attached = computed(() => edit.value?.artifact)
const batch = computed(() => attached.value?.files)
const batchPath = computed(() => attached.value
  ? '/api/assistant/sessions/' + encodeURIComponent(attached.value.sessionId) + '/crew-runs/' + encodeURIComponent(attached.value.runId)
  : '')
const field = ref<HTMLElement>()
const fileInput = ref<HTMLInputElement>()
const pending = pendingWorkRequest(requestId)
const controller = new AbortController()
const { signal } = controller
const labels = { CLAIM: '认领', RESUME: '恢复处理', PROGRESS: '同步进度', BLOCK: '同步阻塞', SUBMIT: '提交到 WeTask' }
const notes = { CLAIM: '', RESUME: '', PROGRESS: '进展说明', BLOCK: '阻塞原因', SUBMIT: '成果说明' }
let generation = 0
let timer = 0
let requested = ''
onBeforeUnmount(() => {
  controller.abort()
  window.clearTimeout(timer)
  pending.clear()
})

function handleStatus(state: WorkStatus) {
  status.value = state
  statusError.value = ''
  const outdated = awaitingSource(props.item, state) ||
    (['CONFLICT', 'REVOKED'].includes(state.state) && workLocked(props.item, state, props.refreshedAt))
  if (outdated && requested !== state.id) {
    requested = state.id
    emit('refresh')
  }
  if (state.state === 'SENT' && state.version === edit.value?.version && state.action === edit.value?.action) {
    if (state.action === 'SUBMIT') ElMessage.success('成果已同步到 WeTask。')
    cancel()
  }
}
function schedule() {
  if (signal.aborted || !running.value || posting.value) return
  const delay = statusError.value ? 8000 : status.value?.state === 'UNCERTAIN' ? 5000 : 1800
  timer = window.setTimeout(() => document.hidden ? schedule() : void refresh(), delay)
}
async function refresh() {
  if (posting.value || signal.aborted) return
  window.clearTimeout(timer)
  const key = ++generation
  if (!workVersion(props.item)) {
    status.value = undefined
    checking.value = false
    return
  }
  checking.value = true
  try {
    const state = await request<WorkStatus>(root + '/status', { method: 'POST', body: JSON.stringify(workIdentity(props.item)), signal })
    if (signal.aborted || generation !== key) return
    handleStatus(state)
  } catch (e) {
    if (signal.aborted || generation !== key) return
    statusError.value = e instanceof Error ? e.message : '暂时无法核对 WeTask 状态。'
  } finally {
    if (key === generation) { checking.value = false; schedule() }
  }
}
watch([() => props.item.version, () => auto.value?.state], () => {
  status.value = undefined
  stopError.value = ''
  void refresh()
}, { immediate: true })
document.addEventListener('visibilitychange', () => { if (!document.hidden) void refresh() }, { signal })

async function control(action: 'stop' | 'retry') {
  const command = action === 'retry' ? retry.value : takeover.value
  if (stopping.value || !command || posting.value || signal.aborted || (action === 'retry' && scopeLocked.value)) return
  const error = action === 'retry' ? '暂时无法重新分配，请核对授权和工单状态。' : '暂时无法接管，请刷新工单后重试。'
  stopping.value = true
  stopError.value = ''
  try {
    const result = await request<{ ok: boolean }>(root + '/automation/' + action, {
      method: 'POST', body: JSON.stringify(command), signal,
    })
    if (!result.ok) throw new Error(error)
  } catch (e) {
    stopError.value = e instanceof Error ? e.message : error
  } finally {
    stopping.value = false
    if (!signal.aborted) emit('recheck')
  }
}

function approve(file: WorkArtifact) {
  if (locked.value || edit.value || !review.value || file.runId !== auto.value?.runId ||
      file.sessionId !== auto.value.sessionId || !actions.value.includes('SUBMIT')) return
  edit.value = { version: props.item.version, action: 'SUBMIT', note: '', artifact: file }
  void send()
}

function cancel() {
  edit.value = undefined
  issue.value = ''
  pending.clear()
}
function begin(action: WorkAction) {
  if (locked.value || !actions.value.includes(action)) return
  cancel()
  edit.value = { version: props.item.version, action, note: '', progress: props.item.progress ?? 0 }
  if (action === 'CLAIM' || action === 'RESUME') void send()
  else void nextTick(() => field.value?.focus())
}
function attach(file: WorkArtifact) {
  if (locked.value || stale.value || !actions.value.includes('SUBMIT') || edit.value?.file) return
  if (edit.value?.action !== 'SUBMIT') begin('SUBMIT')
  if (edit.value) { edit.value.artifact = file; issue.value = '' }
  void nextTick(() => field.value?.focus())
}
function pick() {
  const input = fileInput.value
  const file = input?.files?.[0]
  if (!input || !file) return
  input.value = ''
  if (locked.value || stale.value || edit.value?.action !== 'SUBMIT' || edit.value.artifact) return
  issue.value = workFileIssue(file)
  if (!issue.value) edit.value.file = file
}

async function send() {
  if (!edit.value || !command.value || locked.value || stale.value || signal.aborted) return
  ++generation
  window.clearTimeout(timer)
  checking.value = false
  posting.value = true
  issue.value = ''
  const file = edit.value.file
  const id = pending.id(command.value, file)
  try {
    const state = await request<WorkStatus>(root + workActionPath(command.value), {
      method: 'POST', body: workBody(command.value, id, file), signal,
    }, file || batch.value ? 120000 : 30000)
    if (signal.aborted) return
    pending.clear()
    handleStatus(state)
  } catch (e) {
    if (signal.aborted) return
    issue.value = e instanceof Error ? e.message : '提交失败，请核对同步状态后重试。'
    const code = (e as { status?: number })?.status
    if (code === 409 || code === 403) emit('refresh')
    posting.value = false
    await refresh()
    return
  } finally { posting.value = false }
  schedule()
}
</script>

<template>
  <el-drawer :model-value="true" title="WeTask 工单" class="tf-drawer" append-to-body size="min(550px, 100vw)"
    :close-on-click-modal="!edit && !inDesk" :close-on-press-escape="!posting && !inDesk"
    :show-close="!posting" :before-close="() => emit('close')">
    <div class="tf-form tf-stack ux-surface work-detail">
      <header>
        <p class="ux-caption">{{ item.tenantName }} / {{ item.projectName || item.projectKey }}</p>
        <h3 class="ux-section-title">{{ item.title }}</h3>
        <div class="tf-row">
          <span class="tf-chip">{{ item.status }}</span>
          <strong v-if="item.progress != null">{{ item.progress }}%</strong>
          <span v-if="item.priority">{{ item.priority }}</span>
          <time v-if="item.dueAt" :datetime="item.dueAt">{{ dateTime(item.dueAt) }} 截止</time>
        </div>
        <p v-if="item.description" class="tf-pre description" tabindex="0">{{ item.description }}</p>
      </header>
      <div class="tf-row tf-between">
        <span class="ux-caption">{{ item.externalId }}</span>
        <a v-if="href" :href="href" target="_blank" rel="noopener noreferrer" class="tf-link">查看原单<ExternalLink :size="14"/></a>
      </div>
      <p v-if="item.tenantId === 'personal'" class="ux-caption" role="status">
        这条待办来自你的个人 WeTask 账号。{{ href ? '可点「查看原单」处理。' : '请在 WeTask 中按工单编号处理。' }}
      </p>
      <p v-else-if="!workVersion(item)" class="tf-alert" role="status">当前连接未提供工单版本，请联系管理员升级 WeTask 适配器以启用处理和委派。</p>
      <template v-else>
        <div v-if="feedback || statusError || checking || !actions.length" class="tf-row">
          <p v-if="statusError" class="tf-error" role="alert">{{ statusError }}</p>
          <p v-else-if="feedback" class="tf-hint" role="status">{{ feedback }}</p>
          <p v-else-if="checking" role="status">正在核对同步状态…</p>
          <p v-else role="status">WeTask 暂未授权写入。可以先委派 AI 成员准备私有成果。</p>
          <button v-if="!running || statusError" type="button" class="tf-link" :disabled="posting || checking"
            @click="refresh(); emit('refresh')"><RefreshCw :size="14"/>刷新状态</button>
        </div>
        <section v-if="auto && !edit" class="tf-stack automation" aria-label="AI 自动分配状态">
          <div class="tf-row tf-between">
            <strong role="status">{{ automationLabel(auto) }}</strong>
            <button v-if="takeover" type="button" class="tf-link" :disabled="posting || stopping" @click="control('stop')">
              {{ stopping ? '正在接管…' : '改为手动处理' }}
            </button>
            <button v-if="retry && retryEnabled" type="button" class="tf-link" :disabled="locked || scopeLocked" @click="control('retry')">
              {{ stopping ? '正在重新分配…' : '重新自动分配' }}
            </button>
          </div>
          <p v-if="auto.reason">{{ auto.reason }}</p>
          <p v-if="desktopReminder" class="tf-alert">{{ desktopReminder }}</p>
          <p v-if="sources">{{ browserAction ? '本次操作' : '本次查询' }} · {{ sources }}</p>
          <p v-if="retry && !retryEnabled">请先在「我的待办 → AI 自动分配」开启本组织的自动分配。</p>
          <WeTaskScope v-else-if="retry && source && Array.isArray(source.tools)" inline :source="source"
            :disabled="locked || savingScope || loading" @saving="savingScope = $event" @editing="editingScope = $event"
            @recheck="emit('recheck')"/>
          <p v-if="stopError" class="tf-error" role="alert">{{ stopError }}</p>
          <WeTaskReview v-if="review" :key="JSON.stringify([item.version, auto.sessionId, auto.runId, auto.format, auto.formats])"
            :item="item" :disabled="locked" :can-submit="actions.includes('SUBMIT')"
            @approve="approve" @attach="attach" @recheck="emit('recheck')"/>
        </section>
        <div v-if="actions.length && !edit && !busy && !review" class="tf-row">
          <button v-for="(action, index) in actions" :key="action" type="button" class="tf-btn" :class="{ primary: !index }"
            :disabled="locked" @click="begin(action)">{{ workActions[action] }}</button>
        </div>
        <WeTaskCrew v-if="!busy && !review && (!edit || edit.action === 'SUBMIT' && !edit.file)" :key="item.version"
          :item="item" :project-id="projectId" :disabled="locked || !!stale || !!running" :can-submit="actions.includes('SUBMIT')"
          @dialog="inDesk = $event" @attach="attach" @refresh="emit('refresh')"/>
        <section v-if="edit && !running && auto?.state !== 'SUBMITTING'" class="tf-card tf-stack" :aria-label="workActions[edit.action]">
          <h3 class="ux-section-title">{{ workActions[edit.action] }}</h3>
          <div v-if="edit.action === 'PROGRESS'" class="tf-row">
            <label>进度百分比
              <input ref="field" v-model.number="edit.progress" class="tf-input progress" type="number" min="0" max="100" step="1"
                inputmode="numeric" :disabled="locked || stale">
            </label>
            <span>%</span>
          </div>
          <p v-if="edit.action === 'PROGRESS' && !command" class="tf-error" role="alert">请输入 0 到 100 的整数。</p>
          <label v-if="notes[edit.action]" class="tf-field">
            <span>{{ notes[edit.action] }}</span>
            <textarea :ref="node => { if (edit?.action !== 'PROGRESS') field = node as HTMLElement }"
              v-model="edit.note" :disabled="locked || stale" rows="4" maxlength="4000"
              :placeholder="edit.action === 'SUBMIT' ? '填写成果说明，或选用 AI 成果、本机文件。' : edit.action === 'BLOCK' ? '说明受阻原因与所需支持。' : '补充本次进展（可选）'"/>
          </label>
          <template v-if="edit.action === 'SUBMIT'">
            <div v-if="edit.artifact || edit.file" class="tf-row">
              <Paperclip :size="16"/>
              <span v-if="batch">AI 成果 · 共 {{ batch.length }} 份附件</span>
              <span v-else-if="edit.artifact">AI 成果 · {{ edit.artifact.name }} · 第 {{ edit.artifact.version }} 版</span>
              <span v-else>{{ edit.file?.name }}</span>
              <button v-if="!review" type="button" class="tf-link" :disabled="locked" @click="edit.file = edit.artifact = undefined">
                <X :size="14"/>移除附件
              </button>
            </div>
            <div v-else class="tf-row">
              <input ref="fileInput" type="file" hidden accept=".pdf,.docx,.xlsx,.pptx,.csv" @change="pick">
              <button type="button" class="tf-btn" :disabled="locked || stale" @click="fileInput?.click()"><Paperclip :size="15"/>选取本机文件</button>
              <span class="ux-caption">PDF、DOCX、XLSX、PPTX 或 CSV，限 20 MB。表格请使用不含公式、宏和外链的静态文件。</span>
            </div>
            <CrewArtifactList v-if="batch" :path="batchPath" :files="batch"/>
            <p class="tf-hint">提交后，工单可见者可在 WeTask 查看本次说明及{{ batch ? '全部 ' + batch.length + ' 份附件' : '所选文件' }}。请先核对内容。</p>
          </template>
          <p v-if="stale" role="alert" class="tf-alert">工单、委派状态或权限已更新。请复制需要保留的说明，再返回核对最新工单。</p>
          <div class="tf-row">
            <button type="button" class="tf-btn primary" :disabled="locked || !command || stale" @click="send">
              {{ posting ? '正在提交…' : batch ? '确认提交 ' + batch.length + ' 份附件到 WeTask' : labels[edit.action] }}
            </button>
            <button type="button" class="tf-btn" :disabled="posting" @click="cancel">{{ stale ? '返回' : '取消' }}</button>
          </div>
        </section>
        <p v-if="issue && !running" role="alert" class="tf-error">{{ issue }}</p>
      </template>
    </div>
  </el-drawer>
</template>

<style scoped>
.work-detail header { display: grid; grid-template-columns: minmax(0,1fr); gap: 8px; }
.work-detail .progress { width: 100px; margin-inline-start: 8px; }
.work-detail .automation { gap: 8px; }
.work-detail .description { max-height: 26dvh; overflow: auto; overscroll-behavior: contain; }
.work-detail :is(button, a, .description):focus-visible { outline: 2px solid var(--el-color-primary); outline-offset: 2px; }
.work-detail .tf-row > * { min-width: 0; max-width: 100%; }
</style>
