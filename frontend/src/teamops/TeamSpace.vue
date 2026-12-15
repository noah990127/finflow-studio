<script setup lang="ts">
import { defineAsyncComponent, computed, nextTick, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { BookOpen, Scale, ChartNoAxesCombined, ClipboardList, Folders, Laptop, ListChecks, Mic2, Network, Plus, RefreshCw } from 'lucide-vue-next'
import { get } from './api'
import { roleLabels } from './labels'
import type { Directory, Group, Task, TaskPage, TaskScope, Tenant } from './types'
import type { PlaybookTask } from './playbooks'
import TaskExplorer from './TaskExplorer.vue'
import TeamNotices from './TeamNotices.vue'
import TeamOrganization from './TeamOrganization.vue'
import TeamProjects from './TeamProjects.vue'
import MeetingsPanel from './MeetingsPanel.vue'
import MeetingPrep from './MeetingPrep.vue'
import TaskComposer from './TaskComposer.vue'
import TaskDetailPanel from './TaskDetailPanel.vue'
import TodayPanel from './TodayPanel.vue'

import ExecutionPlan from './ExecutionPlan.vue'
const DecisionCenter = defineAsyncComponent(() => import('./DecisionCenter.vue'))
const PlaybookLibrary = defineAsyncComponent(() => import('./PlaybookLibrary.vue'))
const WeLinkAssistant = defineAsyncComponent(() => import('./WeLinkAssistant.vue'))

const props = defineProps<{ tenant: Tenant; account: string; admin: boolean; initialObjective: string; initialTask: string; initialMeeting: string; initialDecision: string; decisionTask: string; captureTask: string }>()
const emit = defineEmits<{ accounts: []; reload: [] }>()
const tabs = {
  overview: { label: '管理概览', icon: ChartNoAxesCombined },
  mine: { label: '我的任务', icon: ListChecks },
  tasks: { label: '任务中心', icon: ClipboardList },
  decisions: { label: '决策中心', icon: Scale },
  meetings: { label: '会议', icon: Mic2 },
  projects: { label: '项目', icon: Folders },
  library: { label: '方法库', icon: BookOpen },
  org: { label: '组织', icon: Network },
}
type Tab = keyof typeof tabs
const directory = shallowRef<Directory>()
const explorer = ref<InstanceType<typeof TaskExplorer>>()
const manager = computed(() => directory.value && (directory.value.tenant.role !== 'MEMBER' || directory.value.managedProjects.length > 0))
const tab = ref<Tab>('mine')
const groups = shallowRef<Group[]>()
const projectError = ref('')
const snapshot = ref(0)
const objectiveProject = ref('')
const projectId = ref('')
const pendingOnly = ref(false)
const decisionId = ref(props.initialDecision)
const decisionTaskId = ref(props.decisionTask)
const captureId = ref(props.captureTask)
const taskFilter = ref('')
const taskId = ref(props.initialTask)
const meetingId = ref(props.initialMeeting)
const assistant = ref(false)
const briefProject = ref('')
watch(directory, value => {
  if (!value?.managedProjects.includes(briefProject.value)) briefProject.value = ''
})
const scope = ref<TaskScope>({})
const compose = ref<(TaskScope & { parent?: Task; seed?: string; playbook?: PlaybookTask }) | null>(null)
const issue = ref('')
const syncing = ref(false)
const asOf = ref('')
let revision = -1
let directoryRevision = -1
let nextRefresh = 0
let timer: ReturnType<typeof setTimeout>
let closed = false
let again = false
let failures = 0

// A single lightweight revision check per visible tab. Read the revision first so
// a commit during hydration invalidates the next poll, even with multiple API nodes.
async function refresh(force = true) {
  clearTimeout(timer)
  if (closed || (!force && document.hidden)) return
  if (syncing.value) {
    again ||= force
    return
  }
  syncing.value = true
  try {
    const result = await get<{ revision: number; directoryRevision?: number }>(props.tenant.id, '/revision')
    if (closed) return
    // During a rolling upgrade, servers without directoryRevision still refresh on every change.
    const directoryVersion = result.directoryRevision ?? result.revision
    const refreshDirectory = force || directoryVersion !== directoryRevision || Date.now() > nextRefresh
    if (refreshDirectory) {
      const current = await get<Directory>(props.tenant.id, '/directory')
      if (closed) return
      const first = !directory.value
      if (JSON.stringify(current) !== JSON.stringify(directory.value)) directory.value = current
      if (first) tab.value = decisionId.value || decisionTaskId.value ? 'decisions'
        : captureId.value ? 'library' : meetingId.value ? 'meetings' : manager.value ? 'overview' : 'mine'
      if (first && props.initialObjective && current.projects.some(p => p.id === props.initialObjective)) {
        tab.value = 'projects'
        objectiveProject.value = projectId.value = props.initialObjective
      }
      if (!manager.value && tab.value === 'overview') tab.value = 'mine'
      directoryRevision = directoryVersion
      nextRefresh = Date.now() + 60000
    }
    if (refreshDirectory || revision !== result.revision) {
      revision = result.revision
      snapshot.value++
    }
    asOf.value = new Date().toLocaleTimeString('zh-CN', { hour12: false })
    failures = 0
    issue.value = ''
  } catch (e) {
    const code = (e as {status?: number}).status
    if (code === 403 || code === 404) {
      assistant.value = false
      directory.value = undefined
      objectiveProject.value = projectId.value = ''
      decisionId.value = decisionTaskId.value = captureId.value = taskId.value = meetingId.value = ''
      compose.value = null
      revision = directoryRevision = -1
    }
    failures++
    issue.value = (e as Error).message
  } finally {
    syncing.value = false
    if (!closed && (again || !document.hidden)) {
      const retry = again
      again = false
      timer = setTimeout(() => refresh(retry), retry ? 0 : Math.min(30000, 3000 * 2 ** failures))
    }
  }
}
function visibility() {
  if (document.hidden) clearTimeout(timer)
  else void refresh(false)
}

onMounted(() => {
  document.addEventListener('visibilitychange', visibility)
  void refresh()
})
onBeforeUnmount(() => {
  closed = true
  clearTimeout(timer)
  document.removeEventListener('visibilitychange', visibility)
})

watch([tab, snapshot], async ([view], _, invalidate) => {
  if (view !== 'projects') return
  let stale = false
  invalidate(() => { stale = true })
  try {
    const page = await get<TaskPage>(props.tenant.id, '/tasks', { size: 1 })
    if (!stale) { groups.value = page.groups; projectError.value = '' }
  } catch (e) {
    if (!stale) { groups.value = undefined; projectError.value = (e as Error).message }
  }
})

const addingMember = ref(false)
function navigate(next: Tab, filter: TaskScope = {}, status = '') {
  addingMember.value = false
  objectiveProject.value = ''
  pendingOnly.value = false
  taskFilter.value = status
  decisionId.value = decisionTaskId.value = captureId.value = ''
  meetingId.value = ''
  projectId.value = ''
  tab.value = next
  scope.value = filter
  window.scrollTo({ top: 0 })
}
function decide(id = '', fromTask = '') {
  taskId.value = ''
  navigate('decisions')
  pendingOnly.value = !id && !fromTask
  decisionId.value = id
  decisionTaskId.value = fromTask
}
function capture(id: string) {
  taskId.value = ''
  captureId.value = id
}
function meeting(id: string) {
  taskId.value = ''
  tab.value = 'meetings'
  meetingId.value = id
}
async function openDraft(id: string) {
  assistant.value = false
  navigate('meetings')
  // A user can select a different record in the list, then reopen the same import.
  await nextTick()
  meeting(id)
  void refresh()
}
function saved(id: string) {
  if (compose.value?.seed) explorer.value?.dispatched(compose.value.seed)
  compose.value = null
  taskId.value = id
  void refresh()
}
function inspect(id: string) {
  taskId.value = id
}
function subtask(parent: Task) {
  taskId.value = ''
  compose.value = { parent, unitId: parent.unitId, projectId: parent.projectId }
}
</script>

<template>
  <div v-if="issue" role="alert" class="team-alert">
    {{ issue }}
    <button class="team-link" @click="refresh()">重试</button>
    <button v-if="!directory" class="team-link" @click="emit('reload')">重新读取组织</button>
  </div>
  <main v-if="!directory && !issue" class="team-empty" role="status">正在同步团队信息…</main>
  <template v-if="directory">
    <div class="nav-wrap">
      <div class="frame nav-bar">
        <nav aria-label="团队工作台">
          <template v-for="(item, key) in tabs" :key="key">
            <button v-if="manager || key !== 'overview'" type="button" :aria-label="item.label" :aria-current="tab === key ? 'page' : undefined" @click="navigate(key)">
              <component :is="item.icon" :size="16" /><span>{{ item.label.slice(0,2) }}<span class="suffix">{{ item.label.slice(2) }}</span></span>
            </button>
          </template>
        </nav>
        <TeamNotices :tenant="tenant.id" :directory="directory" :revision="snapshot" @task="inspect"
          @meeting="meeting" @decision="decide" @org="navigate('org')" @brief="briefProject = $event"
          @progress="navigate('tasks', { projectId: $event }, 'WEEK')" @risk="navigate('tasks', { projectId: $event }, 'RISK')" @project="navigate('projects'); projectId = $event"/>
      </div>
    </div>
    <main class="frame">
      <header class="title">
        <div class="heading">
          <h1 class="ux-page-title">{{ tabs[tab].label }}</h1>
          <span class="team-muted">{{ roleLabels[directory.tenant.role] }}</span>
        </div>
        <div class="actions">
          <button class="sync" type="button" :title="issue ? '同步中断，点击重试' : '每 3 秒检查更新，点击立即刷新'"
            aria-label="刷新团队数据" :disabled="syncing" @click="refresh()">
            <RefreshCw :size="14"/><span>{{ issue ? '同步中断' : asOf + ' 同步' }}</span>
          </button>
          <ExecutionPlan v-if="manager && tab === 'overview'" :directory="directory" :actor="account" :revision="snapshot" @changed="refresh()"/>
          <button v-if="['overview','mine','tasks','meetings'].includes(tab)" type="button" class="team-btn assistant"
            aria-haspopup="dialog" @click="assistant = true">
            <Laptop :size="16"/>{{ tab === 'meetings' ? '从 WeLink 导入' : 'WeLink 助手' }}
          </button>
          <button v-if="manager && ['overview','mine','tasks'].includes(tab)" type="button" class="team-btn primary" @click="explorer?.create()">
            <Plus :size="16"/>新建任务
          </button>
        </div>
      </header>
      <TodayPanel v-if="tab === 'overview' || (tab === 'mine' && !manager)" :directory="directory" :actor="account"
        :revision="snapshot" @open="inspect" @decision="decide" @drill="navigate('tasks', {}, $event)"
        @project="navigate('projects'); objectiveProject = projectId = $event" @meetings="navigate('meetings')" @meeting="meeting"/>
      <TeamOrganization v-if="tab === 'org'" :start-adding="addingMember" :directory="directory" :account="account" :admin="admin"
        @changed="refresh()" @accounts="emit('accounts')" @drill="navigate('tasks', $event)" @create="compose = $event"/>
      <template v-else-if="tab === 'projects'">
        <p v-if="projectError" class="team-alert" role="alert">任务统计暂时不可用。{{ projectError }}</p>
        <TeamProjects :initial-objective="objectiveProject" :revision="snapshot" :directory="directory" :account="account" :groups="groups" :project-id="projectId" @clear="projectId = ''"
          @task="inspect" @meeting="openDraft" @queued="navigate('meetings'); refresh()"
          @changed="refresh()" @drill="navigate('tasks', $event)" @create="compose = $event"/>
      </template>
      <MeetingsPanel :key="tenant.id" v-else-if="tab === 'meetings'" :directory="directory" :tenant="tenant.id" :actor="account"
        :meeting-id="meetingId" :revision="snapshot" @changed="refresh()" @open="inspect" @saved="saved"/>
      <DecisionCenter v-else-if="tab === 'decisions'" :key="decisionId + '/' + decisionTaskId + '/' + pendingOnly" :pending-only="pendingOnly"
        :initial-id="decisionId" :task-id="decisionTaskId" :directory="directory" :actor="account" :revision="snapshot"
        @open="inspect" @changed="refresh()"/>
      <PlaybookLibrary v-else-if="tab === 'library'" :directory="directory" :actor="account" :revision="snapshot"
        @open="inspect" @changed="refresh()" @create="compose = $event"/>
      <TaskExplorer v-else :initial-filter="taskFilter" ref="explorer" :key="tab + ':' + taskFilter + ':' + (scope.projectId ?? '')" :mode="tab" :directory="directory" :revision="snapshot" :scope="scope"
        @open="inspect" @decisions="decide()" @create="compose = $event" @org="navigate('org'); addingMember = true" @project="navigate('projects')" @meetings="navigate('meetings')"/>
    </main>
    <MeetingPrep v-if="briefProject && directory.managedProjects.includes(briefProject)" :directory="directory"
      :project-id="briefProject" :revision="snapshot" @close="briefProject = ''" @task="briefProject = ''; inspect($event)"/>
    <WeLinkAssistant v-if="assistant" :directory="directory" :actor="account" @close="assistant = false" @meeting="openDraft"/>
    <el-dialog v-if="captureId" :model-value="true" title="整理为项目方法" width="min(720px, 96vw)"
      :close-on-click-modal="false" @close="captureId = ''">
      <PlaybookLibrary :task-id="captureId" :directory="directory" :actor="account" :revision="snapshot"
        @open="captureId = ''; inspect($event)" @changed="captureId = ''; refresh()" @create="captureId = ''; compose = $event"/>
    </el-dialog>
    <TaskComposer :key="'compose-' + tenant.id" v-if="compose" :tenant="tenant.id" :directory="directory" :actor="account"
      v-bind="compose" @close="compose = null" @saved="saved"/>
    <TaskDetailPanel v-if="taskId" :key="taskId" :tenant="tenant.id" :directory="directory" :actor="account"
      :task-id="taskId" :revision="snapshot" @close="taskId = ''" @create="subtask" @open="inspect" @decide="decide('', $event)" @capture="capture" @meeting="meeting" @saved="saved"/>
  </template>
</template>

<style scoped>
.frame { max-width: 1420px; margin: 0 auto; padding-inline: clamp(16px, 3vw, 40px); }
main.frame { padding-bottom: 60px; }
.nav-wrap { background: #fff; border-bottom: 1px solid #dfe5ed; }
.nav-bar, nav, nav button, .title, .heading, .actions, .sync { display: flex; align-items: center; }
.nav-bar, .title { justify-content: space-between; gap: 12px; }
nav { gap: clamp(10px, 1.8vw, 26px); overflow-x: auto; scrollbar-width: none; }
nav button { color: #58697e; gap: 7px; padding: 0 2px; height: 52px; background: none; white-space: nowrap; border: 0; border-bottom: 2px solid transparent; }
nav button[aria-current], nav button:hover { color: #215fc8; }
nav button[aria-current] { border-color: currentColor; font-weight: 650; }
nav button:focus-visible { outline-offset: -2px; }
.title { padding-block: clamp(18px, 2vw, 28px); }
.title h1 { font-size: var(--font-page-title, 22px); letter-spacing: -.4px; margin: 0; font-weight: 680; color: var(--text-strong); }
.heading { gap: 14px; }
.heading span { padding-left: 14px; border-left: 1px solid #d1dae5; line-height: 1.1; }
.actions { gap: 18px; flex-wrap: wrap; justify-content: flex-end; }
.assistant { line-height: 1.5; }
.sync { font-size: 12px; padding: 8px 0; gap: 7px; color: #637589; background: transparent; border: none; font-variant-numeric: tabular-nums; }
.sync:hover { color: #215fc8; }
@media (max-width: 950px) {
  .heading span, .sync span, nav svg { display: none; }
  .actions { gap: 10px; }
  .sync { padding: 8px; }
  nav { gap: 15px; }
  nav button { height: 46px; }
}
@media (max-width: 550px) {
  .title { flex-wrap: wrap; gap: 8px; }
  .heading { flex: none; }
  .actions { gap: 5px; margin-left: auto }
  .actions :deep(.team-btn) { padding-inline: 8px }
  .assistant svg { display: none; }
}
@media (max-width: 485px) {
  .suffix { display: none; }
  nav { flex: 1; display: grid; grid-template-columns: repeat(4, 1fr); gap: 0 4px; }
  nav button { justify-content: center; height: 38px; }
  .nav-bar { gap: 6px; }
  nav button { font-size: var(--font-body, 14px); }
}
</style>
