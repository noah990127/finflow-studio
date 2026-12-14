<script setup lang="ts">
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { ArrowLeft, ChevronRight, ListChecks, Plus, Search, X } from 'lucide-vue-next'
import { ElMessage } from 'element-plus'
import { get } from './api'
import { message } from './formSupport'
import { dateTime, namesOf } from './labels'
import type { Directory } from './types'
import { decisionFilters, decisionStatus, type DecisionDetail, type DecisionFilter, type DecisionPage } from './decisions'
import TeamPager from './TeamPager.vue'
import DecisionComposer from './DecisionComposer.vue'
import DecisionRecord from './DecisionRecord.vue'
import './forms.css'

const props = defineProps<{ directory: Directory; actor: string; revision: number; initialId?: string; taskId?: string; pendingOnly?: boolean }>()
const emit = defineEmits<{ open: [id: string]; changed: [] }>()
const tenant = computed(() => props.directory.tenant.id)
const names = computed(() => namesOf(props.directory))
const filter = ref<DecisionFilter>('ALL')
const page = ref(1)
const size = 20
const search = ref('')
const q = ref('')
const taskScope = ref('')
const active = ref('')
const composing = ref(false)
const listing = shallowRef<DecisionPage>()
const detail = shallowRef<DecisionDetail>()
const listIssue = ref('')
const detailIssue = ref('')
const retry = ref(0)
let openForTask = false
let listRead = 0, detailRead = 0
onBeforeUnmount(() => { listRead++; detailRead++ })

function reset(id = '', taskId = '') {
  filter.value = props.pendingOnly && !id && !taskId ? 'TODO' : 'ALL'
  page.value = 1
  search.value = q.value = ''
  composing.value = false
  active.value = id
  taskScope.value = taskId
  openForTask = !!taskId && !id
}

function choose(key: DecisionFilter) {
  filter.value = key
  active.value = ''
  page.value = 1
  openForTask = false
}
watch([tenant, () => props.initialId, () => props.taskId], ([, id, task]) => {
  listing.value = detail.value = undefined
  reset(id, task)
  retry.value++
}, { immediate: true })

watch(search, (value, _, invalidate) => {
  const timer = setTimeout(() => {
    if (q.value === value.trim()) return
    choose(filter.value)
    q.value = value.trim()
  }, 250)
  invalidate(() => clearTimeout(timer))
})

const params = computed(() => ({ filter: filter.value, page: page.value, size, taskId: taskScope.value, q: q.value }))
watch([params, tenant, () => props.revision, retry], async ([request], [previous]) => {
  const marker = ++listRead
  if (previous !== request) listing.value = undefined
  listIssue.value = ''
  try {
    const data = await get<DecisionPage>(tenant.value, '/decisions', request)
    if (marker !== listRead) return
    if (!data.items.length && page.value > 1) {
      page.value = Math.max(1, Math.ceil(data.total / size))
      return
    }
    listing.value = data
    if (openForTask) {
      openForTask = false
      if (!data.items.length) composing.value = true
      else active.value = data.items[0].id
    } else if (!active.value && data.items.length && window.matchMedia('(min-width: 861px)').matches) {
      active.value = data.items[0].id
    }
  } catch (e) {
    if (marker !== listRead) return
    listing.value = undefined
    listIssue.value = message(e)
  }
}, { immediate: true })

async function readDetail() {
  const marker = ++detailRead
  if (detail.value?.decision.id !== active.value) detail.value = undefined
  detailIssue.value = ''
  if (!active.value) return
  try {
    const data = await get<DecisionDetail>(tenant.value, '/decisions/' + encodeURIComponent(active.value))
    if (marker === detailRead) detail.value = data
  } catch (e) {
    if (marker !== detailRead) return
    detailIssue.value = message(e)
    if ([401, 403, 404].includes((e as { status?: number }).status || 0)) detail.value = undefined
  }
}
watch([active, tenant, () => props.revision], readDetail, { immediate: true })

function saved(result: DecisionDetail) {
  listRead++
  detailRead++
  if (composing.value) reset(result.decision.id, taskScope.value)
  active.value = result.decision.id
  detail.value = result
  detailIssue.value = ''
  ElMessage.success('决策已更新 · ' + decisionStatus[result.decision.status])
  emit('changed')
}
</script>

