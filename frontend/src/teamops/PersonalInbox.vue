<script setup lang="ts">
import { computed, defineAsyncComponent, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { UsersRound, ChevronRight, CircleAlert, RefreshCw, Search, SlidersHorizontal } from 'lucide-vue-next'
import { useOfficeRooms } from '../stores/officeRooms'
import type { WorkspaceResource } from '../api/client'
import { useDailyResults, type DraftResult } from '../stores/dailyResults'
import { draftKey, morningRows, panelKey, type Morning } from './morning'
import { currentChoice, dayRows, teamKey, workRow, workQueues, workPageSize, type WorkQueue, type DayChoice } from './dayFocus'
import { workKey } from './weTaskWork'
import { canAssist } from './personalEvidence'
import type { TaskDetail } from './types'
import { get, post, clearWrites } from './api'
import { pollDelay } from './polling'
import { decisionLabel } from './decisions'
import { dateTime, statusLabels } from './labels'
import { filters, inboxFilters, inboxKey, inboxStep, nextInboxTask, personalDestination,
  type Filter, type InboxItem, type InboxPage, type TaskRef } from './personal'
import type { SnapshotPurpose } from '../domain/dailyIntake'
import { closingSnapshot } from './dayClosing'
import { inboxBadge, weTaskPageSize, type WeTaskInboxPage } from './weTaskInbox'
import { usePersonalWeTask } from './usePersonalWeTask'
import AgentReceipts from './AgentReceipts.vue'
import WeTaskInbox from './WeTaskInbox.vue'
import type { Directory, Task } from './types'
import TeamPager from './TeamPager.vue'
import TeamAutoDrafts from './TeamAutoDrafts.vue'
import './team.css'
import './forms.css'

const PersonalAgenda = defineAsyncComponent(() => import('./PersonalAgenda.vue'))
const PersonalWeekly = defineAsyncComponent(() => import('./PersonalWeekly.vue'))
const calendar = ref(false)
const weekly = ref(false)
const CanvasReviews = defineAsyncComponent(() => import('../components/CanvasReviews.vue'))
const InboxDecision = defineAsyncComponent(() => import('./InboxDecision.vue'))
const WeTaskDetail = defineAsyncComponent(() => import('./WeTaskDetail.vue'))
const TaskDetailPanel = defineAsyncComponent(() => import('./TaskDetailPanel.vue'))
const TaskComposer = defineAsyncComponent(() => import('./TaskComposer.vue'))
const props = defineProps<{ account: string; projectId: string; outputs: WorkspaceResource[]; home?:boolean; landing?:boolean }>()
const emit = defineEmits<{
  count: [value: number | null, hint: string, weTask: boolean, hasTeams: boolean]
  result:[row:DraftResult]; closing:[text:string,purpose:SnapshotPurpose]; assist: [target: TaskRef, task: Task]; meeting: [destination: string]; opened: []
}>()
const roles = { OWNER: '我负责', REVIEWER: '我验收', DEPUTY: '我代理验收', COLLABORATOR: '我协作', CREATOR: '我的草稿' }
const result = shallowRef<InboxPage>()
const page = ref(1), size = 15
const filter = ref<Filter>('ALL')
const loadedFilter = ref<Filter>('ALL')
const open = ref(false), issue = ref(''), loading = ref(false)
const searchText = ref(''), keyword = ref('')
const target = shallowRef<TaskRef>(), directory = shallowRef<Directory>(), parent = shallowRef<Task>()
const directIntent = ref<{id:string; version:number; action:'PROGRESS'|'BLOCK'|'GUIDANCE'|'SUBMIT'}>()
const privacyKey = 'finflow.home.hideDetails.' + props.account
function hiddenByPreference() {
  try { return localStorage.getItem(privacyKey)==='yes' } catch { return false }
}
const hidden = ref(hiddenByPreference())
const preview = computed(()=>!!props.home && !open.value && !hidden.value)
const loadedPreview = ref(false)
const queue = ref<WorkQueue>('FOCUS')
const queuePage = ref(1)
const filtering = computed(()=>preview.value && props.landing && queue.value!=='FOCUS')
const switching = ref(false)
// Search and the full inbox keep their own cursors. A filtered task page is
// never reused as an unfiltered snapshot for planning, AI or the next account.
function resetQueue(){
  queue.value='FOCUS'
  queuePage.value=1
  switching.value=false
}
function workQueue(key:WorkQueue, number=1) {
  if(!props.landing || !preview.value || choicePending.value || closing.value) return
  queue.value=key
  queuePage.value=number
  switching.value=true
  dayIssue.value=''
  handled.value.clear()
  ++scopeRevision
  void refresh(true)
}
function myWeek(){
  if (props.landing && preview.value && result.value?.hasTeams) weekly.value=true
}
const choicePending = ref(false)
const closing = ref(false)
let scopeRevision = 0
watch([preview, () => props.projectId, () => props.account], () => { scopeRevision++ }, {flush:'sync'})
const dayIssue = ref('')
const ticket = ref('')
const detailIssue = ref(''), revision = ref(0)
let timer: ReturnType<typeof setTimeout>
let generation = 0, selection = 0, failures = 0
let disposed = false
const decision = shallowRef<TaskRef>()
const decisionPage = ref(1)
const decisionTotal = computed(() => result.value?.decisions?.total ?? 0)
const showDecisions = computed(() => decisionTotal.value > 0 && filter.value !== 'AI_ATTENTION')
const taskTotal = computed(() => result.value?.counts.ALL ?? 0)
const office = useOfficeRooms()
const officeItems = computed(() => [...office.invitations.value, ...office.rooms.value.filter(room => room.mine && room.state === 'ACTIVE')])
const pending = computed(() => taskTotal.value + decisionTotal.value + office.invitations.value.length)
function joinRoom(id: string) {
  open.value = false
  office.open(id)
}
const { data: weTask, failed: weTaskFailed, page: weTaskPage, reviewOnly, loading: weTaskLoading,
  load: loadWeTask, open: openWeTask } = usePersonalWeTask(undefined, () => open.value || Boolean(ticket.value))
const combined = ref(false)
watch([result, issue, weTask, weTaskFailed, office.invitations], () => {
  if (weTask.value || weTaskFailed.value) combined.value = !!weTask.value?.enabled || weTaskFailed.value
  if (open.value && !result.value && !issue.value) return
  if (!weTask.value && weTaskLoading.value) return
  const badge = inboxBadge(result.value, !!issue.value, weTask.value, weTaskFailed.value)
  const invitations = office.invitations.value.length
  emit('count', invitations ? (badge.count ?? 0) + invitations : badge.count,
    invitations ? '协同编辑 ' + invitations + ' 项' : badge.hint, badge.enabled, !!result.value?.hasTeams)
})
const currentTicket = computed(()=>weTask.value?.items.find(t=>'wetask:'+workKey(t)===ticket.value &&
  weTask.value?.sources.some(s=>s.tenantId===t.tenantId && s.state==='READY')))
const ticketSource = computed(()=>weTask.value?.sources.find(s=>s.tenantId===currentTicket.value?.tenantId))
watch(currentTicket,(current,previous)=>{
  if (!current && previous && ticket.value) {
    ticket.value=''
    dayIssue.value='工单状态或访问范围已变化，请从全部待办重新核对。'
  }
})
const drafts=useDailyResults()
const panel=shallowRef<Morning>()
const panelIssue=ref('')
let morningSeq=0, nextRead=0
function clearPanel(){
  ++morningSeq
  panel.value=undefined
  panelIssue.value=''
  nextRead=0
}
watch(preview, clearPanel, {flush:'sync'})
async function readPanel(){
  if (disposed || document.hidden || !preview.value || filtering.value || !result.value?.hasTeams || issue.value) return
  const seq=++morningSeq
  nextRead=Date.now()+90000+Math.random()*30000
  try{
    const data=await get<Morning>('', '/inbox/morning')
    if (seq!==morningSeq || disposed || document.hidden) return
    if (data.actor!==props.account) { clearPanel(); return }
    panel.value=data
    panelIssue.value=''
  }catch{
    if (seq!==morningSeq || disposed) return
    panel.value=undefined
    panelIssue.value='纪要和协调事项暂未同步。'
    nextRead=Date.now()+30000
  }
}
function retryDay(){
  dayIssue.value=''
  void refresh(true)
  if (drafts.issue) void drafts.sync()
  if (weTaskFailed.value) void loadWeTask()
}
const day = computed(()=>{
  const remote = weTaskPage.value===1 && !reviewOnly.value && !keyword.value && !weTaskFailed.value ? weTask.value : undefined
  const page = loadedPreview.value && !issue.value ? result.value : undefined
  const problem = issue.value ? '团队待办未能更新，请打开全部待办重试。' :
    weTaskFailed.value || remote?.sources.some(s=>!['CHECKING','READY'].includes(s.state)) ?
      '部分 WeTask 待办暂不可用，请在全部待办核对连接。' : ''
  const now=Date.now()
  const mine=drafts.actor===props.account ? drafts : undefined
  const rows=!preview.value || switching.value ? [] : filtering.value
    ? (page?.items ?? []).map(item=>workRow(item,now))
    : morningRows({actor:props.account,now,page,remote,panel:panel.value,withWaiting:props.landing,
      drafts:mine,rooms:office.invitations.value})
  return {
    rows, hidden:hidden.value, more:!filtering.value && !!panel.value?.more,
    queue:queue.value, queues:workQueues(page?.counts,queue.value), page:queuePage.value, total:page?.total ?? 0,
    switching:switching.value, filtered:!!filtering.value,
    canClose:!!dayRows(page,remote,now).length || !!panel.value?.items.length,
    closing:closing.value,pending:choicePending.value || closing.value || switching.value,
    issue:dayIssue.value || problem || panelIssue.value || mine?.issue || '',
    count:pending.value + (weTask.value?.allTotal ?? weTask.value?.total ?? 0) + (result.value?.canvasReviews??0),
    hasDrafts:!!(mine?.rows.length || mine?.active.length),
    hasTeams:!!result.value?.hasTeams
  }
})
function toggleDay() {
  hidden.value=!hidden.value
  try { localStorage.setItem(privacyKey,hidden.value?'yes':'no') } catch { /* In this tab only. */ }
}
// Never build a report from a stale drawer, search results or a previous scope.
// Reading does not refresh the external system, mutate tasks or start a model.
async function closeDay(purpose:SnapshotPurpose='closing') {
  if (!preview.value || filtering.value || day.value.pending || !day.value.rows.length) return
  const revision=scopeRevision
  const active=()=>!disposed && preview.value && scopeRevision===revision
  dayIssue.value=''
  closing.value=true
  try {
    const [remote, page, extra]=await Promise.all([
      post<WeTaskInboxPage>('', '/my-wetask-inbox', {page:1,size:weTaskPageSize,refresh:false})
        .catch((error)=>{ if ([401,403].includes(error?.status)) throw error }),
      get<InboxPage>('', '/inbox/focus', {watch:'false'}),
      panel.value?.items.length ? get<Morning>('', '/inbox/morning') : undefined
    ])
    if (!active()) return
    const text=closingSnapshot(page,remote || undefined,Date.now(),props.account,extra)
    if (text) emit('closing',text,purpose)
    else {
      dayIssue.value='当前没有可核实的待办。可打开全部待办核对，或直接用自己的资料起草。'
      void refresh(true)
    }
  } catch {
    if (active()) dayIssue.value='未能核对最新待办，未带入旧内容。请打开全部待办核对后重试。'
  } finally { closing.value=false }
}
async function choose(row:DayChoice) {
  if (day.value.pending || !preview.value || !currentChoice(day.value.rows,row)) return
  dayIssue.value=''
  if (row.key.startsWith('draft:')) {
    const item=[...drafts.rows,...drafts.active].find(r=>draftKey(r)===row.key)
    if (item && drafts.actor===props.account) emit('result',item)
    return
  }
  if (row.key==='canvas') { show(); return }
  if (row.key.startsWith('office:')) {
    const room=office.invitations.value.find(r=>'office:'+r.id===row.key && r.version===row.version)
    if(room) joinRoom(room.id)
    return
  }
  const extra=panel.value?.items.find(r=>panelKey(r)===row.key && r.version===row.version)
  if (!filtering.value && extra && row.action==='open' && panel.value?.actor===props.account) {
    if(extra.kind==='MINUTES') emit('meeting','/team?'+new URLSearchParams({tenant:extra.tenantId,meeting:extra.id}))
    else {
      inspect(extra)
      if (extra.reason==='NEEDS_HELP')
        directIntent.value={id:extra.id,version:extra.version,action:'GUIDANCE'}
    }
    return
  }
  if (row.key.startsWith('wetask:')) {
    ticket.value=row.key
    return
  }
  const request=result.value?.decisions?.items.find(d=>'decision:'+inboxKey(d)===row.key)
  if (request) {
    decision.value={tenantId:request.tenantId,id:request.id}
    return
  }
  const item=result.value?.items.find(t=>teamKey(t)===row.key)
  if (!item) return
  if (row.action==='assist') {
    const round=++selection
    choicePending.value=true
    try {
      const {task}=await get<TaskDetail>(item.tenantId,'/tasks/'+encodeURIComponent(item.id))
      if (disposed || round!==selection || !preview.value) return
      if (task.version!==item.version || !canAssist(task,props.account) || !currentChoice(day.value.rows,row)) {
        dayIssue.value='任务或委派已变化，请按最新要求重新选择。'
        void refresh(true)
        return
      }
      emit('assist',{id:item.id,tenantId:item.tenantId},task)
    } catch {
      if (round===selection && !disposed) {
        dayIssue.value='暂时无法核对这项工作，请打开全部待办重新确认。'
        void refresh(true)
      }
    } finally { choicePending.value=false }
    return
  }
  inspect(item)
  if (row.version && (row.action==='progress' || row.action==='block' || row.action==='submit')) {
    directIntent.value={id:item.id,version:row.version,action:row.action==='progress'?'PROGRESS':row.action==='submit'?'SUBMIT':'BLOCK'}
  }
}
const expanded = ref(false)
const options = computed(() => result.value && inboxFilters(result.value.counts, filter.value, expanded.value))
// Offer a next task only after a fresh read, and never claim it on navigation.
const handled = ref(new Set<string>())
const waitingForSave = ref(false)
const suggested = computed(() => result.value && !issue.value && !waitingForSave.value && !switching.value &&
  ((open.value && loadedFilter.value === filter.value) || (props.landing && preview.value && loadedPreview.value))
  ? nextInboxTask(result.value.items, handled.value) : undefined)
const next = computed(() => !weekly.value && target.value && handled.value.has(inboxKey(target.value)) ? suggested.value : undefined)
function overdue(item: InboxItem) {
  return item.role !== 'CREATOR' && !!item.dueAt && !!result.value && Date.parse(item.dueAt) < Date.parse(result.value.asOf)
}

async function refresh(force = false) {
  clearTimeout(timer)
  if (disposed || document.hidden && !force) return
  const round = ++generation
  loading.value = true
  try {
    const previous = result.value?.revision
    // Read and compare inside one server snapshot. Task and decision details have wider
    // dependencies than the list. A change to the selected view always fetches its own page.
    const focus=preview.value
    const scoped = filtering.value
    const selected = open.value ? filter.value : scoped ? queue.value : 'ALL'
    const since = force || issue.value || detailIssue.value || waitingForSave.value ? '' : previous ?? ''
    const view = scoped ? {page:queuePage.value,size:workPageSize,filter:selected,decisionPage:0}
      : {page:page.value,size,filter:selected,decisionPage:decisionPage.value}
    const data = open.value && keyword.value
      ? await post<InboxPage | undefined>('', '/inbox/search', { ...view, keyword:keyword.value, since })
      : await get<InboxPage | undefined>('', focus && !scoped ? '/inbox/focus' : '/inbox', {
        ...(open.value || scoped ? view : focus ? {} : { countsOnly: 'true' }),
        watch: target.value || decision.value ? 'false' : 'true', since,
      })
    if (round !== generation) return
    if (!data) {
      if (focus && !scoped && Date.now()>=nextRead) void readPanel()
      return
    }
    if (scoped && !data.items.length && (queuePage.value>1 || !data.hasTeams || waitingForSave.value || !data.total)) {
      // Processing the last task of a status should not leave an empty page.
      if (!data.total || !data.hasTeams) resetQueue()
      else queuePage.value=Math.max(1,Math.ceil(data.total / workPageSize))
      switching.value=true
      return void refresh(true)
    }
    loadedPreview.value = focus
    result.value = data
    loadedFilter.value = open.value ? filter.value : 'ALL'
    waitingForSave.value = false
    failures = 0
    issue.value = ''
    if (!focus || scoped || !data.hasTeams) clearPanel()
    else if (force || previous!==data.revision || Date.now()>=nextRead) {
      if (previous!==data.revision) clearPanel()
      void readPanel()
    }
    if (open.value && decisionPage.value > 1 && !data.decisions?.items.length) {
      changeDecisions(Math.max(1, Math.ceil(decisionTotal.value / 5)))
      return
    }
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
    clearPanel()
    failures++
    issue.value = (e as Error).message
    if ([401, 403].includes((e as { status?: number }).status ?? 0)) {
      result.value = undefined
      decision.value = undefined
      dismiss()
    }
  } finally {
    if (!disposed && round === generation) {
      loading.value = switching.value = false
      if (!document.hidden) timer = setTimeout(refresh, pollDelay(failures, open.value || !!target.value, document.hasFocus()))
    }
  }
}

function changePage(value: number) {
  page.value = value
  result.value = undefined
  void refresh(true)
}
function selectFilter(value: Filter) {
  if (value === filter.value) return
  filter.value = value
  expanded.value = false
  changePage(1)
}
function changeDecisions(value: number) {
  decisionPage.value = value
  result.value = undefined
  void refresh(true)
}
function search(value: string) {
  // Searching resets both pagination cursors. Badge counts remain global to the
  // employee while all actions continue to target the original scoped item.
  keyword.value = searchText.value = value.trim()
  decisionPage.value = 1
  filter.value = 'ALL'
  expanded.value = false
  changePage(1)
  void loadWeTask(1, false, false, keyword.value)
}
watch([preview,()=>props.landing],()=>{
  resetQueue()
  weekly.value=false
  handled.value.clear()
  loadedPreview.value=false
  if (!open.value) void refresh(true)
})
watch(open, visible => {
  dayIssue.value=''
  if (visible) return
  searchText.value = ''
  const restore=keyword.value || reviewOnly.value || weTaskPage.value!==1
  keyword.value = ''
  if (!preview.value) void refresh(true)
  if (restore) void loadWeTask(1, false, false, '')
})
function show() {
  void office.refresh()
  decisionPage.value = 1
  open.value = true
  handled.value.clear()
  expanded.value = false
  filter.value = 'ALL'
  result.value = undefined
  changePage(1)
  void openWeTask()
}
function dismiss() {
  ++selection
  directIntent.value=undefined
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
  decision.value = undefined
  target.value = { id: item.id, tenantId: item.tenantId }
  emit('opened')
  void loadDirectory(target.value)
}
function saved(id: string) {
  if (!target.value) return
  if ((open.value || props.landing && preview.value) && target.value.id === id) {
    handled.value.add(inboxKey(target.value))
    waitingForSave.value = true
  }
  parent.value = undefined
  target.value = { ...target.value, id }
  revision.value++
  void refresh(true)
  if (!document.hidden) void loadWeTask()
}
function teamRoute(key: string, id: string) {
  if (target.value) emit('meeting', '/team?' + new URLSearchParams({ tenant: target.value.tenantId, [key]: id }))
}
function meeting(id: string) {
  if (target.value) emit('meeting', '/team?' + new URLSearchParams({ tenant: target.value.tenantId, meeting: id }))
}
function visibility() {
  if (document.hidden) { clearTimeout(timer); clearPanel() }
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
  clearPanel()
  ++generation
  clearTimeout(timer)
  clearWrites()
  document.removeEventListener('visibilitychange', visibility)
  window.removeEventListener('hashchange', route)
})
defineExpose({ day, workQueue, myWeek, retryDay, closeDay, choose, toggleDay, show, inspect, agenda() { calendar.value = true }, close() { weekly.value = calendar.value = false; dismiss(); decision.value = undefined; open.value = false } })
</script>

