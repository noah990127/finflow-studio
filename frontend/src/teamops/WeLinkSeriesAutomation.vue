<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { get, write } from './api'
import { message } from './formSupport'
import { dateTime, statusLabels } from './labels'
import { useAutomaticWeTask } from './useWeTaskWorkspace'
import {
  automationCommand, seriesDraft, seriesGrant, seriesResult,
  type DesktopDevice, type MeetingBinding, type SeriesSettings, type SeriesHistory,
} from './welink'

const props = defineProps<{
  tenant: string; binding: MeetingBinding; device?: DesktopDevice; disabled?: boolean; before?: string; upcoming?: boolean
}>()
const emit = defineEmits<{ refresh: []; meeting: [id: string] }>()
const rule = computed(() => seriesGrant(props.device, props.binding))
const draft = ref<SeriesSettings>()
const automatic = useAutomaticWeTask(props.tenant, () => draft.value?.autoAssign ? props.binding.projectId : '')
const savedVersion = ref(-1)
const busy = ref(false)
const awaitingVersion = ref<number>()
const locked = computed(() => busy.value || props.disabled || rule.value?.version === awaitingVersion.value)
const issue = ref('')
const changed = computed(() => {
  const current = rule.value, edited = draft.value
  return current && edited && (!!current.recover !== edited.recover || current.allowModel !== edited.allowModel || current.autoAssign !== edited.autoAssign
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

const historyOpen = ref(false)
type Recap = { meetingId: string; heldAt: string; pending: number; more: boolean; items: {
  id: string; title: string; owner: string; status: string; progress: number; dueAt?: string; updatedAt: string; version: number
}[] }
const recap = ref<Recap>()
const reviewing = ref(false)
const recapError = ref('')
const taskLink = (task: string) => '#/team?' + new URLSearchParams({ tenant: props.tenant, task })
const preview = ref('')
let recapRequest = 0
function closeRecap() {
  recapRequest++
  recap.value = undefined
  preview.value = ''
  reviewing.value = false
  recapError.value = ''
}
watch(() => [props.tenant, props.binding.id, props.binding.deviceId, props.before, rule.value?.version,
  rule.value?.meetingId].join('/'), closeRecap)
watch(() => [props.tenant, props.binding.id, props.binding.deviceId, props.before, rule.value?.version,
  rule.value?.meetingId, props.upcoming].join('/'), () => {
  if (recap.value || reviewing.value) return
  preview.value = ''
  if (props.upcoming && props.before && rule.value?.enabled && rule.value.lastState) void readRecap(true)
}, { immediate: true })
async function readRecap(countOnly = false) {
  closeRecap()
  reviewing.value = true
  const request = recapRequest
  const binding = props.binding
  try {
    const response = await get<Recap>(props.tenant, '/devices/' + encodeURIComponent(binding.deviceId)
      + '/bindings/' + encodeURIComponent(binding.id) + '/recap', { before: props.before || '' })
    if (request !== recapRequest) return
    if (!countOnly) recap.value = response
    else if (props.upcoming && response.meetingId) {
      preview.value = '会前提醒 · 上场未结 ' + response.items.length + (response.more ? '+' : '')
        + ' 项' + (response.pending ? '，另有 ' + response.pending + ' 条建议待核对' : '')
    }
  } catch (error) {
    if (!countOnly && request === recapRequest) recapError.value = message(error)
  } finally {
    if (request === recapRequest) reviewing.value = false
  }
}
const historyPage = ref(1)
const history = ref<SeriesHistory>()
const historyIssue = ref('')
const reading = ref(false)
let sequence = 0
function closeHistory() {
  sequence++
  reading.value = historyOpen.value = false
  history.value = undefined
}
watch(() => [props.tenant, props.binding.id, props.binding.deviceId, rule.value?.version].join('/'), closeHistory)
watch(() => [rule.value?.lastAt, rule.value?.lastState].join('/'), () => {
  if (historyOpen.value) void readHistory(historyPage.value)
})
async function readHistory(page: number) {
  const n = ++sequence
  const item = props.binding
  const path = '/devices/' + encodeURIComponent(item.deviceId) + '/bindings/' + encodeURIComponent(item.id)
  historyPage.value = page
  historyOpen.value = reading.value = true
  historyIssue.value = ''
  history.value = undefined
  try {
    const result = await get<SeriesHistory>(props.tenant, path + '/history', { page })
    if (n === sequence) history.value = result
  } catch (error) {
    if (n === sequence) historyIssue.value = message(error)
  } finally {
    if (n === sequence) reading.value = false
  }
}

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
  <div v-if="rule?.lastState" class="tf-field series-recap">
    <p v-if="preview" class="tf-meta" role="status">{{ preview }}</p>
    <div class="tf-row">
      <button type="button" class="tf-link" :disabled="reviewing || disabled" :aria-expanded="!!recap"
        @click="recap ? closeRecap() : readRecap()">{{ recap ? '收起上场回顾' : '回顾上场行动项' }}</button>
      <button v-if="recap" type="button" class="tf-link" :disabled="disabled" @click="readRecap()">刷新进展</button>
    </div>
    <p v-if="reviewing" role="status">正在核对上场任务…</p>
    <p v-else-if="recapError" role="alert" class="tf-error">{{ recapError }}</p>
    <template v-else-if="recap">
      <p v-if="!recap.meetingId" class="tf-meta">此前没有本绑定成功导入的场次。</p>
      <template v-else>
        <div class="tf-row">
          <strong>{{ dateTime(recap.heldAt) }} · 未结 {{ recap.items.length }}{{ recap.more ? '+' : '' }} 项</strong>
          <button type="button" class="tf-link" :disabled="disabled" @click="emit('meeting', recap.meetingId)">查看上场纪要</button>
        </div>
        <p v-if="recap.pending" class="tf-meta">另有 {{ recap.pending }} 条建议尚未关联任务，请打开纪要核对。</p>
        <article v-for="item in recap.items" :key="item.id">
          <a :href="taskLink(item.id)">{{ item.title }}</a>
          <p>{{ item.owner || '待分派' }} · {{ statusLabels[item.status] || item.status }} · {{ item.progress }}%</p>
          <p class="ux-caption">截止 {{ dateTime(item.dueAt) }} · 更新 {{ dateTime(item.updatedAt) }} · v{{ item.version }}</p>
        </article>
        <p v-if="recap.more" class="tf-meta">按截止时间显示前 100 项，其余请查看上场纪要。</p>
      </template>
    </template>
  </div>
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
        <span v-if="rule.lastAt" class="ux-caption">{{ rule.heldAt ? '开会时间' : '处理时间' }} {{ dateTime(rule.heldAt || rule.lastAt) }}</span>
        <button v-if="rule.meetingId" class="tf-link" type="button" :disabled="locked"
          @click="emit('meeting', rule.meetingId)">打开纪要</button>
      </div>
      <div v-if="rule.lastState">
        <button class="tf-link" type="button" :aria-expanded="historyOpen" @click="historyOpen ? closeHistory() : readHistory(1)">
          {{ historyOpen ? '收起处理记录' : '近 30 天处理记录' }}
        </button>
        <section v-if="historyOpen" class="series-history tf-stack" aria-label="周期处理记录">
          <p v-if="reading" role="status">正在读取处理记录…</p>
          <p v-else-if="historyIssue" role="alert" class="tf-error">{{ historyIssue }}</p>
          <template v-else-if="history">
            <p v-if="!history.items.length">本页没有处理记录。</p>
            <article v-for="(row, i) in history.items" :key="i">
              <p class="ux-caption">{{ row.heldAt ? '开会时间' : '处理时间' }} {{ dateTime(row.heldAt || row.lastAt) }}
                <span v-if="row.attempts > 1"> · 第 {{ row.attempts }} 次处理</span>
              </p>
              <div class="tf-row">
                <span>{{ seriesResult(row) }}</span>
                <button v-if="row.meetingId" type="button" class="tf-link" :disabled="locked"
                  @click="emit('meeting', row.meetingId)">查看本场纪要</button>
              </div>
            </article>
          </template>
          <div class="tf-row">
            <button v-if="historyPage > 1" type="button" class="tf-link" :disabled="reading" @click="readHistory(historyPage - 1)">上一页</button>
            <button v-if="history?.more" type="button" class="tf-link" :disabled="reading" @click="readHistory(historyPage + 1)">下一页</button>
            <button type="button" class="tf-link" :disabled="reading" @click="readHistory(historyPage)">刷新记录</button>
          </div>
        </section>
      </div>
      <template v-if="rule.enabled">
        <p class="ux-caption">
          {{ dateTime(rule.since) }} 起生效
          <span v-if="rule.checkedAt"> · 最近检查成功 {{ dateTime(rule.checkedAt) }}</span>
          <span v-else-if="rule.lastCheckAt"> · 已领取检查计划，尚无成功回执</span>
          <span v-else> · 等待助手首次检查</span>
          <span v-if="rule.recover && rule.historyThrough"> · 本轮补查至 {{ rule.historyThrough }}</span>
        </p>
        <p v-if="!device?.online" class="tf-alert">执行电脑离线，请登录电脑并确认桌面助手已启动。上线后自动检查最近 {{ rule.recover ? 30 : 3 }} 天内已授权的场次。</p>
        <p v-else-if="rule.checkFailedAt" class="tf-alert" role="status">上次检查未完成。请确认本机 WeLink 已登录、可查看会议。助手会自动重试。</p>
        <p v-else-if="rule.lastCheckAt && !rule.reporting" class="tf-meta">此助手仅检查最近 3 天，更新助手可启用检查回执和延长补查。</p>
        <p v-else-if="!rule.lastCheckAt" class="tf-meta">请保持桌面助手在线。若几分钟后仍无检查记录，请更新助手。</p>
      </template>
      <p>开启或更新后，仅处理之后召开的本系列会议，单独绑定的场次除外。执行电脑在线且最终转写就绪后，助手自动导入转写，生成私密纪要和行动项。</p>
      <label class="tf-check">
        <input v-model="draft.allowModel" type="checkbox" :disabled="locked"/>允许组织模型整理纪要
      </label>
      <label class="tf-check">
        <input v-model="draft.autoAssign" type="checkbox" :disabled="locked || !rule.assignmentAvailable"/>
        自动派发已核验的明确交办
      </label>
      <p v-if="!rule.assignmentAvailable" class="tf-meta">请管理员配置可信签名后再启用派单。仍可自动生成纪要。</p>
      <template v-if="draft.autoAssign">
        <p v-if="automatic" class="tf-hint">派发后将在 WeTask 自动建单。会议原文只在工作台内查看。</p>
        <p class="tf-hint">你主持的会议默认仅识别你的交办。也可在项目连接里授权其他参会人。核实发言后，任务附上对应片段，进入负责人的待办，由你验收。身份不明时留待核对。</p>
        <label class="tf-field">
          <span>未指定期限时，会议后几天截止（1 至 30 天）</span>
          <input v-model.number="draft.days" type="number" min="1" max="30" step="1" :disabled="locked"/>
        </label>
        <label class="tf-field">
          <span>默认验收标准</span>
          <textarea v-model="draft.criteria" rows="2" maxlength="240" :disabled="locked"/>
        </label>
      </template>
      <label class="tf-check">
        <input v-model="draft.recover" type="checkbox" :disabled="locked"/>
        将补查范围从 3 天延长至 30 天
      </label>
      <p v-if="draft.recover" class="tf-meta">从本次授权生效后开始记录。超过 3 天窗口的会议只生成私密纪要草稿，不会补派旧任务。</p>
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
.series-recap { width: 100%; overflow-wrap: anywhere }
.series-recap article { border-top: 1px solid var(--line); padding-top: 6px }
.series-recap a { color: var(--blue-700); display: inline-flex; align-items: center; min-height: 36px }
.series-history { overflow-wrap: anywhere; min-width: 0; max-height: 360px; overflow-y: auto; }
.series-history article { border-bottom: 1px solid var(--el-border-color-lighter); padding: 8px 0; }
.series-automation { min-width: 0; flex-basis: 100%; }
.series-automation > summary { line-height: 1.5; padding-block: 7px; min-height: 36px; }
.series-automation .tf-chip { display: inline-block; margin-inline-start: 4px; }
.series-automation .tf-stack { gap: 8px; }
.series-automation .tf-check { cursor: pointer; min-height: 36px; }
.series-automation :is(summary, input, button, textarea):focus-visible { outline: 2px solid var(--el-color-primary); outline-offset: 2px; }
</style>
