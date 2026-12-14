<script setup lang="ts">
import { computed, defineAsyncComponent, onBeforeUnmount, onMounted, ref, shallowRef } from 'vue'
import { ChevronRight, CircleAlert, RefreshCw } from 'lucide-vue-next'
import type { WorkspaceResource } from '../api/client'
import { get, clearWrites } from './api'
import { dateTime, statusLabels } from './labels'
import { filters, personalDestination, type Filter, type InboxPage, type TaskRef } from './personal'
import type { Directory, Task } from './types'
import TeamPager from './TeamPager.vue'
import './team.css'
import './forms.css'

const TaskDetailPanel = defineAsyncComponent(() => import('./TaskDetailPanel.vue'))
const TaskComposer = defineAsyncComponent(() => import('./TaskComposer.vue'))
const props = defineProps<{ account: string; projectId: string; outputs: WorkspaceResource[] }>()
const emit = defineEmits<{
  count: [value: number]; assist: [target: TaskRef, task: Task]; meeting: [destination: string]; opened: []
}>()
const roles = { OWNER: '我负责', REVIEWER: '我验收', COLLABORATOR: '我协作', CREATOR: '我的草稿' }
const result = shallowRef<InboxPage>()
const page = ref(1), size = 15
const filter = ref<Filter>('ALL')
const open = ref(false), issue = ref(''), loading = ref(false)
const target = shallowRef<TaskRef>(), directory = shallowRef<Directory>(), parent = shallowRef<Task>()
const detailIssue = ref(''), revision = ref(0)
let timer: ReturnType<typeof setTimeout>
let generation = 0, selection = 0, failures = 0
let disposed = false
const pending = computed(() => result.value?.counts.ALL ?? 0)

async function refresh(force = false) {
  clearTimeout(timer)
  if (disposed || document.hidden && !force) return
  const round = ++generation
  loading.value = true
  try {
    const previous = result.value?.revision
    if (!force && previous) {
      const check = await get<{ revision: string }>('', '/inbox/revision')
      if (round !== generation) return
      if (check.revision === previous && !issue.value && !detailIssue.value) return
    }
    // Closed drawers need only a count. Fetch full pages on demand.
    const data = await get<InboxPage>('', '/inbox', open.value
      ? { page: page.value, size, filter: filter.value } : { size: 1 })
    if (round !== generation) return
    result.value = data
    emit('count', pending.value)
    failures = 0
    issue.value = ''
    if (open.value && page.value > 1 && !data.items.length) {
      changePage(Math.max(1, Math.ceil(data.total / size)))
      return
    }
    if (target.value && (previous !== data.revision || detailIssue.value)) {
      revision.value++
      await loadDirectory(target.value)
    }
  } catch (e) {
    if (round !== generation) return
    failures++
    issue.value = (e as Error).message
    if ([401, 403].includes((e as { status?: number }).status ?? 0)) {
      result.value = undefined
      emit('count', 0)
      dismiss()
    }
  } finally {
    if (!disposed && round === generation) {
      loading.value = false
      if (!document.hidden) timer = setTimeout(refresh, Math.min(30000, 3000 * 2 ** failures))
    }
  }
}

function changePage(value: number) {
  page.value = value
  void refresh(true)
}
function show() {
  open.value = true
  filter.value = 'ALL'
  result.value = undefined
  changePage(1)
}
function dismiss() {
  ++selection
  parent.value = directory.value = target.value = undefined
  detailIssue.value = ''
}
async function loadDirectory(item: TaskRef) {
  const request = ++selection
  try {
    const data = await get<Directory>(item.tenantId, '/directory')
    if (request !== selection || disposed) return
    directory.value = data
    detailIssue.value = ''
  } catch (error) {
    if (request !== selection || disposed) return
    detailIssue.value = (error as Error).message
    if ([401, 403, 404].includes((error as { status?: number }).status ?? 0)) {
      directory.value = parent.value = undefined
    }
  }
}
function inspect(item: TaskRef) {
  dismiss()
  target.value = { id: item.id, tenantId: item.tenantId }
  emit('opened')
  void loadDirectory(target.value)
}
function saved(id: string) {
  if (!target.value) return
  parent.value = undefined
  target.value = { ...target.value, id }
  revision.value++
  void refresh(true)
}
function teamRoute(key: string, id: string) {
  if (target.value) emit('meeting', '/team?' + new URLSearchParams({ tenant: target.value.tenantId, [key]: id }))
}
function meeting(id: string) {
  if (target.value) emit('meeting', '/team?' + new URLSearchParams({ tenant: target.value.tenantId, meeting: id }))
}
function visibility() {
  if (document.hidden) clearTimeout(timer)
  else void refresh()
}
function route() {
  const destination = personalDestination(location.hash)
  if (destination) {
    history.replaceState(null, '', location.pathname + location.search + '#/')
    inspect(destination)
  }
}
onMounted(() => {
  document.addEventListener('visibilitychange', visibility)
  window.addEventListener('hashchange', route)
  route()
  void refresh(true)
})
onBeforeUnmount(() => {
  disposed = true
  ++generation
  clearTimeout(timer)
  clearWrites()
  document.removeEventListener('visibilitychange', visibility)
  window.removeEventListener('hashchange', route)
})
defineExpose({ show, inspect, close() { dismiss(); open.value = false } })
</script>