<template>
  <PersonalWeekly v-if="weekly" :actor="account" :revision="result?.revision" @open="inspect" @close="weekly=false"/>
  <WeTaskDetail v-if="ticket && currentTicket" :key="ticket" :item="currentTicket" :source="ticketSource"
    :project-id="projectId" :loading="weTaskLoading" :refreshed-at="ticketSource?.asOf"
    @close="ticket=''" @refresh="loadWeTask(1,true)" @recheck="loadWeTask()"/>
  <el-drawer v-model="calendar" title="我的会议" class="tf-drawer" append-to-body size="min(510px, 100vw)">
    <PersonalAgenda v-if="calendar" :actor="account"/>
  </el-drawer>
  <el-drawer v-model="open" class="tf-drawer" append-to-body :title="combined ? '我的待办' : '团队待办'" size="min(550px, 100vw)">
    <div class="inbox ux-surface">
      <section v-if="open && officeItems.length && !keyword" aria-label="协同编辑" class="office-inbox">
        <h3 class="ux-section-title"><UsersRound :size="16"/> 协同编辑 · {{ officeItems.length }}</h3>
        <p class="ux-caption">进入后将与同事共同修改完整原件，其他编辑者可见你的姓名和修改。</p>
        <button v-for="room in officeItems" :key="room.id" type="button" class="inbox-task" @click="joinRoom(room.id)">
          <small>{{ room.projectName }} · {{ room.mine ? '我发起的' : room.ownerName + ' 邀请我' }} · 第 {{ room.version }} 版</small>
          <strong>{{ room.title }}</strong>
          <span>{{ room.state === 'ACTIVE' ? '进入协同' : '核对保存状态' }} · {{ dateTime(room.expiresAt) }} 到期</span>
          <ChevronRight :size="17"/>
        </button>
      </section>
      <p v-if="office.issue.value" class="team-alert" role="alert">{{ office.issue.value }}
        <button type="button" class="team-link" @click="office.refresh()">刷新协同文档</button>
      </p>
      <CanvasReviews v-if="open && !issue && result?.canvasReviews" :revision="result.revision"
        :count="result.canvasReviews" @changed="refresh(true)"/>
      <form class="find" role="search" aria-label="搜索个人待办" @submit.prevent="search(searchText)">
        <input v-model="searchText" type="search" maxlength="100" autocomplete="off" aria-label="待办关键词"
          placeholder="搜索任务、决策、项目或工单号" @keydown.esc.stop.prevent="search('')"/>
        <button class="team-link" type="submit" aria-label="搜索待办" title="搜索待办"><Search :size="18"/></button>
        <button v-if="keyword" class="team-link" type="button" @click="search('')">清除</button>
      </form>
      <p v-if="keyword" class="ux-caption matches" role="status">正在查看「{{ keyword }}」的匹配结果</p>
      <WeTaskInbox v-if="open && (weTask?.enabled || weTaskFailed || weTaskLoading)" :project-id="projectId" :data="weTask" :page="weTaskPage"
        :loading="weTaskLoading" :failed="weTaskFailed" :compact="!result || !!pending"
        :searching="!!keyword"
        :review-only="reviewOnly" @filter="loadWeTask(1, false, $event)" @recheck="loadWeTask()"
        @change="loadWeTask($event)" @refresh="loadWeTask(1, true)" @reload="loadWeTask(weTaskPage, true)"/>
      <header>
        <span>{{ issue ? '团队待办同步中断' : result ? (weTask?.enabled ? '团队任务 ' : '任务 ') + taskTotal + (decisionTotal ? ' · 待处理决策 ' + decisionTotal : '') : '团队待办' }}</span>
        <AgentReceipts v-if="open" compact :actor="account"/>
        <button class="team-link" :disabled="loading" @click="refresh(true)"><RefreshCw :size="14"/>刷新</button>
      </header>
      <TeamAutoDrafts v-if="open && account && account.toLowerCase() !== 'default' && !keyword" :key="account" @inspect="inspect"/>
      <div v-if="!issue && options && (taskTotal || filter !== 'ALL')" class="filters" role="group" aria-label="筛选待办">
        <button v-for="key in options.visible" :key="key" type="button" :aria-pressed="filter === key"
          @click="selectFilter(key)">{{ filters[key] }} <span>{{ result?.counts[key] }}</span></button>
        <button v-if="options.canExpand" type="button" :aria-expanded="expanded" @click="expanded = !expanded">
          <SlidersHorizontal :size="15"/>{{ expanded ? '收起' : '更多筛选' }}
        </button>
      </div>
      <section v-if="showDecisions && !issue" aria-label="待处理决策" class="decision-list">
        <button v-for="(d, index) in result?.decisions?.items" :key="d.tenantId + '/' + d.id" class="inbox-task decision-row"
          :class="{ suggested: index === 0 && decisionPage === 1 }"
          @click="decision = { tenantId: d.tenantId, id: d.id }">
          <small><b v-if="index === 0 && decisionPage === 1">建议先看 · </b>{{ d.tenantName }} · {{ dateTime(d.dueAt) }} 决策期限</small>
          <strong><b>{{ decisionLabel(d) }}</b>　{{ d.question }}</strong>
          <ChevronRight :size="17"/>
        </button>
        <TeamPager :page="decisionPage" :size="5" :total="decisionTotal" @change="changeDecisions"/>
      </section>
      <p v-if="issue" role="alert" class="team-alert"><CircleAlert :size="16"/>{{ issue }}</p>
      <p v-else-if="!result || loadedFilter !== filter" role="status" class="team-empty">正在读取待办…</p>
      <div v-else-if="!result.items.length && (taskTotal || !showDecisions)" class="team-empty">
        <template v-if="filter === 'AI_ATTENTION'">
          <p role="status">暂无需要你处理的 AI 委派。</p>
          <button class="team-link" @click="selectFilter('ALL')">查看全部待办</button>
        </template>
        <template v-else-if="taskTotal">
          <p>当前筛选下没有任务。</p>
          <button class="team-link" @click="selectFilter('ALL')">查看全部任务</button>
        </template>
        <p v-else-if="keyword">没有匹配的团队任务或待处理决策。</p>
        <p v-else-if="weTask?.enabled || weTaskFailed">暂无团队任务或待处理决策。</p>
        <p v-else-if="!result.canvasReviews && !officeItems.length">暂时没有待办。新分派的任务会自动出现在这里。</p>
      </div>
      <template v-else>
        <button v-for="item in result.items" :key="inboxKey(item)" type="button" class="inbox-task"
          :class="{ suggested: !showDecisions && item === suggested }" @click="inspect(item)">
          <small><b v-if="!showDecisions && item === suggested">建议先看 · </b>{{ [item.tenantName, item.unitName, item.projectName].filter(Boolean).join(' / ') }}</small>
          <strong>{{ item.title }}</strong>
          <span v-if="inboxStep(item)" class="step">{{ inboxStep(item) }}</span>
          <span>
            <b>{{ (item.role === 'REVIEWER' || item.role === 'DEPUTY') && item.status !== 'SUBMITTED' ? '阶段待核验' : statusLabels[item.status] || item.status }}</b>
            <span>{{ roles[item.role] }} · {{ item.progress }}%</span>
            <time v-if="item.dueAt" :class="{ late: overdue(item) }">
              {{ overdue(item) ? '已逾期 · ' : '' }}{{ dateTime(item.dueAt) }} 截止
            </time>
          </span>
          <ChevronRight :size="17"/>
        </button>
        <TeamPager :page="page" :size="size" :total="result.total" @change="changePage"/>
      </template>
      <details v-if="taskTotal && !issue" class="guidance">
        <summary>如何用个人 Agent 完成团队任务？</summary>
        <p>要委派执行，打开你负责的任务，点「委派 AI 成员」。需要核对成果或处理中断时，点「AI 待处理」，再打开任务查看最近结果。</p>
        <p>认领任务后，点「交给个人 Agent」，核对草稿再发送。准备好成果后，点「回到团队任务」更新进展或提交验收。</p>
        <p>进展、提交和验收会更新原任务。个人项目及对话不会随任务公开。选定成果并确认后，有权查看任务的人可下载该版本。</p>
      </details>
    </div>
  </el-drawer>
  <InboxDecision v-if="decision" :key="decision.tenantId + '/' + decision.id" :selected="decision"
    :actor="account" :revision="result?.revision" @task="inspect" @close="decision = undefined"
    @changed="decision = undefined; refresh(true)"/>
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
      :actor="account" :directory="directory" :revision="revision" :intent="directIntent" :personal-project-id="projectId" :personal-outputs="outputs"
      @close="dismiss" @saved="saved" @meeting="meeting" @decide="teamRoute('decisionTask', $event)" @capture="teamRoute('capture', $event)" @open="inspect({ tenantId: target.tenantId, id: $event })"
      @create="parent = $event" @assist="emit('assist', target, $event)" @delegation-changed="refresh(true)">
      <template #next-item>
        <button v-if="next" type="button" class="tf-link" :title="'下一项 · ' + next.tenantName + ' · ' + next.title"
          :aria-description="next.tenantName + ' · ' + next.title" @click="inspect(next)">下一项<template v-if="next.tenantId !== target.tenantId"> · {{ next.tenantName }}</template><ChevronRight :size="15"/></button>
      </template>
    </TaskDetailPanel>
  </template>
