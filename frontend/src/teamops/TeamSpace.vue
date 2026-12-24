<script setup lang="ts">
import { defineAsyncComponent, computed, nextTick, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { BookOpen, ChevronDown, Scale, ChartNoAxesCombined, ClipboardList, Folders, Laptop, ListChecks, Mic2, Network, Plus, RefreshCw, Search } from 'lucide-vue-next'
import { actionsFor, canLead, type Destination } from './teamShortcuts'
import { get } from './api'
import { pollDelay } from './polling'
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
const QuickFind = defineAsyncComponent(() => import('./QuickFind.vue'))
const DecisionCenter = defineAsyncComponent(() => import('./DecisionCenter.vue'))
const PlaybookLibrary = defineAsyncComponent(() => import('./PlaybookLibrary.vue'))
const WeLinkAssistant = defineAsyncComponent(() => import('./WeLinkAssistant.vue'))

const props = defineProps<{ tenant: Tenant; account: string; entry?: string; admin: boolean; initialProject?: string; initialObjective: string; initialTask: string; initialMeeting: string; initialDecision: string; decisionTask: string; captureTask: string }>()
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
const manager = computed(() => directory.value && canLead(directory.value))
const organization = ref<InstanceType<typeof TeamOrganization>>()
const projects = ref<InstanceType<typeof TeamProjects>>()
const meetings = ref<InstanceType<typeof MeetingsPanel>>()
const plan = ref<InstanceType<typeof ExecutionPlan>>()
const finding = ref<'menu' | 'connections'>()
const taskSearch = ref('')
const taskView = ref(0)
const tab = ref<Tab>('mine')
const home = computed<Tab>(() => manager.value ? 'overview' : 'mine')
const secondary = ['decisions', 'library', 'org'] as const
const moreOpen = ref(false)
const more = ref<HTMLElement>()
const trigger = ref<HTMLButtonElement>()
const topLinks = computed(() => [
  { key: home.value, label: '首页' },
  { key: 'tasks', label: '任务' },
  { key: 'meetings', label: '会议' },
  { key: 'projects', label: '项目' },
] as const)
function currentPage(key: Tab) {
  return tab.value === key || (key === 'tasks' && manager.value && tab.value === 'mine')
}
function closeOutside(event: Event) {
  if (!(event.target instanceof Node && more.value?.contains(event.target))) moreOpen.value = false
}
function closeMore() {
  moreOpen.value = false
  trigger.value?.focus()
}
async function expandMore() {
  moreOpen.value = true
  await nextTick()
  more.value?.querySelector<HTMLButtonElement>('.destinations button')?.focus()
}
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
const assistant = ref(props.entry === 'device')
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
        : captureId.value ? 'library' : meetingId.value || props.entry === 'meetings' ? 'meetings' : manager.value ? 'overview' : 'mine'
      if (first && props.initialProject && current.projects.some(p => p.id === props.initialProject)) {
        tab.value = 'projects'
        projectId.value = props.initialProject
      }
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
      finding.value = undefined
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
      timer = setTimeout(() => refresh(retry), retry ? 0 : pollDelay(failures, true, document.hasFocus()))
    }
  }
}
function visibility() {
  if (document.hidden) clearTimeout(timer)
  else void refresh(false)
}

