<script setup lang="ts">
import DesktopUpdateBadge from "./DesktopUpdateBadge.vue"
import { defineAsyncComponent, computed, nextTick, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { FileText, Folders, Laptop, ListChecks, Mic2, Plus, RefreshCw, Search, SunMedium, UsersRound } from 'lucide-vue-next'
import { actionsFor, canAssignTasks, canLead, managementScopeKey, personalTeamEntry, personalTeamFilter,
  teamLanding, withoutWorkloadEntry, type Destination } from './teamShortcuts'
import { roleLabels } from './labels'
import { get } from './api'
import { pollDelay } from './polling'
import type { Directory, Group, Task, TaskPage, TaskScope, Tenant } from './types'
import type { MethodEntry, PlaybookTask } from './playbooks'
import TaskExplorer from './TaskExplorer.vue'
import TeamNotices from './TeamNotices.vue'
import TeamOrganization from './TeamOrganization.vue'
import TeamProjects from './TeamProjects.vue'
import MeetingsPanel from './MeetingsPanel.vue'
import MeetingPrep from './MeetingPrep.vue'
import TaskComposer from './TaskComposer.vue'
import TaskDetailPanel from './TaskDetailPanel.vue'
import TeamWorkload from './TeamWorkload.vue'
import type { TaskIntent } from './workload'
import TodayPanel from './TodayPanel.vue'

import ExecutionPlan from './ExecutionPlan.vue'
const QuickFind = defineAsyncComponent(() => import('./QuickFind.vue'))
const DecisionCenter = defineAsyncComponent(() => import('./DecisionCenter.vue'))
const PlaybookLibrary = defineAsyncComponent(() => import('./PlaybookLibrary.vue'))
const WeLinkAssistant = defineAsyncComponent(() => import('./WeLinkAssistant.vue'))

const props = defineProps<{ tenant: Tenant; account: string; entry?: string; admin: boolean; initialProject?: string; initialObjective: string; initialTask: string; initialMeeting: string; initialDecision: string; decisionTask: string; captureTask: string }>()
const emit = defineEmits<{ accounts: []; reload: [] }>()
const tabs = {
  overview: '团队进展', workload: '团队分工', tasks: '团队任务', decisions: '决策记录',
  meetings: '会议', projects: '项目', library: '项目方法库', org: '组织与成员',
}
type Tab = keyof typeof tabs
const directory = shallowRef<Directory>()
const explorer = ref<InstanceType<typeof TaskExplorer>>()
const manager = computed(() => directory.value && canLead(directory.value))
const canAssign = computed(() => directory.value && canAssignTasks(directory.value))
const managementKey = computed(() => directory.value ? managementScopeKey(directory.value) : '')
const organization = ref<InstanceType<typeof TeamOrganization>>()
const projects = ref<InstanceType<typeof TeamProjects>>()
const meetings = ref<InstanceType<typeof MeetingsPanel>>()
const plan = ref<InstanceType<typeof ExecutionPlan>>()
const finding = ref<'menu' | 'connections'>()
const taskSearch = ref('')
const taskView = ref(0)
const tab = ref<Tab>('tasks')
const taskMine = ref(false)
const home = computed<Tab>(() => manager.value ? 'overview' : 'tasks')
const topLinks = computed(() => [
  { key: home.value, label: manager.value ? '今日' : '团队任务', icon: manager.value ? SunMedium : ListChecks },
  ...(canAssign.value ? [{ key: 'workload', label: '团队分工', icon: UsersRound }] as const : []),
  { key: 'projects', label: '项目', icon: Folders },
  { key: 'meetings', label: '会议', icon: Mic2 },
] as const)
const section = computed(() => {
  if (tab.value === 'library') return 'projects'
  if (['decisions', 'overview', 'tasks'].includes(tab.value)) return home.value
  return tab.value
})
const related = computed<{ key: Tab; label: string } | undefined>(() => {
  switch (tab.value) {
    case 'tasks': return manager.value ? { key: 'overview', label: '返回团队进展' } : { key: 'decisions', label: '决策记录' }
    case 'projects': return { key: 'library', label: '项目方法库' }
    case 'library': return { key: 'projects', label: '返回项目' }
    case 'decisions': case 'org': return { key: home.value, label: manager.value ? '返回今日' : '返回团队任务' }
  }
})
const groups = shallowRef<Group[]>()
const projectError = ref('')
const snapshot = ref(0)
const objectiveProject = ref('')
const projectId = ref('')
const pendingOnly = ref(false)
const decisionId = ref(props.initialDecision)
const decisionTaskId = ref(props.decisionTask)
const captureId = ref(props.captureTask)
const methodEntry = ref<MethodEntry>('LIBRARY')
const taskFilter = ref('')
const taskId = ref(props.initialTask)
const workload = ref<InstanceType<typeof TeamWorkload>>()
const taskIntent = ref<TaskIntent>()
function prepareAction(intent: TaskIntent) {
  taskIntent.value = intent
  taskId.value = intent.id
}
watch(taskId, id => { if (id !== taskIntent.value?.id) taskIntent.value = undefined })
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
      const wasAssignable = canAssign.value
      if (JSON.stringify(current) !== JSON.stringify(directory.value)) directory.value = current
      if (first) {
        tab.value = decisionId.value || decisionTaskId.value ? 'decisions'
          : captureId.value ? 'library' : meetingId.value || props.entry === 'meetings' ? 'meetings'
          : teamLanding(current, props.entry)
        taskMine.value = tab.value === 'tasks' && personalTeamEntry(props.entry)
        if (props.entry === 'workload' && !canAssign.value) {
          const url = withoutWorkloadEntry(location.hash, current.tenant.id)
          if (url) history.replaceState(history.state, '', url)
        }
      }
      if (first && props.initialProject && current.projects.some(p => p.id === props.initialProject)) {
        tab.value = 'projects'
        projectId.value = props.initialProject
      }
      if (first && props.initialObjective && current.projects.some(p => p.id === props.initialObjective)) {
        tab.value = 'projects'
        objectiveProject.value = projectId.value = props.initialObjective
      }
      if (wasAssignable && !canAssign.value) {
        compose.value = null
        if (finding.value === 'connections') finding.value = undefined
      }
      if ((!manager.value && tab.value === 'overview') || (!canAssign.value && tab.value === 'workload')
          || (wasAssignable && !canAssign.value && tab.value === 'tasks')) {
        taskIntent.value = undefined
        taskId.value = ''
        navigate(home.value)
      }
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
watch(() => props.tenant.role, () => { void refresh() })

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
  document.addEventListener('visibilitychange', visibility)
  void refresh()
})
onBeforeUnmount(() => {
  window.removeEventListener('keydown', shortcutKey)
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
  if ((next === 'workload' && !canAssign.value) || (next === 'overview' && !manager.value)) next = home.value
  addingMember.value = false
  methodEntry.value = 'LIBRARY'
  objectiveProject.value = ''
  pendingOnly.value = false
  // A project or team drill-down may include finished work. Only the default
  // team landing should start with the open queue.
  taskFilter.value = status || (next === 'tasks' && (filter.owner || filter.unitId || filter.projectId) ? 'ALL' : '')
  taskMine.value = false
  taskSearch.value = ''
  taskView.value++
  decisionId.value = decisionTaskId.value = captureId.value = ''
  meetingId.value = ''
  projectId.value = ''
  if (next === 'workload' || tab.value === 'workload' || personalTeamEntry(props.entry)) {
    // Keep a shareable team link without remounting the workbench on hashchange.
    const link = new URLSearchParams({ tenant: props.tenant.id })
    if (next === 'workload') link.set('entry', next)
    history.replaceState(history.state, '', '#/team?' + link)
  }
  tab.value = next
  scope.value = filter
  window.scrollTo({ top: 0 })
}
defineExpose({ ready: computed(() => !!directory.value), openOrganization: () => navigate('org'), openDesktop: () => choose({ action: 'device' }) })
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
    case 'workloadView': case 'workload':
      if (!canAssign.value) return
      if (tab.value !== 'workload') navigate('workload')
      await nextTick()
      workload.value?.reveal(target.action === 'workloadView' ? target.request : undefined)
      return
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
    case 'teamWeek':
      navigate('overview')
      await nextTick()
      if (tab.value === 'overview' && manager.value) void explorer.value?.weekly()
      break
    case 'review': navigate('tasks', {}, 'MY_REVIEW'); break
    case 'risk': navigate('tasks', {}, 'RISK'); break
    case 'help': navigate('tasks', {}, 'NEEDS_HELP'); break
    case 'claim': case 'mine': case 'myWeek': {
      const {scope, status} = personalTeamFilter(action, props.account)
      navigate('tasks', scope, status)
      taskMine.value = true
      if (action === 'myWeek') {
        await nextTick()
        if (tab.value === 'tasks' && taskMine.value) void explorer.value?.weekly()
      }
      break
    }
  }
}
function decide(id = '', fromTask = '') {
  taskId.value = ''
  navigate('decisions')
  pendingOnly.value = !id && !fromTask
  decisionId.value = id
  decisionTaskId.value = fromTask
}
function methods(entry: MethodEntry) {
  navigate('library')
  methodEntry.value = entry
}
function capture(id: string) {
  taskId.value = ''
  captureId.value = id
}
function meeting(id: string) {
  taskId.value = ''
  if (tab.value !== 'meetings') navigate('meetings')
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
    <Teleport to="#team-navigation">
      <div class="nav-bar">
        <nav aria-label="团队工作台">
          <button v-for="item in topLinks" :key="item.key" type="button" :title="item.label"
            :aria-current="section === item.key ? 'page' : undefined" @click="navigate(item.key)">
            <component :is="item.icon" :size="16" aria-hidden="true"/>{{ item.label }}
          </button>
        </nav>
        <button type="button" class="find team-btn" aria-label="快速查找" title="快速查找（Ctrl / ⌘ + K）" aria-haspopup="dialog"
          aria-keyshortcuts="Control+k Meta+k" @click="finding = 'menu'">
          <Search :size="16"/><span>快速查找</span>
        </button>
        <button class="team-icon" type="button" aria-label="桌面助手" title="桌面助手" aria-haspopup="dialog" @click="assistant = true">
          <DesktopUpdateBadge :actor="account"/>
        </button>
        <TeamNotices :actor="account" :tenant="tenant.id" :directory="directory" :revision="snapshot" @task="inspect"
          @meeting="meeting" @decision="decide" @org="navigate('org')" @brief="briefProject = $event"
          @progress="navigate('tasks', { projectId: $event }, 'WEEK')" @risk="navigate('tasks', { projectId: $event }, 'RISK')" @project="navigate('projects'); projectId = $event"/>
      </div>
    </Teleport>
    <QuickFind v-if="finding" :directory="directory" :admin="admin" :connections="finding === 'connections'"
      @choose="choose" @back="finding = 'menu'" @close="finding = undefined"/>
    <main class="frame">
      <header class="title">
        <div class="heading">
          <h1 class="ux-page-title">{{ tabs[tab] }}</h1>
          <span v-if="tab === 'workload'" class="current-role">{{ directory.tenant.role === 'MEMBER' && directory.managedProjects.length ? '项目负责人' : roleLabels[directory.tenant.role] }}</span>
          <button v-if="related" class="team-link task-switch" type="button" @click="navigate(related.key)">{{ related.label }}</button>
        </div>
        <div class="actions">
          <button v-if="tab === 'tasks' && !manager" type="button" class="team-link task-switch" data-testid="team-tasks-home" @click="explorer?.personalWeekly()">
            <FileText :size="16" aria-hidden="true"/>我的周报
          </button>
          <button class="sync" type="button" :title="issue ? '同步中断，点击重试' : '上次同步 ' + asOf + '，点击立即刷新'"
            aria-label="刷新团队数据" :disabled="syncing" @click="refresh()">
            <RefreshCw :size="16"/><span v-if="issue">同步中断</span>
          </button>
          <ExecutionPlan ref="plan" v-if="canAssign && tab === 'overview'" :directory="directory" :actor="account" :revision="snapshot" @changed="refresh()"/>
          <button v-if="tab === 'meetings'" type="button" class="team-btn assistant"
            aria-haspopup="dialog" @click="assistant = true">
            <Laptop :size="16"/>从 WeLink 导入
          </button>
          <button v-if="canAssign && ['overview','tasks','workload'].includes(tab)" type="button" class="team-btn primary" @click="explorer?.create()">
            <Plus :size="16"/>新建任务
          </button>
        </div>
      </header>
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
      <PlaybookLibrary v-else-if="tab === 'library'" :initial-entry="methodEntry" :directory="directory" :actor="account" :revision="snapshot"
        @open="inspect" @changed="refresh()" @create="compose = $event"/>
      <TaskExplorer v-else :actor="account" :initial-mine="taskMine" :initial-filter="taskFilter" :initial-search="taskSearch" :admin="admin" ref="explorer" :key="tab + ':' + taskView + ':' + managementKey" @shortcut="choose" @act="prepareAction" :mode="tab" :directory="directory" :revision="snapshot" :scope="scope"
        @open="inspect" @decisions="decide()" @create="compose = $event" @org="navigate('org'); addingMember = true" @project="navigate('projects')" @meetings="navigate('meetings')" @changed="refresh()">
        <template #today="{ counts, openQueue, analyze, shownTasks, selectedQueue, assess, assessmentLabel }">
          <TodayPanel v-if="tab === 'overview' && manager" :directory="directory" :actor="account"
            :revision="snapshot" :counts="counts" :shown-tasks="shownTasks" :selected-queue="selectedQueue" :analyze="analyze" @workload="navigate('workload')" @weekly="explorer?.weekly()" @act="prepareAction" @methods="methods" @open="inspect" @decision="decide" @decisions="navigate('decisions')"
            @drill="openQueue"
            @brief="briefProject = $event" @project="navigate('projects'); objectiveProject = projectId = $event" @meetings="navigate('meetings')" @meeting="meeting"/>
          <button v-if="tab === 'tasks' && !manager && counts?.ACCEPTED_THIS_WEEK && directory.projects.length"
            type="button" class="team-link capture-week" @click="methods('WEEK')">从本周验收整理经验</button>
          <TeamWorkload v-if="tab === 'workload' && canAssign" ref="workload" :directory="directory" :actor="account" :revision="snapshot"
            :assessment-label="assessmentLabel" @assess="assess"
            @open="inspect" @act="prepareAction" @create="compose = $event" @weekly="explorer?.weekly($event)"/>
        </template>
      </TaskExplorer>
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
      :task-id="taskId" :intent="taskIntent" :revision="snapshot" @close="taskId = ''" @create="subtask" @open="inspect" @decide="decide('', $event)" @capture="capture" @meeting="meeting" @saved="saved"/>
  </template>
</template>

<style scoped>
.frame { max-width: 1340px; margin: 0 auto; padding-inline: clamp(16px, 3vw, 40px); }
main.frame { padding-bottom: 60px; }
.nav-bar, nav, nav button, .title, .heading, .actions, .sync { display: flex; align-items: center; }
.nav-bar, .title { justify-content: space-between; gap: 12px; }
.find { flex: none; border: 0; padding: 6px 8px; box-shadow: none; margin-left: auto; color: #526782; }
nav { min-width: 0; gap: clamp(10px, 1.8vw, 26px); overflow: visible; }
nav button { color: #58697e; gap: 7px; padding: 0 2px; height: 56px; background: none; white-space: nowrap; border: 0; border-bottom: 2px solid transparent; }
nav button[aria-current], nav button:hover { color: #215fc8; }
nav button[aria-current] { border-color: currentColor; font-weight: 650; }
nav button:focus-visible { outline: 2px solid #215fc8; outline-offset: -2px; }
.current-role { color: #526782; font-size: var(--font-body, 14px); }
.heading .current-role { background:#eaf1fc; padding:3px 8px; border-radius:6px; color:#255991; }
.task-switch { min-height:36px; padding: 4px; }
.capture-week { justify-self:start; min-height:36px; }
.title { flex-wrap: wrap; padding-block: 14px; }
.title h1 { font-size: var(--font-page-title, 22px); letter-spacing: -.4px; margin: 0; font-weight: 680; color: var(--text-strong); }
.heading { gap: 14px; flex-wrap: wrap; }
.actions { gap: 10px; flex-wrap: wrap; justify-content: flex-end; }
.assistant { line-height: 1.5; }
.sync { justify-content:center; min-width:36px; min-height:36px; font-size: 12px; padding: 8px; gap: 7px; color: #637589; background: transparent; border: none; font-variant-numeric: tabular-nums; }
.sync:hover { color: #215fc8; background:var(--surface-hover); border-radius:8px; }
@container team-navigation (max-width: 610px) {
  .find { padding: 8px; width: 36px; }
  .find span, nav > button svg { display: none; }
  nav { gap: 15px; }
  nav button { height: 46px; }
}
@media (max-width: 550px) {
  .title { gap: 8px; }
  .actions { gap: 5px; margin-left: auto }
  .actions :deep(.team-btn) { padding-inline: 8px }
  .assistant svg { display: none; }
}
@container team-navigation (max-width: 415px) {
  .find { padding: 0; }
  nav { flex: 1; justify-content: space-around; gap: 0; }
  nav button { justify-content: center; height: 38px; }
  .nav-bar { gap: 6px; }
  .nav-bar :deep(.bell span) { display: none; }
  nav button { font-size: var(--font-body, 14px); }
}
</style>
