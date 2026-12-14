<script setup lang="ts">
import { computed, ref, shallowRef, watch } from 'vue'
import { ChevronRight, RefreshCw } from 'lucide-vue-next'
import { get } from './api'
import { dateTime, filterLabels, namesOf, statusLabels } from './labels'
import { executionProgress, progressTotals, type Directory, type TaskPage } from './types'
import type { Objectives } from './objectives'
import type { DecisionPage } from './decisions'
import { agendaFor, type Topic } from './meetingPrep'
import { message } from './formSupport'

const props = defineProps<{ directory: Directory; projectId: string; revision: number }>()
defineEmits<{ close: []; task: [id: string] }>()
const names = computed(() => namesOf(props.directory))
const managed = computed(() => !!props.projectId && props.directory.managedProjects.includes(props.projectId))
const tenant = computed(() => props.directory.tenant.id)
const filters = ['OPEN', 'PRIORITY', 'RISK', 'WAITING_REPLY', 'ACCEPTED']
const filter = ref('OPEN')
const details = ref(false)
const expanded = ref<string[]>([])
const snapshot = shallowRef<{ open: TaskPage; sections: { title: string; items: Topic[] }[]; limited: boolean }>()
const result = shallowRef<TaskPage>()
const error = ref('')
const taskError = ref('')
const retry = ref(0)
const totals = computed(() => progressTotals(snapshot.value?.open.groups.filter(g => g.projectId === props.projectId) ?? []))
const progress = computed(() => executionProgress(totals.value))
const limit = 100

watch([tenant, () => props.projectId, managed, () => props.revision, retry],
  async ([org, projectId, allowed], previous, invalidate) => {
    let active = true
    invalidate(() => { active = false })
    snapshot.value = undefined
    error.value = ''
    if (org !== previous[0] || projectId !== previous[1] || !allowed) {
      filter.value = 'OPEN'
      details.value = false
      expanded.value = []
    }
    if (!allowed) return
    try {
      const [open, decisions, goals] = await Promise.all([
        get<TaskPage>(org, '/tasks', { projectId, filter: 'OPEN', size: limit }),
        get<DecisionPage>(org, '/decisions', { projectId, filter: 'ALL', size: limit }),
        get<Objectives>(org, '/projects/' + encodeURIComponent(projectId) + '/objectives'),
      ])
      if (!active) return
      if (!goals.canManage) throw new Error('项目管理权限已变化，请关闭并刷新会议安排。')
      const guided = open.counts.WAITING_REPLY
        ? await get<TaskPage>(org, '/tasks', { projectId, filter: 'WAITING_REPLY', size: limit }) : undefined
      if (!active) return
      const agenda = agendaFor(projectId, decisions.items, open.items, guided?.items ?? [], goals.items)
      snapshot.value = {
        open,
        sections: [
          { title: '建议当面拍板', items: agenda.discuss },
          { title: '可异步跟进', items: agenda.followUp },
        ],
        limited: open.total > limit || decisions.total - decisions.counts.HISTORY > limit,
      }
    } catch (e) {
      if (active) error.value = message(e)
    }
  }, { immediate: true })

watch([snapshot, filter, details], async ([data, selected, visible], _, invalidate) => {
  let active = true
  invalidate(() => { active = false })
  result.value = undefined
  taskError.value = ''
  if (!data || !visible) return
  try {
    const page = selected === 'OPEN' ? data.open
      : await get<TaskPage>(tenant.value, '/tasks', { projectId: props.projectId, filter: selected, size: limit })
    if (active) result.value = page
  } catch (e) {
    if (active) taskError.value = message(e)
  }
})
</script>

