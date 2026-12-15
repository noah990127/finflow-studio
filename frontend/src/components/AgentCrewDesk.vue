<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, shallowRef } from 'vue'
import { Check, Copy, History, Play, Plus, Square, Trash2, X } from 'lucide-vue-next'
import { request } from '../api/client'
import { requestId } from '../teamops/api'
import type { Crew } from '../domain/agentCrew'
import { appendIssue, crewInputLimit, finalOutput, compareFigures, figureSummary, pendingCrewWrite, prepareCrewRun, runStatus, stageStatus,
  type CrewRun, type RunSummary } from '../domain/agentCrewRun'
import AgentCrewEditor from './AgentCrewEditor.vue'

const props = defineProps<{ sessionId: string; draft: string; hasAttachment: boolean; disabled: boolean }>()
const emit = defineEmits<{ append: [text: string]; close: [] }>()
// Parent keys this component by private conversation. Discard all local data on a switch.
const root = '/api/assistant/sessions/' + encodeURIComponent(props.sessionId) + '/crew-runs'
const pending = pendingCrewWrite(requestId)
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
const confirming = ref(false)
const copied = ref('')
const output = computed(() => finalOutput(run.value))
const review = computed(() => run.value && output.value ? compareFigures(run.value.input, output.value) : undefined)
const appendBlock = computed(() => appendIssue(props.draft, output.value))
const prepared = computed(() => prepareCrewRun(members.value, task.value))
const canStart = computed(() => prepared.value && !props.disabled && !posting.value && !loading.value)
let ticket = 0
let timer = 0
const dirty = ref(false)
const sourceDraft = ref('')
function useCurrentDraft() {
  task.value = sourceDraft.value = props.draft
  dirty.value = false
}

function reset() {
  ticket++
  window.clearTimeout(timer)
  loading.value = confirming.value = false
  copied.value = issue.value = ''
  return ticket
}
function dismiss() {
  reset()
  desk.value?.close()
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
  reset()
  if (!dirty.value) useCurrentDraft()
  if (!members.value.length) { editing.value = true; return }
  reveal('draft')
}
function choose(value: Crew[]) {
  members.value = value
  if (!value.length) { close(); return }
  compose()
}
function editorClosed() {
  if (!editing.value) return
  editing.value = false
  if (!desk.value?.open || (view.value === 'draft' && !members.value.length)) close()
}
function openMembers() {
  if (editing.value || desk.value?.open) return
  reset()
  editing.value = true
}
function openHistory() {
  if (editing.value || desk.value?.open) return
  summaries.value = []
  reveal('history')
  void history(true)
}
defineExpose({ openMembers, openHistory })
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
    if (initial && !list.length) editing.value = true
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
        run.value = data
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

