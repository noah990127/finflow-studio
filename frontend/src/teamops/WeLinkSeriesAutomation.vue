<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { write } from './api'
import { message } from './formSupport'
import { dateTime } from './labels'
import {
  automationCommand, seriesDraft, seriesGrant, seriesResult,
  type DesktopDevice, type MeetingBinding, type SeriesSettings,
} from './welink'

const props = defineProps<{
  tenant: string; binding: MeetingBinding; device?: DesktopDevice; disabled?: boolean
}>()
const emit = defineEmits<{ refresh: []; meeting: [id: string] }>()
const rule = computed(() => seriesGrant(props.device, props.binding))
const draft = ref<SeriesSettings>()
const savedVersion = ref(-1)
const busy = ref(false)
const awaitingVersion = ref<number>()
const locked = computed(() => busy.value || props.disabled || rule.value?.version === awaitingVersion.value)
const issue = ref('')
const changed = computed(() => {
  const current = rule.value, edited = draft.value
  return current && edited && (current.allowModel !== edited.allowModel || current.autoAssign !== edited.autoAssign
    || (edited.autoAssign && (current.days !== edited.days || current.criteria !== edited.criteria.trim())))
})

// The parent's status polling should update progress without resetting a form in progress.
watch(() => [props.binding.id, rule.value?.version, rule.value?.assignmentAvailable].join('/'), () => {
  const current = rule.value
  draft.value = current && seriesDraft(current)
  savedVersion.value = current?.version ?? -1
  if (current?.version !== awaitingVersion.value) awaitingVersion.value = undefined
  issue.value = ''
}, { immediate: true })

async function save(enabled: boolean) {
  if (locked.value || !draft.value || !rule.value) return
  const item = props.binding
  busy.value = true
  issue.value = ''
  try {
    const command = automationCommand(props.device, item, savedVersion.value, enabled, draft.value)
    const path = '/devices/' + encodeURIComponent(item.deviceId) + '/bindings/' + encodeURIComponent(item.id)
    await write(props.tenant, path + '/automation', command)
    if (savedVersion.value === command.version) awaitingVersion.value = command.version
  } catch (error) {
    issue.value = message(error)
  } finally {
    busy.value = false
    emit('refresh')
  }
}
</script>

<template>
  <details v-if="rule && draft" class="series-automation">
    <summary>
      会后自动处理
      <span class="tf-chip" :class="{ done: rule.enabled }">
        {{ rule.enabled ? (rule.autoAssign && rule.assignmentAvailable ? '已开启 · 自动派单' : '已开启') : (rule.version ? '已暂停' : '手动') }}
      </span>
    </summary>
    <div class="tf-stack">
      <p v-if="awaitingVersion !== undefined" role="status">正在刷新授权状态…
        <button type="button" class="tf-link" :disabled="disabled" @click="emit('refresh')">重新读取</button>
      </p>
      <div v-if="seriesResult(rule)" class="tf-row series-result" role="status">
        <span>{{ seriesResult(rule) }}</span>
        <span v-if="rule.lastAt" class="ux-caption">{{ dateTime(rule.lastAt) }}</span>
        <button v-if="rule.meetingId" class="tf-link" type="button" :disabled="locked"
          @click="emit('meeting', rule.meetingId)">打开纪要</button>
      </div>
      <template v-if="rule.enabled">
        <p class="ux-caption">
          {{ dateTime(rule.since) }} 起生效 · {{ rule.lastCheckAt ? '助手最近检查 ' + dateTime(rule.lastCheckAt) : '等待助手首次检查' }}
        </p>
        <p v-if="!device?.online" class="tf-alert">执行电脑离线，请登录电脑并确认桌面助手已启动。上线后可补查最近三天。</p>
        <p v-else-if="!rule.lastCheckAt" class="tf-meta">请保持桌面助手在线。若几分钟后仍无检查记录，请更新助手。</p>
      </template>
      <p>开启或更新后，仅处理之后召开的本系列会议，单独绑定的场次除外。执行电脑在线且最终转写就绪后，助手自动导入转写，生成私密纪要和行动项。</p>
      <label class="tf-check">
        <input v-model="draft.allowModel" type="checkbox" :disabled="locked"/>允许组织模型整理纪要
      </label>
      <label class="tf-check">
        <input v-model="draft.autoAssign" type="checkbox" :disabled="locked || !rule.assignmentAvailable"/>
        自动派发主持人明确交办的任务
      </label>
      <p v-if="!rule.assignmentAvailable" class="tf-meta">请管理员配置可信签名后再启用派单。仍可自动生成纪要。</p>
      <template v-if="draft.autoAssign">
        <p class="tf-hint">核实你是主持人且明确交办后，任务会附上对应发言片段，进入该参会人的待办，由你验收。身份或负责人不明确时，留在纪要中供你核对。</p>
        <label class="tf-field">
          <span>未指定期限时，会议后几天截止（1 至 30 天）</span>
          <input v-model.number="draft.days" type="number" min="1" max="30" step="1" :disabled="locked"/>
        </label>
        <label class="tf-field">
          <span>默认验收标准</span>
          <textarea v-model="draft.criteria" rows="2" maxlength="240" :disabled="locked"/>
        </label>
      </template>
      <p v-if="!rule.enabled || changed" class="tf-meta">确认已获得本系列的转写处理授权后再保存。纪要发布仍需本人确认。</p>
      <p v-if="issue" class="tf-error" role="alert">{{ issue }}</p>
      <div class="tf-buttons">
        <button v-if="rule.enabled" type="button" class="tf-btn" :disabled="locked"
          @click="save(false)">暂停自动处理</button>
        <button v-if="!rule.enabled || changed" type="button" class="tf-btn primary" :disabled="locked"
          @click="save(true)">{{ rule.enabled ? '保存设置' : '授权并开启' }}</button>
      </div>
    </div>
  </details>
</template>

<style scoped>
.series-automation { min-width: 0; flex-basis: 100%; }
.series-automation > summary { line-height: 1.5; padding-block: 7px; min-height: 36px; }
.series-automation .tf-chip { display: inline-block; margin-inline-start: 4px; }
.series-automation .tf-stack { gap: 8px; }
.series-automation .tf-check { cursor: pointer; min-height: 36px; }
.series-automation :is(summary, input, button, textarea):focus-visible { outline: 2px solid var(--el-color-primary); outline-offset: 2px; }
</style>
