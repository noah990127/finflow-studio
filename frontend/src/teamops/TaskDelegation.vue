<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { Bot, History } from 'lucide-vue-next'
import AgentCrewDesk from '../components/AgentCrewDesk.vue'
import { request } from '../api/client'
import { message } from './formSupport'
import { delegationLabel, mayDelegate, sessionRequest, type DelegationSession } from './taskDelegation'
import type { Task } from './types'

// Keyed by account, tenant and task. Version changes update this component in place.
const props = defineProps<{
  tenant: string; actor: string; task: Task; projectId?: string; deliveryBlock?: string; disabled: boolean
}>()
const emit = defineEmits<{ dialog: [open: boolean]; refresh: [] }>()
const base = '/api/assistant/task-crew-session'
const query = new URLSearchParams({ tenantId: props.tenant, taskId: props.task.id })
const desk = ref<InstanceType<typeof AgentCrewDesk>>()
const session = shallowRef<DelegationSession>()
const latest = computed(() => session.value?.latest)
const allowed = computed(() => mayDelegate(props.task, props.actor))
const target = computed(() => ({ ...sessionRequest(props.tenant, props.task), title: props.task.title }))
const opening = ref(false)
const issue = ref('')
let opened = false
let timer = 0
let sequence = 0
const controller = new AbortController()
const { signal } = controller
onBeforeUnmount(() => {
  controller.abort()
  window.clearTimeout(timer)
  if (opened) emit('dialog', false)
})

function failure(error: unknown) {
  if ([401,403,404].includes((error as { status?: number })?.status ?? 0)) session.value = undefined
  issue.value = message(error)
}

function poll() {
  if (!signal.aborted && !opened && latest.value?.status === 'RUNNING')
    timer = window.setTimeout(() => document.hidden ? poll() : void read(), issue.value ? 8000 : 3000)
}
async function read() {
  if (opening.value || opened || signal.aborted) return
  const ticket = ++sequence
  window.clearTimeout(timer)
  try {
    const result = await request<DelegationSession>(base + '?' + query, { signal, cache: 'no-store' })
    if (ticket !== sequence || signal.aborted) return
    session.value = result
    issue.value = ''
  } catch (e) {
    if (ticket === sequence && !signal.aborted) failure(e)
  } finally {
    if (ticket === sequence) poll()
  }
}
watch(() => props.task.version, read, { immediate: true })

function close() {
  opened = false
  emit('dialog', false)
  emit('refresh')
  void read()
}

async function show(view: 'new' | 'latest' | 'history') {
  if (opening.value || props.disabled || opened || (view === 'new' && !allowed.value)) return
  ++sequence
  window.clearTimeout(timer)
  opening.value = true
  const selected = sessionRequest(props.tenant, props.task, props.projectId)
  try {
    if (view === 'new') {
      // Recheck the latest assignment and reuse its private session even across tabs.
      const result = await request<DelegationSession>(base, {
        method: 'POST', body: JSON.stringify(selected), signal,
      })
      if (signal.aborted) return
      session.value = result
      if (result.latest?.status === 'RUNNING') view = 'latest'
      else if (props.task.version !== selected.version || !allowed.value)
        throw new Error('任务有更新，请核对后再委派。')
    }
    await nextTick()
    if (signal.aborted) return
    if (!session.value?.sessionId || !desk.value) throw new Error('暂时无法打开委派记录，请刷新重试。')
    issue.value = ''
    opened = true
    emit('dialog', true)
    if (view === 'new') desk.value.openMembers()
    else if (view === 'latest' && latest.value) desk.value.openRun(latest.value.id)
    else desk.value.openHistory()
  } catch (e) {
    if (!signal.aborted) {
      if (opened) { opened = false; emit('dialog', false) }
      failure(e)
      emit('refresh')
    }
  } finally {
    opening.value = false
    poll()
  }
}
</script>

<template>
  <button v-if="latest" class="tf-link" type="button" aria-label="查看 AI 成员委派结果"
    :title="latest.name" :disabled="disabled || opening" @click="show('latest')">
    <Bot :size="16"/>{{ delegationLabel(latest, task.version) }}
  </button>
  <button v-if="allowed && latest?.status !== 'RUNNING'" class="tf-link" type="button"
    :disabled="disabled || opening" aria-label="委派 AI 成员" @click="show('new')">
    <Bot v-if="!latest" :size="16"/>{{ opening ? '正在打开…' : '委派 AI 成员' }}
  </button>
  <button v-if="latest" class="tf-link" type="button" aria-label="AI 成员委派记录"
    title="AI 成员委派记录" :disabled="disabled || opening" @click="show('history')">
    <History :size="15"/>委派记录
  </button>
  <span v-if="issue" class="tf-error" role="alert">
    {{ issue }} <button type="button" class="tf-link" :disabled="opening || disabled" @click="read">刷新委派状态</button>
  </span>
  <AgentCrewDesk v-if="session?.sessionId" ref="desk" :key="session.sessionId" :session-id="session.sessionId"
    :project-name="session.projectName"
    :target="target" :delivery-block="deliveryBlock" :has-attachment="false" :disabled="disabled || !allowed"
    draft="请根据任务要求和验收标准完成工作，标注需要核对的信息。"
    @change="emit('refresh')" @close="close" />
</template>