function shortcutKey(e: KeyboardEvent) {
  if (e.defaultPrevented || e.isComposing || e.repeat || e.altKey || e.shiftKey || !(e.metaKey || e.ctrlKey)
      || e.key.toLowerCase() !== 'k' || !directory.value || finding.value) return
  if (e.target instanceof Element && e.target.closest('input,textarea,select,[contenteditable=true]')) return
  if (Array.from(document.querySelectorAll<HTMLElement>('[role=dialog],[role=alertdialog],.el-overlay')).some(n => n.getClientRects().length)) return
  e.preventDefault()
  finding.value = 'menu'
}
onMounted(() => {
  window.addEventListener('keydown', shortcutKey)
  document.addEventListener('pointerdown', closeOutside)
  document.addEventListener('focusin', closeOutside)
  document.addEventListener('visibilitychange', visibility)
  void refresh()
})
onBeforeUnmount(() => {
  window.removeEventListener('keydown', shortcutKey)
  document.removeEventListener('pointerdown', closeOutside)
  document.removeEventListener('focusin', closeOutside)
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
  if (moreOpen.value) closeMore()
  addingMember.value = false
  objectiveProject.value = ''
  pendingOnly.value = false
  taskFilter.value = status
  taskSearch.value = ''
  taskView.value++
  decisionId.value = decisionTaskId.value = captureId.value = ''
  meetingId.value = ''
  projectId.value = ''
  tab.value = next
  scope.value = filter
  window.scrollTo({ top: 0 })
}
// Shortcuts only navigate or open existing forms. Authorization, review and writes stay with those forms.
async function choose(target: Destination) {
  const current = directory.value
  if (!current) return
  const permit = (action: string) => actionsFor(current, props.admin).some(a => a.action === action)
  if (target.action === 'connect' && current.managedProjects.length > 1 && permit('connect')) {
    finding.value = 'connections'
    return
  }
  finding.value = undefined
  switch (target.action) {
    case 'employees':
      if (current.tenant.role !== 'ADMIN') return
      navigate('org')
      await nextTick()
      organization.value?.employees(target.seed)
      return
    case 'tasks':
      if (target.scope.owner && !current.members.some(m => m.username === target.scope.owner && m.enabled && m.accountEnabled !== false)) return
      if (target.scope.unitId && !current.units.some(u => u.id === target.scope.unitId)) return
      navigate('tasks', target.scope, 'ALL')
      taskSearch.value = target.query || ''
      return
    case 'openProject':
      if (current.projects.some(p => p.id === target.id)) {
        navigate('projects')
        projectId.value = target.id
      }
      return
    case 'connectProject':
      if (!current.managedProjects.includes(target.id)) return
      navigate('projects')
      await nextTick()
      projects.value?.connect(target.id)
      return
  }
  const action = target.action
  if (!permit(action)) return
  switch (action) {
    case 'batch': case 'member': case 'invite':
      navigate('org')
      await nextTick()
      organization.value?.[action === 'member' ? 'add' : action]()
      break
    case 'goal':
      if (tab.value !== 'overview') navigate('overview')
      await nextTick()
      plan.value?.start()
      break
    case 'task': compose.value = {}; break
    case 'project': case 'connect':
      navigate('projects')
      await nextTick()
      if (action === 'connect' && current.managedProjects[0]) projects.value?.connect(current.managedProjects[0])
      else projects.value?.create(action === 'connect')
      break
    case 'device': assistant.value = true; break
    case 'capture':
      navigate('meetings')
      await nextTick()
      meetings.value?.capture()
      break
    case 'meetings': navigate('meetings'); break
    case 'decide': decide(); break
    case 'methods': navigate('library'); break
    case 'myWeek': case 'teamWeek':
      navigate(action === 'myWeek' ? 'mine' : 'overview')
      await nextTick()
      explorer.value?.weekly()
      break
    case 'review': navigate('tasks', {}, 'MY_REVIEW'); break
    case 'risk': navigate('tasks', {}, 'RISK'); break
    case 'help': navigate('tasks', {}, 'NEEDS_HELP'); break
    case 'claim': navigate('mine', { owner: props.account }, 'PENDING_CLAIM'); break
    case 'mine': navigate('mine', { owner: props.account }, 'OPEN'); break
  }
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
          <button v-for="item in topLinks" :key="item.key" type="button" :title="tabs[item.key].label"
            :aria-current="currentPage(item.key) ? 'page' : undefined" @click="navigate(item.key)">
            <component :is="tabs[item.key].icon" :size="16" aria-hidden="true"/>{{ item.label }}
          </button>
          <div ref="more" class="more" @keydown.esc.stop.prevent="closeMore">
            <button ref="trigger" type="button" :aria-expanded="moreOpen" aria-controls="team-destinations"
              :class="{ selected: secondary.some(k => k === tab) }" @click="moreOpen = !moreOpen" @keydown.down.prevent="expandMore">
              更多<ChevronDown :size="14" aria-hidden="true"/>
            </button>
            <div v-show="moreOpen" id="team-destinations" class="destinations">
              <button v-for="key in secondary" :key="key" type="button" :aria-current="tab === key ? 'page' : undefined" @click="navigate(key)">
                <component :is="tabs[key].icon" :size="16" aria-hidden="true"/>{{ tabs[key].label }}
              </button>
            </div>
          </div>
        </nav>
        <button type="button" class="find team-btn" aria-label="快速查找" title="快速查找（Ctrl / ⌘ + K）" aria-haspopup="dialog"
          aria-keyshortcuts="Control+k Meta+k" @click="finding = 'menu'">
          <Search :size="16"/><span>快速查找</span>
        </button>
        <TeamNotices :tenant="tenant.id" :directory="directory" :revision="snapshot" @task="inspect"
          @meeting="meeting" @decision="decide" @org="navigate('org')" @brief="briefProject = $event"
          @progress="navigate('tasks', { projectId: $event }, 'WEEK')" @risk="navigate('tasks', { projectId: $event }, 'RISK')" @project="navigate('projects'); projectId = $event"/>
      </div>
    </div>
    <QuickFind v-if="finding" :directory="directory" :admin="admin" :connections="finding === 'connections'"
      @choose="choose" @back="finding = 'menu'" @close="finding = undefined"/>
    <main class="frame">
      <header class="title">
        <div class="heading">
          <h1 class="ux-page-title">{{ tabs[tab].label }}</h1>
          <button v-if="manager && (tab === 'tasks' || tab === 'mine')" class="team-link task-switch" type="button"
            @click="navigate(tab === 'tasks' ? 'mine' : 'tasks')">{{ tab === 'tasks' ? '我的任务' : '全部任务' }}</button>
          <span v-else class="team-muted">{{ roleLabels[directory.tenant.role] }}</span>
        </div>
        <div class="actions">
          <button class="sync" type="button" :title="issue ? '同步中断，点击重试' : '每 3 秒检查更新，点击立即刷新'"
            aria-label="刷新团队数据" :disabled="syncing" @click="refresh()">
            <RefreshCw :size="14"/><span>{{ issue ? '同步中断' : asOf + ' 同步' }}</span>
          </button>
          <ExecutionPlan ref="plan" v-if="manager && tab === 'overview'" :directory="directory" :actor="account" :revision="snapshot" @changed="refresh()"/>
          <button v-if="['overview','mine','tasks','meetings'].includes(tab)" type="button" class="team-btn assistant"
            aria-haspopup="dialog" @click="assistant = true">
            <Laptop :size="16"/>{{ tab === 'meetings' ? '从 WeLink 导入' : '桌面助手' }}
          </button>
          <button v-if="manager && ['overview','mine','tasks'].includes(tab)" type="button" class="team-btn primary" @click="explorer?.create()">
            <Plus :size="16"/>新建任务
          </button>
        </div>
      </header>
      <TodayPanel v-if="tab === 'overview' || (tab === 'mine' && !manager)" :directory="directory" :actor="account"
        :revision="snapshot" @open="inspect" @decision="decide" @drill="navigate('tasks', {}, $event)"
        @brief="briefProject = $event" @project="navigate('projects'); objectiveProject = projectId = $event" @meetings="navigate('meetings')" @meeting="meeting"/>
      <TeamOrganization ref="organization" v-if="tab === 'org'" :start-adding="addingMember" :directory="directory" :account="account" :admin="admin"
        @changed="refresh()" @accounts="emit('accounts')" @drill="navigate('tasks', $event)" @create="compose = $event"/>
      <template v-else-if="tab === 'projects'">
        <p v-if="projectError" class="team-alert" role="alert">任务统计暂时不可用。{{ projectError }}</p>
        <TeamProjects ref="projects" :initial-objective="objectiveProject" :revision="snapshot" :directory="directory" :account="account" :groups="groups" :project-id="projectId" @clear="projectId = ''"
          @task="inspect" @meeting="openDraft" @queued="navigate('meetings'); refresh()"
          @changed="refresh()" @drill="navigate('tasks', $event)" @create="compose = $event"/>
      </template>
      <MeetingsPanel ref="meetings" :key="tenant.id" v-else-if="tab === 'meetings'" :directory="directory" :tenant="tenant.id" :actor="account"
        :meeting-id="meetingId" :revision="snapshot" @changed="refresh()" @open="inspect" @saved="saved"/>
      <DecisionCenter v-else-if="tab === 'decisions'" :key="decisionId + '/' + decisionTaskId + '/' + pendingOnly" :pending-only="pendingOnly"
        :initial-id="decisionId" :task-id="decisionTaskId" :directory="directory" :actor="account" :revision="snapshot"
        @open="inspect" @changed="refresh()"/>
      <PlaybookLibrary v-else-if="tab === 'library'" :directory="directory" :actor="account" :revision="snapshot"
        @open="inspect" @changed="refresh()" @create="compose = $event"/>
      <TaskExplorer v-else :actor="account" :initial-filter="taskFilter" :initial-search="taskSearch" :admin="admin" ref="explorer" :key="tab + ':' + taskView" @shortcut="choose" :mode="tab" :directory="directory" :revision="snapshot" :scope="scope"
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
.find { flex: none; border: 0; padding: 6px 8px; box-shadow: none; margin-left: auto; color: #526782; }
nav { min-width: 0; gap: clamp(10px, 1.8vw, 26px); overflow: visible; }
nav button { color: #58697e; gap: 7px; padding: 0 2px; height: 52px; background: none; white-space: nowrap; border: 0; border-bottom: 2px solid transparent; }
nav button.selected, nav button[aria-current], nav button:hover { color: #215fc8; }
nav button.selected, nav button[aria-current] { border-color: currentColor; font-weight: 650; }
nav button:focus-visible { outline: 2px solid #215fc8; outline-offset: -2px; }
.more { position: relative; }
.destinations { position:absolute; z-index: 50; right:0; top:calc(100% + 4px); width: 152px; padding:6px; border:1px solid #dfe5ed; border-radius:12px; background: white; box-shadow: 0 8px 28px #152d531c; }
nav .destinations button { justify-content:flex-start; width:100%; height:42px; border:0; border-radius:7px; padding:0 12px; gap:10px }
nav .destinations button:hover, nav .destinations button[aria-current] { background:#edf4ff }
.task-switch { min-height:36px; padding: 4px; }
.title { padding-block: clamp(18px, 2vw, 28px); }
.title h1 { font-size: var(--font-page-title, 22px); letter-spacing: -.4px; margin: 0; font-weight: 680; color: var(--text-strong); }
.heading { gap: 14px; }
.heading span { padding-left: 14px; border-left: 1px solid #d1dae5; line-height: 1.1; }
.actions { gap: 18px; flex-wrap: wrap; justify-content: flex-end; }
.assistant { line-height: 1.5; }
.sync { font-size: 12px; padding: 8px 0; gap: 7px; color: #637589; background: transparent; border: none; font-variant-numeric: tabular-nums; }
.sync:hover { color: #215fc8; }
@media (max-width: 950px) {
  .find { padding: 8px; width: 36px; }
  .heading span, .sync span, .find span, nav > button svg { display: none; }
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
  .more > button { width: 100%; gap: 1px; }
  .find { padding: 0; }
  nav { flex: 1; display: grid; grid-template-columns: repeat(5, minmax(0, 1fr)); gap: 0; }
  nav button { justify-content: center; height: 38px; }
  .nav-bar { gap: 6px; }
  nav button { font-size: var(--font-body, 14px); }
  .more > button svg { display:none; }
}
</style>