<template>
  <el-dialog :model-value="true" append-to-body title="会前简报" width="min(660px, 94vw)" align-center
    :before-close="() => $emit('close')">
    <section class="tf-form ux-surface prep">
      <p v-if="!managed" role="alert">当前无法访问此项目，请关闭并刷新会议安排。</p>
      <p v-else-if="error" class="tf-error" role="alert">{{ error }} <button class="tf-link" @click="retry++">重试</button></p>
      <p v-else-if="!snapshot" role="status">正在汇总项目进展…</p>
      <template v-else>
        <header>
          <div class="tf-row tf-between">
            <h3 class="ux-section-title">{{ names.project(projectId) }}</h3>
            <button class="team-icon" aria-label="刷新简报" title="刷新简报" @click="retry++"><RefreshCw :size="16" /></button>
          </div>
          <p>任务执行 {{ progress == null ? '—' : progress + '%' }}　已验收 {{ totals.accepted }} / {{ totals.formal }} 项</p>
          <p class="ux-caption">截至 {{ dateTime(snapshot.open.asOf) }} · 仅供你准备会议，不会发给参会人</p>
        </header>
        <div class="tf-row modes">
          <button class="tf-link" :aria-pressed="!details" @click="details = false">建议议程</button>
          <button class="tf-link" :aria-pressed="details" @click="details = true">任务明细</button>
        </div>
        <template v-if="!details">
          <p v-if="snapshot.limited" class="ux-caption">当前仅汇总前 {{ limit }} 项未完成任务和前 {{ limit }} 项未结束决策，以及全部目标风险。</p>
          <section v-for="(group, index) in snapshot.sections" :key="group.title">
            <h3 class="ux-section-title">{{ group.title }} · {{ group.items.length }}</h3>
            <p v-if="!group.items.length" class="empty">{{ index ? '暂无需要跟进的事项。' : '当前没有需要集中讨论的事项。' }}</p>
            <component :is="item.taskId ? 'button' : 'article'" v-for="item in expanded.includes(group.title)
              ? group.items : group.items.slice(0, 4)" :key="item.key" class="entry"
              @click="item.taskId && $emit('task', item.taskId)">
              <span><span class="tf-chip" :class="{warn: !index}">{{ item.label }}</span> <strong>{{ item.title }}</strong></span>
              <span v-if="item.context" class="context">{{ item.context }}</span>
              <span>{{ item.prompt }}</span>
              <span v-if="item.person || item.dueAt" class="ux-caption">
                <template v-if="item.person">{{ names.person(item.person) }}</template>
                <template v-if="item.dueAt">{{ item.person ? ' · ' : '' }}{{ dateTime(item.dueAt) }} 截止</template>
              </span>
              <ChevronRight v-if="item.taskId" :size="16" />
            </component>
            <button v-if="group.items.length > 4" class="tf-link" :aria-expanded="expanded.includes(group.title)"
              @click="expanded = expanded.includes(group.title) ? expanded.filter(t => t !== group.title) : [...expanded, group.title]">
              {{ expanded.includes(group.title) ? '收起' : '再看 ' + (group.items.length - 4) + ' 项' }}
            </button>
          </section>
        </template>
        <section v-else>
          <div class="tf-row">
            <button v-for="item in filters" :key="item" class="tf-btn" :class="{ primary: filter === item }"
              :aria-pressed="filter === item" @click="filter = item">{{ filterLabels[item] }} {{ snapshot.open.counts[item] }}</button>
          </div>
          <p v-if="taskError" class="tf-error" role="alert">{{ taskError }} <button class="tf-link" @click="retry++">重试</button></p>
          <p v-else-if="!result" role="status">正在读取任务…</p>
          <template v-else>
            <p v-if="!result.items.length">当前项目暂无「{{ filterLabels[filter] }}」事项。</p>
            <p v-else class="ux-caption">当前显示 {{ result.items.length }} / {{ result.total }} 项</p>
            <button v-for="item in result.items" :key="item.id" class="entry" @click="$emit('task', item.id)">
              <strong>{{ item.title }}</strong>
              <span>{{ names.person(item.owner) }} · {{ statusLabels[item.status] }}<template v-if="item.dueAt"> · {{ dateTime(item.dueAt) }} 截止</template></span>
              <ChevronRight :size="16" />
            </button>
          </template>
        </section>
      </template>
    </section>
  </el-dialog>
</template>

<style scoped>
.prep, .prep > section, header { display: grid; grid-template-columns: minmax(0, 1fr); gap: 8px; }
.prep { gap: 16px; max-height: 70dvh; overflow: auto; overscroll-behavior: contain; padding: 4px; }
header { gap: 4px; }
header h3 { min-width: 0; flex: 1; }
.modes .tf-link { padding: 4px 12px; color: var(--text-body); }
.modes .tf-link[aria-pressed=true] { background: var(--blue-050); color: var(--blue-700); }
.entry { display: grid; grid-template-columns: minmax(0, 1fr) auto; gap: 4px 8px; text-align: left; background: none; border: 0; border-top: 1px solid var(--line); padding: 12px 0; color: var(--text-body); font: inherit; }
.entry > * { grid-column: 1; overflow-wrap: anywhere; }
.entry svg { grid-area: 1 / 2 / 5; align-self: center; }
button.entry:hover { background: var(--surface-hover); }
.context, .empty { color: var(--text-muted); }
.prep > section > .tf-link { justify-self: start; }
</style>