<template>
  <el-drawer v-model="open" class="tf-drawer" append-to-body title="团队待办" size="min(550px, 100vw)">
    <div class="inbox">
      <header>
        <span>来自各组织 · 共 {{ pending }} 项</span>
        <button class="team-link" :disabled="loading" @click="refresh(true)"><RefreshCw :size="14"/>刷新</button>
      </header>
      <div class="filters" aria-label="筛选待办">
        <template v-for="(name, key) in filters" :key="key">
        <button v-if="key === 'ALL' || filter === key || result?.counts[key]" type="button" :aria-pressed="filter === key"
          @click="filter = key; changePage(1)">{{ name }} <span>{{ result?.counts[key] ?? '·' }}</span></button>
        </template>
      </div>
      <p v-if="issue" role="alert" class="team-alert"><CircleAlert :size="16"/>{{ issue }}</p>
      <p v-else-if="!result" role="status" class="team-empty">正在读取待办…</p>
      <p v-else-if="!result.items.length" class="team-empty">{{ pending ? '当前筛选下没有任务' : '暂时没有待办。新分派的任务会自动出现在这里。' }}</p>
      <template v-else>
        <button v-for="item in result.items" :key="item.tenantId + '/' + item.id" type="button" class="inbox-task" @click="inspect(item)">
          <small>{{ [item.tenantName, item.unitName, item.projectName].filter(Boolean).join(' / ') }}</small>
          <strong>{{ item.title }}</strong>
          <span>
            <b>{{ item.role === 'REVIEWER' && item.status !== 'SUBMITTED' ? '阶段待核验' : statusLabels[item.status] || item.status }}</b>
            <span>{{ roles[item.role] }} · {{ item.progress }}%</span>
            <time v-if="item.dueAt" :class="{ late: Date.parse(item.dueAt) < Date.parse(result.asOf) }">
              {{ dateTime(item.dueAt) }} 截止
            </time>
          </span>
          <ChevronRight :size="17"/>
        </button>
        <TeamPager :page="page" :size="size" :total="result.total" @change="changePage"/>
      </template>
      <p class="team-muted">进展、提交和验收会更新原任务。个人项目及对话不会随任务公开。选定成果并确认后，有权查看任务的人可下载该版本。</p>
    </div>
  </el-drawer>
  <template v-if="target">
    <el-drawer v-if="!directory" :model-value="true" append-to-body title="团队任务" class="tf-drawer" size="min(520px, 100vw)" @close="dismiss">
      <p v-if="detailIssue" class="team-alert" role="alert">{{ detailIssue }}
        <button class="team-link" @click="loadDirectory(target)">重试</button>
      </p>
      <p v-else class="team-empty" role="status">正在核对任务权限…</p>
    </el-drawer>
    <TaskComposer v-else-if="parent" :tenant="target.tenantId" :actor="account" :directory="directory"
      :parent="parent" @close="parent = undefined" @saved="saved"/>
    <TaskDetailPanel v-else :key="target.tenantId + '/' + target.id" :tenant="target.tenantId" :task-id="target.id"
      :actor="account" :directory="directory" :revision="revision" :personal-project-id="projectId" :personal-outputs="outputs"
      @close="dismiss" @saved="saved" @meeting="meeting" @decide="teamRoute('decisionTask', $event)" @capture="teamRoute('capture', $event)" @open="inspect({ tenantId: target.tenantId, id: $event })"
      @create="parent = $event" @assist="emit('assist', target, $event)"/>
  </template>
</template>

<style scoped>
.inbox { font-size: 14px; color: #556782; line-height: 1.6; }
.inbox header, .filters, .inbox-task > span { display: flex; gap: 6px; align-items: center; flex-wrap: wrap; }
.inbox header { justify-content: space-between; margin-bottom: 12px; }
.filters { margin-bottom: 14px; }
.filters button { border: 0; color: #526582; background: #f3f6fa; border-radius: 6px; padding: 5px 9px; font-size: 13px; }
.filters button[aria-pressed=true] { background: #e0ecff; color: #1849a4; font-weight: 600; }
.filters span { font-variant-numeric: tabular-nums; }
.inbox-task { position: relative; display: grid; width: 100%; text-align: left; padding: 15px 28px 15px 6px; gap: 5px; border: 0; background: white; border-top: 1px solid #e5eaf1; overflow-wrap: anywhere; }
.inbox-task:hover { background: #f5f9ff; }
.inbox-task strong { font-size: 15px; color: #192b46; line-height: 1.5; }
.inbox-task svg { position: absolute; right: 6px; top: 46%; color: #8494aa; }
.inbox-task small, .inbox-task > span { font-size: 12px; color: #60738d; }
.inbox-task b { color: #215fc8; font-weight: 550; }
.inbox-task time { margin-left: auto; }
.late { color: #b53a30; }
</style>
