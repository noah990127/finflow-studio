<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { Bot, History } from 'lucide-vue-next'
import { request } from '../api/client'
import AgentCrewDesk from '../components/AgentCrewDesk.vue'
import type { CrewRun, RunSummary } from '../domain/agentCrewRun'
import type { WeTaskItem } from './weTaskInbox'
import { selectedArtifact, workIdentity, type WorkArtifact } from './weTaskWork'

type Session = {
  sessionId: string
  projectName: string
  latest?: RunSummary & { hasArtifact: boolean; taskVersion: number }
}
const props = defineProps<{ item: WeTaskItem; projectId?: string; disabled: boolean; canSubmit: boolean }>()
const emit = defineEmits<{ dialog: [open: boolean]; attach: [artifact: WorkArtifact]; refresh: [] }>()
const endpoint = '/api/assistant/wetask-crew-session'
const session = shallowRef<Session>()
const desk = ref<InstanceType<typeof AgentCrewDesk>>()
const opening = ref(false)
const opened = ref(false)
const issue = ref('')
const latest = computed(() => session.value?.latest)
const label = computed(() => {
  const run = latest.value
  if (!run) return ''
  if (run.status === 'RUNNING') return 'AI 成员执行中 · ' + run.completed + '/' + run.total
  if (run.status === 'FAILED') return '查看未完成的协作'
  return run.hasArtifact ? '查看 AI 成果' : '查看最近协作'
})
const controller = new AbortController()
const { signal } = controller
let sequence = 0
let timer = 0
onBeforeUnmount(() => {
  controller.abort()
  window.clearTimeout(timer)
  if (opened.value) emit('dialog', false)
})
function failure(error: unknown) {
  const code = (error as {status?: number})?.status
  if (code && [401,403,404].includes(code)) session.value = undefined
  if (code === 409) emit('refresh')
  issue.value = error instanceof Error ? error.message : '暂时无法读取协作，请刷新后重试。'
}
function poll() {
  if (signal.aborted || opened.value || latest.value?.status !== 'RUNNING') return
  timer = window.setTimeout(() => document.hidden ? poll() : void read(), issue.value ? 8000 : 3000)
}
async function read() {
  if (signal.aborted || opened.value || opening.value) return
  const ticket = ++sequence
  window.clearTimeout(timer)
  const params = new URLSearchParams({ ...workIdentity(props.item), version: String(props.item.version) })
  try {
    const result = await request<Session>(endpoint + '?' + params, { signal, cache: 'no-store' })
    if (signal.aborted || ticket !== sequence) return
    session.value = result
    issue.value = ''
  } catch (e) {
    if (!signal.aborted && ticket === sequence) failure(e)
  } finally { if (ticket === sequence) poll() }
}
watch(() => props.item.version, read, { immediate: true })
document.addEventListener('visibilitychange', () => { if (!document.hidden) void read() }, { signal })

async function show(which: 'new' | 'latest' | 'history') {
  if (opening.value || opened.value || props.disabled) return
  opening.value = true
  const version = props.item.version
  ++sequence
  window.clearTimeout(timer)
  try {
    if (which === 'new') {
      const body = { ...workIdentity(props.item), version, projectId: props.projectId || undefined }
      const result = await request<Session>(endpoint, { method: 'POST', body: JSON.stringify(body), signal })
      if (signal.aborted) return
      session.value = result
    }
    await nextTick()
    if (signal.aborted || props.disabled) return
    if (version !== props.item.version || !desk.value) throw new Error('工单已变化，请核对后重新委派。')
    issue.value = ''
    opened.value = true
    emit('dialog', true)
    if (which === 'history') desk.value.openHistory()
    else if (latest.value && (which === 'latest' || latest.value.status === 'RUNNING')) desk.value.openRun(latest.value.id)
    else desk.value.openMembers()
  } catch (e) {
    if (signal.aborted) return
    if (opened.value) { opened.value = false; emit('dialog', false) }
    failure(e)
  } finally {
    opening.value = false
    poll()
  }
}
function close() {
  opened.value = false
  emit('dialog', false)
  void read()
}
function select(run: CrewRun) {
  if (props.disabled || !props.canSubmit) return
  const artifact = selectedArtifact(session.value?.sessionId ?? '', run)
  if (artifact) emit('attach', artifact)
}
</script>

<template>
  <div class="tf-row">
    <button v-if="latest" type="button" class="tf-link" :disabled="opening || disabled" :title="latest.name" @click="show('latest')">
      <Bot :size="16"/>{{ label }}
    </button>
    <button v-if="latest?.status !== 'RUNNING'" type="button" class="tf-link" :disabled="opening || disabled" @click="show('new')">
      <Bot v-if="!latest" :size="16"/>{{ opening ? '正在打开…' : '委派 AI 成员' }}
    </button>
    <button v-if="latest" type="button" class="tf-link" :disabled="opening || disabled" @click="show('history')">
      <History :size="15"/>协作记录
    </button>
    <p v-if="issue" class="tf-error" role="alert">{{ issue }} <button type="button" class="tf-link" @click="read">刷新委派状态</button></p>
    <AgentCrewDesk v-if="session?.sessionId" ref="desk" :key="session.sessionId" :session-id="session.sessionId"
      :project-name="session.projectName" :has-attachment="false" :disabled="disabled"
      :wetask="{ tenantId: item.tenantId, title: item.title, description: item.description, version: item.version, canSubmit }"
      draft="请按这张工单的要求完成工作，生成可核对的交付成果，标明依据和需要确认的事项。"
      @select-artifact="select" @close="close"/>
  </div>
</template>