<template>
  <div class="tf-form ux-surface team-box decisions" :class="{selected: active}">
    <header class="tf-row tf-between">
      <div class="tf-row filters" role="group" aria-label="筛选决策">
        <button v-for="(name, id) in decisionFilters" :key="id" type="button" :aria-label="name" :aria-pressed="filter === id"
          @click="filter !== id && choose(id)">{{ name }}<span v-if="listing">{{ listing.counts[id] }}</span></button>
      </div>
      <div class="tf-row tools">
        <label class="search">
          <Search :size="15" />
          <input v-model="search" type="search" class="tf-input" aria-label="搜索决策" placeholder="搜索决策" maxlength="100" />
        </label>
        <button class="tf-btn primary" @click="composing = true"><Plus :size="15" />发起决策</button>
      </div>
    </header>
    <div v-if="taskScope" class="task-scope tf-row tf-between">
      <span>仅看当前任务<template v-if="listing?.items.length"> · {{ listing.items[0].taskTitle }}</template></span>
      <button class="tf-link" @click="reset()"><X :size="15" />查看全部任务</button>
    </div>
    <div class="layout">
      <aside aria-label="决策列表">
        <div v-if="listIssue" role="alert" class="tf-error notice">{{ listIssue }} <button class="tf-link" @click="retry++">重试</button></div>
        <p v-else-if="!listing" class="notice" role="status">正在读取决策…</p>
        <p v-else-if="!listing.items.length" class="notice">
          {{ q ? '没有匹配的决策。' : taskScope ? '当前任务暂无符合条件的决策。' : filter === 'TODO' ? '当前没有需要你处理的决策。' : '暂无符合条件的决策。' }}
        </p>
        <button v-for="d in listing?.items" :key="d.id" class="entry" :aria-current="d.id === active" @click="active = d.id">
          <span class="tf-row tf-between">
            <span class="tf-chip" :class="{warn:d.needsHandover, done:d.status === 'CLOSED'}">
              {{ d.needsHandover ? '待交接' : decisionStatus[d.status] }}
            </span>
            <time class="ux-caption">{{ dateTime(d.updatedAt) }}</time>
          </span>
          <strong>{{ d.question }}</strong>
          <span class="ux-caption">{{ names.person(d.requester) }} 执行 · {{ names.person(d.decider) }} 决策</span>
          <ChevronRight :size="16" />
        </button>
        <TeamPager v-if="listing" :page="page" :total="listing.total" :size="size" @change="page = $event; active = ''" />
      </aside>
      <div class="content">
        <button v-if="active" class="tf-link back" @click="active = ''"><ArrowLeft :size="15" />决策列表</button>
        <p v-if="detailIssue" class="tf-error notice" role="alert">{{ detailIssue }} <button class="tf-link" @click="readDetail">重试</button></p>
        <DecisionRecord v-if="detail" :key="detail.decision.id" :detail="detail" :directory="directory" :actor="actor"
          @open="emit('open', $event)" @updated="saved" @refresh="readDetail" />
        <p v-else-if="active && !detailIssue" role="status" class="notice">正在读取决策详情…</p>
        <div v-else-if="!active" class="empty">
          <ListChecks :size="26" color="#4877be" />
          <h2 class="ux-section-title">{{ listing?.items.length ? '选择一项决策' : '需要同事作出决定？' }}</h2>
          <p>{{ listing?.items.length ? '查看方案、处理意见和执行反馈。' : '从你负责或管理的任务发起决策，列出方案和影响，再指定决策者。' }}</p>
        </div>
      </div>
    </div>
    <DecisionComposer v-if="composing" :directory="directory" :actor="actor" :task-id="taskScope"
      @close="composing = false" @created="saved" />
  </div>
</template>

<style scoped>
header, .task-scope { padding: 12px 16px; border-bottom: 1px solid #e8edf3; }
.task-scope { background: var(--surface-subtle); padding-block: 4px; }
.task-scope span { flex: 1; min-width: 0; }
.filters { gap: 4px; }
.filters button { border: 0; background: none; color: var(--text-body); border-radius: 7px; min-height: 36px; padding: 6px 10px; }
.filters button span { margin-left: 6px; font-variant-numeric: tabular-nums; }
.filters button[aria-pressed=true], .entry[aria-current=true] { background: #edf4ff; color: #215fc8; }
.filters button[aria-pressed=true], .entry[aria-current=true] strong { color: #215fc8; font-weight: 600; }
.filters button:hover, .entry:hover { background: var(--surface-hover); }
.tools { flex-wrap: nowrap; }
.search { position: relative; display: flex; align-items: center; width: 210px; min-width: 0; }
.search svg { position: absolute; left: 10px; color: var(--text-muted); }
.search .tf-input { padding-left: 32px; }
.tools button { flex-shrink: 0; }
.layout { display: grid; grid-template-columns: minmax(296px, 30%) minmax(0,1fr); }
aside, .content { min-width: 0; }
aside { padding: 8px; border-right: 1px solid #e8edf3; }
.decisions :deep(.team-pagination .team-btn) { min-height: 36px; }
.entry { display: grid; grid-template-columns: minmax(0, 1fr) auto; gap: 8px; width: 100%; background: none; color: var(--text-body); text-align: left; padding: 16px 12px; border: 0; border-radius: 8px; }
.entry > * { grid-column: 1; }
.entry svg { grid-area: 1 / 2 / 4; align-self: center; color: var(--text-muted); }
.entry strong { overflow-wrap: anywhere; display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden; }
.notice { padding: 16px; }
.empty { display: grid; justify-items: center; gap: 10px; text-align: center; padding: 70px 16px; }
.decisions .back { display: none; }
@media (max-width: 860px) {
  .layout { grid-template-columns: minmax(0,1fr); }
  .selected aside, .decisions:not(.selected) .content, .selected header, .selected .task-scope { display: none; }
  .decisions .back { display: inline-flex; margin: 12px 16px 0; }
  aside { border: 0; }
  .tools { width: 100%; }
  .search { width: auto; flex: 1; }
  .filters { display: grid; grid-template-columns: 1fr 1fr; width: 100%; }
}
</style>
