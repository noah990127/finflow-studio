<script setup lang="ts">
import { computed, ref, shallowRef, watch } from 'vue'
import { Archive, ArchiveRestore, Pencil, Plus, RefreshCw, Target } from 'lucide-vue-next'
import { get } from './api'
import { message } from './formSupport'
import { dateTime, namesOf } from './labels'
import { missingMeasurement, objectiveSummary, quantity, remaining, states, variance, type Objectives, type ObjectiveEdit } from './objectives'
import type { Directory } from './types'
import ObjectiveEditor from './ObjectiveEditor.vue'
import ExecutionPlan from './ExecutionPlan.vue'
import ObjectiveHistory from './ObjectiveHistory.vue'
import './forms.css'

const props = defineProps<{ directory: Directory; actor: string; projectId: string; revision: number }>()
const emit = defineEmits<{ close: []; changed: [] }>()
const tenant = computed(() => props.directory.tenant.id)
const project = computed(() => props.directory.projects.find(p => p.id === props.projectId))
const names = computed(() => namesOf(props.directory))
const path = computed(() => '/projects/' + encodeURIComponent(props.projectId) + '/objectives')
const data = shallowRef<Objectives>()
const edit = shallowRef<ObjectiveEdit>()
const failure = ref('')
const busy = ref(false)
const retry = ref(0)
const archived = ref(false)
const active = computed(() => data.value?.items.filter(i => i.state !== 'ARCHIVED') ?? [])
const past = computed(() => data.value?.items.filter(i => i.state === 'ARCHIVED') ?? [])
const risky = computed(() => active.value.filter(i => !missingMeasurement(i) && ['BEHIND', 'OVERDUE'].includes(i.state)).length)
const title = computed(() => {
  switch (edit.value?.mode) {
    case 'create': return '新增量化目标'
    case 'edit': return '调整目标'
    case 'report': return '更新实际值'
    case 'archive': return edit.value.item.state === 'ARCHIVED' ? '恢复目标' : '归档目标'
    default: return '量化目标'
  }
})
function reset() {
  data.value = edit.value = undefined
  busy.value = archived.value = false
}
function saved() {
  edit.value = undefined
  retry.value++
  emit('changed')
}

watch([tenant, () => props.projectId, () => props.actor, project, () => props.revision, retry],
  async ([org, id, actor, visible], previous, invalidate) => {
    let current = true
    invalidate(() => { current = false })
    if (org !== previous[0] || id !== previous[1] || actor !== previous[2] || !visible) reset()
    failure.value = ''
    if (!visible) return
    try {
      const result = await get<Objectives>(org, path.value)
      if (!current) return
      data.value = result
      if (!past.value.length) archived.value = false
      const form = edit.value
      if (form && !(form.mode === 'report' ? result.items.some(i => i.id === form.item.id && i.canReport) : result.canManage)) {
        edit.value = undefined
        busy.value = false
        failure.value = '目标权限已变化，请核对最新内容。'
      }
    } catch (error) {
      if (!current) return
      const status = (error as { status?: number }).status
      if (status === 401 || status === 403 || status === 404) reset()
      failure.value = message(error)
    }
  }, { immediate: true })
</script>