async function act(action: 'start' | 'retry' | 'cancel' | 'delete') {
  const active = run.value
  if (posting.value || loading.value) return
  if (action === 'start' && !canStart.value) return
  if (action === 'retry' && (props.disabled || active?.status !== 'FAILED')) return
  if (action === 'cancel' && active?.status !== 'RUNNING') return
  if (action === 'delete' && (!active || active.status === 'RUNNING' || !confirming.value)) return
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
        void history()
      }
      return
    }
    const data = await request<CrewRun>(action === 'start' ? path : path + '/' + action, {
      method: 'POST', body: id ? JSON.stringify({ ...command, requestId: id }) : undefined,
    })
    if (id) pending.acknowledge(id)
    if (action === 'start') dirty.value = false
    if (seq === ticket) showRun(data)
  } catch (e) {
    if (seq !== ticket) return
    const status = (e as { status?: number })?.status
    if (status && status < 500 && id) pending.acknowledge(id)
    issue.value = errorMessage(e)
    if (action === 'cancel') schedule(active!.id, seq)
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
function append() {
  if (props.disabled || appendBlock.value) return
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
        <button v-else type="button" class="flat" :disabled="loading || posting" @click="compose">
          <Plus :size="16"/>新协作
        </button>
        <button type="button" class="flat" aria-label="关闭协作" @click="close"><X :size="18"/></button>
      </header>
      <div ref="pane" class="pane" tabindex="-1" :aria-busy="loading || posting">
        <template v-if="view === 'draft' && members.length">
          <div class="line">
            <h3 class="ux-section-title">按以下顺序协作</h3>
            <button type="button" class="flat" :disabled="posting || loading" @click="editing = true">更换成员</button>
          </div>
          <ol class="roles" aria-label="执行顺序">
            <li v-for="(member, index) in members" :key="index"><span>{{ index + 1 }}</span>{{ member.name }}</li>
          </ol>
          <div class="line">
            <label for="crew-task">协作任务</label>
            <span class="ux-caption" :class="{ danger: task.length > crewInputLimit }">{{ task.length }} / {{ crewInputLimit }}</span>
          </div>
          <textarea ref="taskBox" id="crew-task" v-model="task" :disabled="posting" rows="7"
            :maxlength="crewInputLimit" placeholder="写下要完成的工作，粘贴所需资料，说明希望得到的结果。"
            aria-describedby="crew-scope" @input="dirty = true"/>
          <p v-if="task.length > crewInputLimit" class="danger" role="alert">原草稿较长，请精简至 {{ crewInputLimit }} 字以内。原草稿保留不变。</p>
          <p v-if="task.includes('\0')" class="danger" role="alert">请移除内容中的空字符。</p>
          <div class="line" v-if="dirty && sourceDraft !== draft && draft">
            <span>已保留上次未提交的协作任务。</span>
            <button type="button" :disabled="posting" @click="useCurrentDraft">替换为当前个人草稿</button>
          </div>
          <p v-if="hasAttachment" class="notice">当前选中的资料不会自动带入，请将必要内容粘贴到上方。</p>
          <p id="crew-scope">服务器模型只接收本次任务文字、成员职责和前序结果。不会读取对话历史或附件、调用工具、发送消息或提交团队任务。</p>
        </template>
        <template v-else-if="view === 'history'">
          <h3 class="ux-section-title">本对话的协作记录</h3>
          <p v-if="!summaries.length && !issue && !loading">还没有协作记录。点「新协作」选择或创建助手。</p>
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
          <p v-if="run.status === 'RUNNING'">关闭后会在后台继续，可在本对话的「协作记录」查看。</p>
          <p v-if="run.status === 'FAILED'" class="danger" role="alert">{{ run.error || '本次未完成，请检查模型配置。' }}</p>
          <p v-if="run.status === 'FAILED'">继续时会保留已完成的结果。若成员已修改，请新建协作。</p>
          <details>
            <summary>查看原任务</summary>
            <p class="crew-result">{{ run.input }}</p>
          </details>
          <details v-for="(role, index) in run.crew.roles" :key="index" class="crew-stage">
            <summary>{{ index + 1 }}. {{ role.name }} · {{ stageStatus(run, index) }}</summary>
            <p class="instructions">{{ role.instructions }}</p>
            <p v-if="run.outputs[index]" class="crew-result">{{ run.outputs[index] }}</p>
          </details>
          <template v-if="output">
            <div class="line">
              <h4 class="ux-section-title">最终结果</h4>
              <button type="button" class="flat" @click="copy"><Copy :size="15"/>复制结果</button>
            </div>
            <div v-if="review && (review.added.length || review.omitted.length)" class="review" role="status">
              <p v-if="review.added.length">结果新增了 {{ figureSummary(review.added) }}，请核对单位或计算依据。</p>
              <p v-if="review.omitted.length">原任务中的 {{ figureSummary(review.omitted) }} 未在结果中列出，请核对是否需要保留。</p>
            </div>
            <p ref="resultText" class="crew-final crew-result" tabindex="0">{{ output }}</p>
            <p role="status" v-if="copied">{{ copied }}</p>
            <p>{{ appendBlock || '请核对结果。追加会保留原草稿，不会自动发送。' }}</p>
          </template>
        </article>
        <p role="status" v-if="loading">正在读取记录…</p>
      </div>
      <footer v-if="view !== 'history' || issue">
        <p v-if="issue" role="alert" class="danger">{{ issue }}</p>
        <p v-if="disabled && view !== 'history'">普通助手正在工作，结束后可以开始协作或追加结果。</p>
        <div v-if="view === 'draft'" class="actions">
          <button type="button" class="primary" :disabled="!canStart" @click="act('start')"><Play :size="15"/>开始协作</button>
        </div>
        <template v-else-if="view === 'run' && run">
          <div class="actions" v-if="run.status === 'RUNNING'">
            <button type="button" class="danger" :disabled="posting || loading" @click="act('cancel')"><Square :size="14"/>停止协作</button>
          </div>
          <template v-else-if="confirming">
            <p role="alert">删除这条协作记录及所有成员结果？此操作无法撤销。</p>
            <div class="actions">
              <button type="button" @click="confirming = false">取消</button>
              <button type="button" class="danger" @click="act('delete')">确认删除</button>
            </div>
          </template>
          <div v-else class="actions">
            <button type="button" class="flat danger remove" aria-label="删除记录" title="删除记录" :disabled="posting || loading" @click="confirming = true"><Trash2 :size="16"/></button>
            <button type="button" :disabled="posting || loading" @click="compose">新协作</button>
            <button v-if="run.status === 'FAILED'" type="button" class="primary" :disabled="posting || loading || disabled" @click="act('retry')">从失败处继续</button>
            <button v-if="output" type="button" class="primary" :disabled="posting || loading || disabled || !!appendBlock" @click="append">
              <Check :size="16"/>追加到个人草稿
            </button>
          </div>
        </template>
      </footer>
    </dialog>
    <AgentCrewEditor v-if="editing" :selected="members" @choose="choose" @updated="members = $event" @close="editorClosed"/>
  </Teleport>
</template>

<style scoped>
.crew-desk {
  padding: 0; width: min(620px, calc(100vw - 24px)); max-width: none;
  max-height: min(88dvh, 880px); border: 0; border-radius: 14px; background: white;
  box-shadow: 0 12px 52px #17263a33; overflow: hidden; overflow-wrap: anywhere;
}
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
