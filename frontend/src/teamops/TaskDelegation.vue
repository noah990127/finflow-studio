<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { BellOff, Bot, History } from 'lucide-vue-next'
import AgentCrewDesk from '../components/AgentCrewDesk.vue'
import { request } from '../api/client'
import { message } from './formSupport'
import { delegationLabel, dismissRequest, mayDelegate, sessionRequest, type DelegationSession } from './taskDelegation'
import type { Activity, Task } from './types'
import HandoffPassages from './HandoffPassages.vue'

// Keyed by account, tenant and task. Version changes update this component in place.
const props = defineProps<{
  tenant: string; actor: string; task: Task; revision: number; projectId?: string; deliveryBlock?: string; disabled: boolean; history:Activity[]
}>()
const emit = defineEmits<{ dialog: [open: boolean]; refresh: []; changed: []; running: [value: boolean]; attention: [value: boolean] }>()
const base = '/api/assistant/task-crew-session'
const query = new URLSearchParams({ tenantId: props.tenant, taskId: props.task.id })
const desk = ref<InstanceType<typeof AgentCrewDesk>>()
const resultButton = ref<HTMLButtonElement>()
const session = shallowRef<DelegationSession>()
const latest = computed(() => session.value?.latest)
const automatic = computed(() => session.value?.automatic?.version === props.task.version ? session.value.automatic : undefined)
const label = computed(() => latest.value && delegationLabel(latest.value, props.task.version))
const dismissal = computed(() => dismissRequest(props.tenant, props.task, props.actor, latest.value))
const dismissed = ref('')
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
  emit('running', false)
  emit('attention', false)
})

function failure(error: unknown) {
  if ([401,403,404].includes((error as { status?: number })?.status ?? 0)) session.value = undefined
  issue.value = message(error)
}

function poll() {
  // Other tabs can dismiss a reminder or finish a private run without editing the task.
  if (signal.aborted || opened || (!session.value?.sessionId && !automatic.value?.pending)) return
  const delay = latest.value?.status === 'RUNNING' || automatic.value?.pending ? (issue.value ? 8000 : 3000) : 30000
  timer = window.setTimeout(() => document.hidden ? poll() : void read(), delay)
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
watch([() => props.task.version, () => props.revision], read, { immediate: true })
watch(() => !!dismissal.value, attention => emit('attention', attention))
watch(() => latest.value?.status === 'RUNNING', running => emit('running', running))
document.addEventListener('visibilitychange', () => { if (!document.hidden) void read() }, { signal })

async function dismiss() {
  const command = dismissal.value
  if (!command || opening.value || props.disabled || opened) return
  ++sequence
  window.clearTimeout(timer)
  opening.value = true
  try {
    const result = await request<DelegationSession>(base + '/dismiss', {
      method: 'POST', body: JSON.stringify(command), signal,
    })
    if (signal.aborted) return
    session.value = result
    dismissed.value = command.runId
    issue.value = ''
    emit('changed')
    void nextTick(() => resultButton.value?.focus({ preventScroll: true }))
  } catch (e) {
    if (!signal.aborted) {
      failure(e)
      emit('refresh')
    }
  } finally {
    opening.value = false
    poll()
  }
}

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
  <button v-if="latest" ref="resultButton" :class="dismissal ? 'tf-btn primary' : 'tf-link'" type="button"
    aria-label="查看 AI 成员委派结果" :aria-description="label"
    :title="latest.name" :disabled="disabled || opening" @click="show('latest')">
    <Bot :size="16"/>{{ label }}
  </button>
  <button v-if="dismissal" class="tf-link reminder" type="button" aria-label="从待处理移除"
    title="从待处理移除本次提醒，保留委派记录和成果" :disabled="disabled || opening" @click="dismiss">
    <BellOff :size="16"/>
  </button>
  <span v-else-if="latest?.attentionDismissed && latest.id === dismissed" class="ux-caption" role="status">已移除提醒，保留委派记录</span>
  <span v-if="allowed && automatic" class="ux-caption" role="status">
    AI 自动准备 · {{ automatic.reason }}{{ automatic.pending ? '，手动委派将接管本单' : '' }}
  </span>
  <button v-if="allowed && latest?.status !== 'RUNNING'" class="tf-link" type="button"
    :disabled="disabled || opening" aria-label="委派 AI 成员" title="选择 AI 成员，确认后开始协作" @click="show('new')">
    <Bot v-if="!latest" :size="16"/>{{ opening ? '正在打开…' : '@AI 成员' }}
  </button>
  <button v-if="latest" class="tf-link" type="button" aria-label="AI 成员委派记录"
    title="AI 成员委派记录" :disabled="disabled || opening" @click="show('history')">
    <History :size="15"/>委派记录
  </button>
  <span v-if="issue" class="tf-error" role="alert">
    {{ issue }} <button type="button" class="tf-link" :disabled="opening || disabled" @click="read">刷新委派状态</button>
  </span>
  <AgentCrewDesk v-if="session?.sessionId" ref="desk" :key="session.sessionId" :session-id="session.sessionId"
    :project-name="session.projectName" :quick-prepare="task.status === 'IN_PROGRESS' && latest?.status !== 'RUNNING'"
    :target="target" :description="task.description" :criteria="task.criteria" :delivery-block="deliveryBlock" :has-attachment="false" :disabled="disabled || !allowed"
    draft="按验收标准逐项写明交付内容、依据和缺口。没有证据的部分标为待确认，不要代替验收人判定通过。"
    @change="emit('refresh')" @close="close">
    <template #task-passages="{text,limit,blocked,insert}">
      <HandoffPassages v-if="allowed && !blocked" :actor="actor" :task="task" :history="history" action="AI_FOLLOW_UP"
        :disabled="disabled || blocked" :text="text" :limit="limit" @insert="insert"/>
    </template>
  </AgentCrewDesk>
</template>

<style scoped>
.tf-link.reminder { min-width: 36px; }
button:focus-visible { outline: 2px solid #215fc8; outline-offset: 2px; }
</style>