</template>

<style scoped>
.office-inbox { display:grid; gap:8px; min-width:0; overflow-wrap:anywhere; }
.office-inbox p { margin:0; }
.find { display:flex; align-items:center; gap:4px; padding:2px 6px 2px 10px; border:1px solid var(--line); border-radius:8px; margin-bottom:12px; }
.find:focus-within { outline:2px solid var(--el-color-primary); outline-offset:1px; }
.find input { min-width:0; flex:1; border:none; padding:4px 0; outline:none; }
.find button { min-width:36px; justify-content:center; }
.matches { overflow-wrap:anywhere; margin:0 0 12px; }
.inbox { color: #556782; }
.inbox :is(button, summary):focus-visible { position: relative; outline: 2px solid #215fc8; outline-offset: 2px; z-index: 1; }
.inbox .team-link { min-height: 36px; }
.inbox header, .filters, .inbox-task > span { display: flex; gap: 6px; align-items: center; flex-wrap: wrap; }
.inbox header { justify-content: space-between; margin-bottom: 12px; }
.filters { margin-bottom: 14px; }
.filters button { display: inline-flex; align-items: center; gap: 5px; border: 0; color: #526582; background: #f3f6fa; border-radius: 6px; padding: 5px 9px; min-height: 36px; }
.filters button[aria-pressed=true] { background: #e0ecff; color: #1849a4; font-weight: 600; }
.filters span { font-variant-numeric: tabular-nums; }
.inbox-task { position: relative; display: grid; grid-template-columns: minmax(0,1fr); width: 100%; text-align: left; padding: 16px 28px 16px 12px; gap: 6px; border: 0; background: white; border-top: 1px solid #e5eaf1; overflow-wrap: anywhere; }
.inbox-task.suggested { background: #f3f7fe; border-top-color: transparent; border-radius: 10px; margin-bottom: 8px; }
.suggested + .inbox-task { border-top-color: transparent; }
.inbox-task:hover { background: #f5f9ff; }
.inbox-task strong { font-size: var(--font-section); color: var(--text-strong); font-weight: 600; line-height: 1.4; }
.inbox-task svg { position: absolute; right: 6px; top: 46%; color: #8494aa; }
.inbox-task small, .inbox-task > span { font-size: var(--font-caption); color: #586c85; }
.inbox-task .step { font-size: var(--font-body); color: var(--text-body); }
.decision-list { margin-bottom: 16px; }
.decision-row strong { font-size: var(--font-body, 14px); font-weight: 500; overflow-wrap: anywhere; }
.inbox-task b { color: #215fc8; font-weight: 550; }
.inbox-task time { margin-left: auto; }
.late { color: #b53a30; }
.guidance { border-top: 1px solid var(--line); padding-top: 10px; }
.guidance summary { cursor: pointer; min-height: 36px; padding: 7px 0; }
.guidance p { margin: 8px 0; }
</style>