<template>
  <el-dialog :model-value="true" append-to-body align-center width="min(690px, 94vw)" :title="title"
    :show-close="!busy" :close-on-press-escape="!busy" :close-on-click-modal="!edit"
    :before-close="() => emit('close')">
    <template #header="{ titleId }">
      <div class="ux-surface"><h2 :id="titleId" class="ux-section-title">{{ title }}</h2></div>
    </template>
    <div class="tf-form ux-surface objectives">
      <p v-if="!project" class="tf-alert" role="alert">已无法访问此项目。请关闭窗口并刷新团队数据。</p>
      <template v-else>
        <p v-if="failure" class="team-alert" role="alert">{{ failure }} <button class="tf-link" @click="retry++">重新读取</button></p>
        <p v-if="!data && !failure" role="status">正在读取目标…</p>
        <ObjectiveEditor v-else-if="data && edit" :edit="edit" :data="data" :path="path" :directory="directory"
          :project="project" @busy="busy = $event" @saved="saved" @cancel="edit = undefined" @refresh="retry++" />
        <template v-else-if="data">
          <div class="tf-row">
            <div class="project">
              <h3 class="ux-section-title">{{ project.name }}</h3>
              <p v-if="active.length">
                {{ objectiveSummary(active.length, active.filter(i => i.state === 'MET').length, active.filter(missingMeasurement).length) }}
                <span v-if="risky" class="risk"> · {{ risky }} 个需关注</span>
              </p>
            </div>
            <div class="tf-row actions">
              <button class="team-icon" title="刷新目标" aria-label="刷新目标" @click="retry++"><RefreshCw :size="16" /></button>
              <button v-if="data.canManage" class="tf-btn primary" @click="edit = { mode: 'create', count: data.acceptedCount }">
                <Plus :size="16" />新增目标
              </button>
            </div>
          </div>
          <div v-if="past.length" class="tf-row">
            <button class="tf-link" :aria-pressed="!archived" @click="archived = false">当前目标 {{ active.length }}</button>
            <button class="tf-link" :aria-pressed="archived" @click="archived = true">已归档 {{ past.length }}</button>
          </div>
          <div v-if="!archived && !active.length" class="empty">
            <Target :size="26" /><strong>暂无量化目标</strong>
            <p v-if="data.canManage">可以跟踪收入增长、处理时间缩短等业务结果，或自动统计已验收任务数。</p>
          </div>
          <article v-for="item in archived ? past : active" :key="item.id" class="tf-card" :class="item.state">
            <div class="tf-row tf-between">
              <h3 class="ux-section-title">{{ item.name }}</h3>
              <span class="badge">{{ !archived && missingMeasurement(item) ? '待填报' : states[item.state] }}</span>
            </div>
            <p v-if="missingMeasurement(item)" class="tf-hint">
              {{ archived ? '归档前未填报实际值。' : Date.parse(item.dueAt) <= Date.parse(data.asOf) ? '已到目标期限，尚无实测值。' : '首次填报实际值后可查看进展与偏差。' }}
            </p>
            <template v-else>
              <div class="tf-row tf-between">
                <div>
                  <strong class="actual">{{ quantity(item.actual, item.unit) }}</strong>
                  <span class="ux-caption">当前值</span>
                </div>
                <span class="gap">{{ remaining(item) }}</span>
              </div>
              <div class="meter" aria-hidden="true">
                <span :style="{ width: Math.max(0, Math.min(100, item.progress)) + '%' }" />
                <i v-if="!archived" :style="{ left: item.expected + '%' }" />
              </div>
              <div class="tf-row tf-between">
                <strong>目标进展 {{ quantity(item.progress, '%') }}</strong>
                <span v-if="!archived">计划 {{ quantity(item.expected, '%') }} · {{ variance(item.deviation) }}</span>
              </div>
            </template>
            <div class="meta">
              <p>基线 {{ quantity(item.baseline, item.unit) }} · 目标 {{ item.target > item.baseline ? '≥' : '≤' }} {{ quantity(item.target, item.unit) }}</p>
              <p class="ux-caption">{{ dateTime(item.dueAt) }} 截止 ·
                <template v-if="item.source === 'ACCEPTED_TASKS'">自动统计已验收任务</template>
                <template v-else>{{ item.reporter ? names.person(item.reporter) + ' 填报' : '管理者填报' }}<template v-if="item.hasReport"> · 数据时间 {{ dateTime(item.observedAt) }}</template></template>
              </p>
            </div>
            <div class="tf-row">
              <ObjectiveHistory :tenant="tenant" :path="path" :item="item" :revision="revision" :person="names.person" />
              <div class="tf-row actions">
                <template v-if="data.canManage">
                  <ExecutionPlan v-if="!archived" :directory="directory" :actor="actor" :revision="revision" :objective="item" @changed="saved"/>
                  <button v-if="!archived" class="team-icon" title="调整目标" :aria-label="'调整目标 · ' + item.name"
                    @click="edit = {mode:'edit', item}"><Pencil :size="16" /></button>
                  <button class="team-icon" :title="archived ? '恢复目标' : '归档目标'"
                    :aria-label="(archived ? '恢复目标 · ' : '归档目标 · ') + item.name"
                    @click="edit = {mode:'archive', item}"><component :is="archived ? ArchiveRestore : Archive" :size="16" /></button>
                </template>
                <button v-if="!archived && item.canReport && item.source === 'MANUAL'" class="tf-btn" @click="edit = {mode:'report', item}">
                  更新实际值
                </button>
              </div>
            </div>
          </article>
          <details v-if="active.length && !archived" class="help">
            <summary>进展与偏差如何计算？</summary>
            <p>目标进展按实际值从基线向目标值移动的比例计算，可低于 0% 或超过 100%。待填报目标单独列出，暂不判断达标和偏差。项目任务执行进展单独统计。</p>
            <p>竖线表示从创建到截止已过去的时间比例。落后计划 10 个百分点及以上会提示滞后，截止时仍未达标会提示到期未达标。</p>
            <p class="ux-caption">统计时间 {{ dateTime(data.asOf) }}</p>
          </details>
        </template>
      </template>
    </div>
  </el-dialog>
</template>

<style scoped>
.objectives { display: grid; grid-template-columns: minmax(0, 1fr); gap: 16px; overflow: auto; max-height: 74dvh; padding: 4px; overscroll-behavior: contain; }
.project { flex: 1 1 180px; min-width: 0; }
.project p { margin-top: 4px; }
.risk, .OVERDUE .gap, .BEHIND .gap { color: var(--amber); }
.empty { display: grid; justify-items: center; padding: 28px 12px; gap: 8px; text-align: center; color: var(--text-muted); background: var(--surface-subtle); border-radius: 10px; }
.tf-link[aria-pressed] { padding: 4px 12px; color: var(--text-body); }
.tf-link[aria-pressed=true] { background: var(--blue-050); color: var(--blue-700); }
article { --accent: var(--blue-600); --tint: var(--blue-050); display: grid; grid-template-columns: minmax(0,1fr); gap: 8px; font-variant-numeric: tabular-nums; }
.MET { --accent: var(--green); --tint: var(--green-bg); }
.BEHIND, .OVERDUE { --accent: var(--amber); --tint: var(--amber-bg); }
.ARCHIVED { --accent: var(--text-muted); --tint: var(--surface-subtle); }
.badge { color: var(--accent); padding: 3px 8px; border-radius: 6px; background: var(--tint); }
.actual { font-size: var(--font-title); line-height: 1.4; margin-right: 6px; }
.meter { position: relative; height: 6px; margin: 3px 0; border-radius: 4px; background: var(--line); }
.meter span { display: block; height: 100%; background: var(--accent); border-radius: inherit; }
.meter i { position: absolute; top: -3px; height: 12px; width: 2px; background: var(--text-strong); transform: translateX(-50%); }
.meta { border-bottom: 1px solid var(--line); padding-bottom: 12px; }
.meta .ux-caption { margin-top: 4px; }
.actions { margin-left: auto; }
.help summary { line-height: 36px; }
.help p + p { margin-top: 8px; }
.objectives:has(form) { scroll-padding-bottom: 56px; }
</style>
