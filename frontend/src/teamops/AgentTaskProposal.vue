<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import type { TaskProposal } from './teamAgent'
import type { TaskDetail } from './types'
import { get, write } from './api'
import { actionLabels, actionBody, message, newAction } from './formSupport'
import { statusLabels } from './labels'
import './forms.css'

const props = defineProps<{ tenant: string; card: TaskProposal; owner: string; locked: boolean }>()
const emit = defineEmits<{ changed: []; open: [id: string]; busy: [value: boolean] }>()
const { card, tenant } = props
const { action, note, progress, nextStep } = card.draft
const fields = ref({ ...newAction(card.currentProgress), note: action === 'BLOCK' ? '' : note,
  reason: action === 'BLOCK' ? note : '', nextStep })
const percent = ref<number | ''>(progress ?? '')
const waiting = ref(false)
const receipt = ref('')
const error = ref('')
const stale = ref(false)
const disabled = computed(() => waiting.value || props.locked || stale.value)
const lowering = computed(() => action === 'PROGRESS' && percent.value !== '' && percent.value < card.currentProgress)
watch(lowering, active => { if (!active && action === 'PROGRESS') fields.value.reason = '' })
const label = computed(() => actionLabels[action])
let closed = false
onBeforeUnmount(() => { closed = true })

async function confirm() {
  if (receipt.value || disabled.value) return
  const path = '/tasks/' + encodeURIComponent(card.taskId)
  waiting.value = true
  emit('busy',true)
  error.value = ''
  try {
    if (action === 'PROGRESS' && percent.value === '') throw new Error('请填写实际进度。')
    const { task } = await get<TaskDetail>(tenant, path)
    if (closed) return
    if (task.id !== card.taskId || task.version !== card.version || task.owner !== card.owner ||
        task.status !== card.status || task.title !== card.title || !task.actions.includes(action)) {
      stale.value = true
      throw new Error('任务或权限已变化。本次没有提交，请打开任务核对最新情况。')
    }
    const body = actionBody(action, task, { ...fields.value, progress: Number(percent.value) })
    const result = await write<TaskDetail>(tenant, path + '/actions', body)
    if (result.task.id !== task.id) throw new Error('未收到对应任务的回执，请打开任务核对。')
    receipt.value = action === 'REMIND' ? '催办已写入负责人工作台，尚未确认已读' : action === 'GUIDANCE' ? '协调意见已写入负责人工作台，尚未确认已读'
      : '已提交 · ' + (statusLabels[result.task.status] || result.task.status) + ' · ' + result.task.progress + '%'
    emit('changed')
  } catch (e) {
    error.value = message(e)
  } finally {
    waiting.value = false
    if (!closed) emit('busy',false)
  }
}
</script>

<template>
  <section class="proposal ux-surface tf-form tf-stack" :aria-label="label" :aria-busy="waiting">
    <header>
      <strong>{{ label }}</strong>
      <button type="button" class="team-link" :disabled="waiting" @click="emit('open',card.taskId)">{{ card.title }}</button>
    </header>
    <p v-if="receipt" role="status">{{ receipt }}</p>
    <template v-else>
      <p class="ux-caption">{{ owner }} · {{ statusLabels[card.status] || card.status }} · 当前进度 {{ card.currentProgress }}%</p>
      <label v-if="action === 'PROGRESS'" class="tf-field">实际进度（%）
        <input v-model.number="percent" type="number" min="0" max="100" step="1" :disabled="disabled"/>
      </label>
      <label v-if="lowering" class="tf-field">下调原因（仅负责人可调整）
        <textarea v-model="fields.reason" maxlength="2000" :disabled="disabled" rows="2"/>
      </label>
      <label v-if="action === 'BLOCK'" class="tf-field">阻塞原因
        <textarea v-model="fields.reason" maxlength="1200" :disabled="disabled" rows="2"/>
      </label>
      <label v-if="['PROGRESS','SUBMIT','GUIDANCE'].includes(action)" class="tf-field">
        {{ action === 'GUIDANCE' ? '发给负责人的协调意见' : '本次完成情况' }}
        <textarea v-model="fields.note" maxlength="1200" :disabled="disabled" rows="2"/>
      </label>
      <label v-if="action === 'PROGRESS'" class="tf-field">下一步（选填）
        <input v-model="fields.nextStep" maxlength="400" :disabled="disabled"/>
      </label>
      <template v-if="action === 'SUBMIT'">
        <label class="tf-field">成果链接<input v-model="fields.evidenceUrl" :disabled="disabled" maxlength="1800"/></label>
        <label v-if="!fields.evidenceUrl.trim()" class="tf-field">无需链接的原因（也可打开任务添加附件）
          <input v-model="fields.noEvidenceReason" :disabled="disabled" maxlength="500"/>
        </label>
      </template>
      <p v-if="error" role="alert" class="tf-error">{{ error }}</p>
      <footer class="tf-row">
        <button type="button" class="tf-btn primary" :disabled="disabled" @click="confirm">{{ waiting ? '正在核对并提交…' : '确认' + label }}</button>
        <button type="button" class="tf-link" :disabled="waiting || locked" @click="receipt = '已跳过，没有提交。'">跳过</button>
      </footer>
    </template>
  </section>
</template>

<style scoped>
.proposal { padding: 12px; margin: 8px 0; min-width: 0; border: 1px solid var(--line,#dce3ef); border-radius: 10px; overflow-wrap: anywhere }
.proposal header { display: flex; align-items: center; gap: 4px 12px; flex-wrap: wrap }
.proposal .team-link { min-height: 36px; max-width: 100%; text-align: left; white-space: normal; overflow-wrap: anywhere }
.proposal p { margin: 0 }
</style>
