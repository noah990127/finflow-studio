<script setup lang="ts">
import { computed, nextTick, ref, shallowRef, watch } from 'vue'
import { ChartNoAxesCombined, ClipboardCheck, Info, LayoutDashboard, List, RotateCcw, Search, SlidersHorizontal, Workflow } from 'lucide-vue-next'
import { get } from './api'
import { indexUnits, memberOptions } from './directory'
import { taskQuery } from './explorer'
import { dateTime, filterLabels } from './labels'
import { executionProgress, progressTotals, type Directory, type TaskPage, type TaskScope } from './types'
import TaskBreakdown from './TaskBreakdown.vue'
import type { TaskIntent } from './workload'
import TaskCollection from './TaskCollection.vue'
import TeamStart from './TeamStart.vue'
import { canAssignTasks, type Destination } from './teamShortcuts'
import TeamBrief from './TeamBrief.vue'
import TeamPager from './TeamPager.vue'

const props = defineProps<{ actor: string; mode: 'overview' | 'tasks' | 'workload'; directory: Directory; revision: number; scope: TaskScope; initialMine?: boolean; initialFilter?: string; initialSearch?: string; admin?: boolean }>()
const emit = defineEmits<{ act: [intent:TaskIntent]; shortcut: [target: Destination]; decisions: []; open: [id: string]; create: [input: TaskScope & { seed?: string }]; org: []; project: []; meetings: []; changed: [] }>()
const manager = computed(() => canAssignTasks(props.directory))
const dashboard = props.mode === 'overview'
const teamTasks = props.mode === 'tasks'
const mine = ref(teamTasks && !!props.initialMine)
// The server's task.actions determines whether a given row offers progress or
// feedback. Keep these controls on the shared list without narrowing the query.
const showOwnActions = teamTasks
const roster = props.mode === 'workload'
const layouts = {
  list: { name: '列表', icon: List }, board: { name: '看板', icon: LayoutDashboard }, timeline: { name: '时间线', icon: Workflow },
}
const layout = ref<keyof typeof layouts>('list')
const size = dashboard ? 10 : 25
const page = ref(1)
const result = shallowRef<TaskPage>()
const busy = ref(true)
const error = ref('')
const scope = ref<TaskScope>({ ...props.scope })
const params = computed(() => taskQuery(scope.value, mine.value))
const filter = ref(props.initialFilter || 'OPEN')
const search = ref(props.initialSearch || '')
const query = ref(props.initialSearch || '')
const units = computed(() => indexUnits(props.directory.units, []).rows)
const people = computed(() => [
  { label: '待分派', value: '~' },
  ...memberOptions(props.directory.members).map(({ value, label }) => ({ value, label })),
])
const filtered = computed(() => !!(search.value || scope.value.unitId || scope.value.owner || scope.value.projectId))
// Workload owns the member list. Only an explicit drill-down or scoped report
// needs a second list. Keep the task explorer available for those actions.
const drillDown = ref(false)
const showDetails = computed(() => !roster || drillDown.value || filtered.value)
const assistant = ref<InstanceType<typeof TeamBrief>>()
const listFilter = ref<HTMLSelectElement>()
const empty = computed(() => !!result.value && !result.value.counts.ALL && !filtered.value)
const starting = computed(() => empty.value && dashboard && manager.value)
const firstMember = computed(() => props.directory.tenant.role === 'ADMIN' &&
  props.directory.members.filter(m => m.enabled && m.accountEnabled !== false).length < 2)
const filterPanel = ref(false)
const breakdown = ref(false)
const counts = computed(() => result.value?.counts ?? {})
// The daily queue is unfiltered. Never present partial counts from a text, member or project search as totals.
const dailyCounts = computed(() => busy.value || filtered.value || query.value ? undefined : result.value?.counts)
const totals = computed(() => progressTotals(result.value?.groups ?? []))
const progress = computed(() => executionProgress(totals.value))
const attention = computed(() => {
  const focus = ['NEEDS_HELP', 'MY_APPROVAL', 'MY_REVIEW', 'STAGE_REVIEW', 'REASSIGN'].filter(k => counts.value[k])
  if (focus.length) return focus.slice(0, 3)
  return ['WAITING_REPLY', 'OVERDUE', 'STALE', 'TODAY'].filter(k => counts.value[k]).slice(0, 3)
})
const filters = computed(() => Object.keys(filterLabels).filter(key => {
  if (!(key in counts.value) || (teamTasks && key === 'MINE')) return false
  // Don't list empty management queues for employees. Keep the active option
  // even when the last matching task has just changed state.
  return manager.value || key === 'ALL' || key === 'OPEN' || key === filter.value || counts.value[key] > 0
}))
const fetching = computed(() => ({ ...params.value, page: page.value, size: showDetails.value ? size : 1, filter: filter.value, q: query.value }))
watch(search, (text, _, invalidate) => {
  const id = setTimeout(() => { page.value = 1; query.value = text.trim() }, 250)
  invalidate(() => clearTimeout(id))
})
watch([fetching, () => props.revision], async ([fields], [old], invalidate) => {
  let stale = false
  invalidate(() => { stale = true })
  const changed = fields !== old
  busy.value = changed || !result.value
  error.value = ''
  try {
    const data = await get<TaskPage>(props.directory.tenant.id, '/tasks', fields)
    if (stale) return
    if (page.value > 1 && !data.items.length) {
      page.value = Math.max(1, Math.ceil(data.total / size))
      return
    }
    result.value = data
  } catch (e) {
    if (!stale) { result.value = undefined; error.value = (e as Error).message }
  } finally {
    if (!stale) busy.value = false
  }
}, { immediate: true })

function show(status: string) {
  if (teamTasks && status === 'MINE') {
    mine.value = true
    filter.value = 'ALL'
  } else filter.value = status
  page.value = 1
}
function toggleMine() {
  if (mine.value && scope.value.owner === props.actor) scope.value = { ...scope.value, owner: undefined }
  mine.value = !mine.value
  page.value = 1
}
async function openQueue(status: string) {
  // Replacing even an empty scope clears the Agent's active conversation.
  if (filtered.value || query.value) reset()
  show(status)
  await revealList()
}
async function revealList() {
  await nextTick()
  listFilter.value?.focus({ preventScroll: true })
  listFilter.value?.scrollIntoView({ block:'center' })
}
function drill(change: TaskScope, status: string) {
  breakdown.value = false
  const next = { ...scope.value, ...change }
  if (!sameScope(next, scope.value)) scope.value = next
  show(status)
  void revealList()
}
function fromBrief(status: string, change: TaskScope) {
  drillDown.value = true
  search.value = query.value = ''
  drill({ unitId: change.unitId, projectId: change.projectId, owner: change.owner }, status)
}
function sameScope(a: TaskScope, b: TaskScope) {
  return (a.unitId || '') === (b.unitId || '') && (a.projectId || '') === (b.projectId || '') && (a.owner || '') === (b.owner || '')
}
function reset() {
  drillDown.value = false
  mine.value = false
  search.value = query.value = ''
  if (!sameScope(scope.value, {})) scope.value = {}
  filterPanel.value = false
  show('ALL')
}
function create(seed = '', inferred: TaskScope = {}) {
  const unitId = scope.value.unitId === '~' ? '' : scope.value.unitId || inferred.unitId
  const projectId = scope.value.projectId === '~' ? '' : scope.value.projectId || inferred.projectId
  emit('create', {unitId, projectId, seed})
}
function selectScope(selected: TaskScope) {
  search.value = query.value = ''
  if (!sameScope(selected, scope.value)) scope.value = { ...selected }
  show('OPEN')
}
async function assess(selected: TaskScope) {
  if (!manager.value || (!dashboard && props.mode !== 'workload') || !selected.owner || !assistant.value?.canAssess) return
  selectScope(selected)
  await nextTick()
  if (sameScope(selected, scope.value)) assistant.value?.assess()
}
async function weekly(selected?: TaskScope) {
  if (assistant.value && !assistant.value.canReport) return assistant.value.focusDraft()
  if (selected) {
    selectScope(selected)
    await nextTick()
  }
  return assistant.value?.weekly()
}
async function personalWeekly() {
  if (!teamTasks || !assistant.value) return
  if (!assistant.value.canReport) return assistant.value.focusDraft()
  mine.value = true
  selectScope({})
  await nextTick()
  // A saved draft can reappear when moving to the personal report scope.
  if (mine.value && !filtered.value) await weekly()
}
defineExpose({ create, weekly, personalWeekly, dispatched: (seed: string) => assistant.value?.dispatched(seed) })
</script>

<template>
  <div class="explorer ux-surface" :class="{dashboard: dashboard && !starting}">
    <TeamBrief :actor="actor" :has-tasks="!!result?.counts.ALL" :searching="!!(search.trim() || query)" ref="assistant" :admin="admin" @shortcut="emit('shortcut', $event)" :directory="directory" :scope="params" :can-create="manager" :revision="revision"
      @open="emit('open', $event)" @create="create" @drill="fromBrief" @decisions="emit('decisions')" @changed="emit('changed')"/>
    <div v-if="starting" class="team-box listing">
      <TeamStart :directory="directory" :admin="!!admin" @shortcut="emit('shortcut', $event)"/>
    </div>
    <slot name="today" :shown-tasks="busy || filtered ? [] : result?.items" :selected-queue="filter" :assess="assess" :assessment-label="assistant?.canAssess ? assistant.assessmentLabel : ''" :counts="dailyCounts" :openQueue="openQueue"
          :analyze="!filtered && assistant?.canAnalyze ? assistant.analyzeDependencies : undefined"/>
    <p v-if="error" role="alert" class="team-alert">{{ error }}<button class="team-link" @click="scope = { ...scope }">重试</button></p>
    <div v-else-if="!result" class="team-box team-empty" role="status">正在读取任务…</div>
    <template v-if="result && !starting && showDetails">
      <div class="team-box listing" :aria-busy="busy">
        <div v-if="dashboard && !empty" class="overall" aria-live="polite" aria-atomic="true">
          <div class="acceptance" title="已通过验收的正式任务占比">
            <b>{{ busy ? '正在更新…' : '已验收 ' + totals.accepted + ' / ' + totals.formal + ' 项' }}</b>
            <div class="track" aria-hidden="true">
              <i :style="{ width: (busy || !totals.formal ? 0 : totals.accepted * 100 / totals.formal) + '%' }" />
            </div>
          </div>
          <button v-if="!busy && counts.SUBMITTED" type="button" class="team-btn pending"
            :aria-pressed="filter === 'SUBMITTED'" @click="show(filter === 'SUBMITTED' ? 'ALL' : 'SUBMITTED')">
            {{ counts.SUBMITTED }} 项待验收
          </button>
          <small title="包含已提交、尚未验收的工作">任务总进展 {{ busy ? '…' : progress == null ? '—' : progress + '%' }}</small>
          <button class="team-link" type="button" aria-haspopup="dialog" @click="breakdown = true">
            <ChartNoAxesCombined :size="16"/>进展分布
          </button>
        </div>
        <header v-if="!empty || mine">
          <button v-if="roster && drillDown && !filtered" class="team-link" type="button" @click="reset">收起任务明细</button>
          <div class="list-title">
            <select ref="listFilter" aria-label="按任务状态筛选" :value="filter" @change="show(($event.target as HTMLSelectElement).value)">
              <option v-for="key in filters" :key="key" :value="key">{{ filterLabels[key] }} · {{ counts[key] }}</option>
            </select>
            <el-popover trigger="click" placement="bottom-start" :width="280">
              <template #reference>
                <button type="button" class="team-icon" title="统计口径" aria-label="统计口径"><Info :size="15"/></button>
              </template>
              <div class="definition">
                <p v-if="teamTasks">「与我相关」包含本人负责、协作、阶段核验或待我验收的事项。</p>
                <p>指标和分布遵循部门、项目、负责人和文本筛选。状态仅筛选下方明细，优先展示需要我处理和待跟进的任务，再按优先级和期限排序。</p>
                <p v-if="dashboard">进度条显示已验收占比。任务总进展是可见正式任务的平均执行进度，每项权重相同。待验收和已验收按 100% 计算，其他任务按最近填报值计算。草稿、待确认和已取消的任务不参与统计。</p>
                <p>未完成指未验收的正式任务，排除草稿、待确认和已取消。风险包括阻塞、临期、逾期、待延期审批、长期未更新、拒领、依赖未完成，每项任务只计一次。</p>
                <p v-if="dashboard">需要我处理只列出你能直接协调、审批延期、验收和分派的工作。发出协调意见后归入「已协调待反馈」，由负责人确认何时恢复。</p>
                <p v-if="manager">待跟进包括待我验收的任务，以及管理范围内待分派、逾期、阻塞、拒领和申请延期的任务。需要选择方案的事项在「决策记录」单独统计。</p>
                <span>统计时间 {{ dateTime(result.asOf) }}</span>
              </div>
            </el-popover>
            <button v-if="teamTasks" type="button" class="team-link related" :aria-pressed="mine"
              @click="toggleMine">与我相关</button>
          </div>
          <div class="layouts">
            <button v-if="!filtered" type="button" class="team-link toggle-filters" :aria-expanded="filterPanel" :aria-label="filterPanel ? '收起筛选' : '搜索与筛选'"
              @click="filterPanel = !filterPanel">
              <SlidersHorizontal :size="15"/><span>{{ filterPanel ? '收起筛选' : '搜索与筛选' }}</span>
            </button>
            <div class="view-switch" role="group" aria-label="任务视图">
              <button v-for="(value,key) in layouts" :key="key" type="button" class="team-icon" :title="value.name"
                :aria-label="value.name" :aria-pressed="layout === key" @click="layout = key">
                <component :is="value.icon" :size="16"/>
              </button>
            </div>
          </div>
        </header>
        <div v-if="filterPanel || filtered" class="filters">
          <el-select v-model="scope.unitId" clearable filterable aria-label="筛选部门" placeholder="全部部门" @change="show('ALL')">
            <el-option label="组织直属" value="~"/>
            <el-option v-for="unit in units" :key="unit.id" :label="unit.path" :value="unit.id"/>
          </el-select>
          <el-select v-model="scope.projectId" clearable filterable aria-label="筛选项目" placeholder="全部项目" @change="show('ALL')">
            <el-option label="未关联项目" value="~"/>
            <el-option v-for="project in directory.projects" :key="project.id" :label="project.name" :value="project.id"/>
          </el-select>
          <el-select-v2 v-model="scope.owner" clearable filterable :options="people" aria-label="筛选负责人" placeholder="全部负责人" @change="show('ALL')"/>
          <label class="search">
            <Search :size="15"/><input v-model="search" aria-label="搜索任务" type="search" maxlength="200" placeholder="搜索标题或描述">
          </label>
          <button v-if="filtered" type="button" class="team-link" @click="reset"><RotateCcw :size="14"/>重置</button>
        </div>
        <p v-if="dashboard && !busy && filtered && (attention.length || counts.PRIORITY)" class="attention">
          <button v-if="counts.PRIORITY" class="team-link first-action" @click="show('PRIORITY')">{{ counts.PRIORITY }} 项需要我处理</button>
          <strong v-else>接下来关注</strong>
          <template v-for="(status, index) in attention" :key="status">
            <span v-if="index">、</span>
            <button class="team-link" @click="show(status)">{{ counts[status] }} 项{{ filterLabels[status] }}</button>
          </template>
        </p>
        <p v-if="busy" role="status" class="team-empty">正在更新明细…</p>
        <template v-else-if="result.items.length">
          <p v-if="layout !== 'list'" class="team-muted layout-note">当前页 {{ result.items.length }} 项，按{{ layout === 'board' ? '任务阶段' : '截止时间' }}分组</p>
          <TaskCollection :dashboard="dashboard" :actor="actor" :tasks="result.items" :directory="directory" :layout="layout" :mine="showOwnActions" @act="emit('act',$event)" @open="emit('open', $event)"/>
          <TeamPager :page="page" :total="result.total" :size="size" @change="page = $event"/>
        </template>
        <div v-else-if="empty" class="team-empty">
          <ClipboardCheck :size="30"/>
          <h3>{{ mine ? '暂无与你相关的任务' : '还没有任务' }}</h3>
          <template v-if="manager && !mine">
            <p v-if="firstMember">先添加一位成员，再交办第一项工作。可在「组织与成员」中邀请同事。</p>
            <p v-else>点击「新建任务」输入一句安排，或从会议中提取任务。</p>
            <div class="empty-actions">
              <button v-if="directory.tenant.role === 'ADMIN'" :class="firstMember ? 'team-btn primary' : 'team-link'" @click="emit('org')">添加成员</button>
              <button class="team-link" @click="emit('project')">管理项目</button>
              <button class="team-link" @click="emit('meetings')">记录会议</button>
            </div>
          </template>
          <p v-else-if="mine"><button type="button" class="team-link" @click="toggleMine">查看团队任务</button></p>
          <p v-else>你参与的项目有任务后会显示在这里。可以先查看项目或会议记录。</p>
        </div>
        <div v-else class="team-empty">
          <p>{{ filtered ? '没有符合筛选条件的任务' : '当前没有「' + filterLabels[filter] + '」的任务' }}</p>
          <button type="button" class="team-link" @click="reset">查看全部任务</button>
        </div>
      </div>
      <el-drawer v-if="dashboard && !empty" v-model="breakdown" title="按部门、项目或负责人查看" size="min(480px, 100vw)" destroy-on-close>
        <TaskBreakdown :groups="result.groups" :unit-id="scope.unitId" :directory="directory" @drill="drill"/>
      </el-drawer>
    </template>
  </div>
</template>

<style scoped>
.toggle-filters { margin-right: 12px; min-height: 36px; }
.explorer { display: grid; gap: 16px; grid-template-columns: minmax(0,1fr); }
@media(min-width:1120px) {
  .dashboard:has(> .today:not(.expanded)) { grid-template-columns:minmax(306px, 29%) minmax(0, 1fr); align-items:start; }
  .dashboard > * { grid-column:1/-1; }
  .dashboard > :deep(.today:not(.expanded)) { grid-column:1; }
  .dashboard:has(> .today:not(.expanded)) > :is(.listing,.team-empty,.team-alert) { grid-column:2; }
  .dashboard .filters { grid-template-columns:repeat(2,minmax(0,1fr)); }
}
.filters { padding: 0 18px 16px; display: grid; grid-template-columns: repeat(3,minmax(0,1fr)) minmax(160px,1.6fr) auto; gap: 10px; align-items: center; }
.filters :deep(.el-select__wrapper), .search { min-height: 37px; border-radius: 8px; background: white; box-shadow: 0 0 0 1px #dbe2ed inset; }
.filters :deep(.el-select__wrapper.is-focused), .search:focus-within { box-shadow: 0 0 0 1px #6699ed inset, var(--focus-ring); }
.search { display: flex; align-items: center; gap: 7px; padding: 0 12px; color: #798aa2; }
.search input { min-width: 0; flex: 1; background: none; border: 0; outline: 0; font: inherit; color: var(--text-strong); }
.search input::placeholder { color: #8494aa; }
.overall {
  display: flex; align-items: center; gap: 16px; flex-wrap: wrap;
  padding: 10px 18px; border-bottom: 1px solid #edf1f6; font-variant-numeric: tabular-nums;
}
.overall b { color: #184d9e; font-size: 16px; font-weight: 600; }
.overall button.pending { color: #184d9e; padding: 6px 10px; min-height: 36px; font-size: 14px; background: var(--surface-hover); }
.overall button { min-height: 36px; }
.overall button:focus-visible { outline: 2px solid #215fc8; outline-offset: 2px; }
.overall small { margin-left: auto; color: #536782; font-size: 14px; overflow-wrap: anywhere; }
.acceptance { display:grid; gap:5px; min-width:140px; }
.track { height: 5px; border-radius: 6px; background: #e6eef9; }
.track i { display: block; height: 100%; background: #3674d4; border-radius: inherit; }
.listing { overflow: hidden; }
header, .list-title, .layouts, .empty-actions { display: flex; align-items: center; }
header { justify-content: space-between; gap: 8px; flex-wrap: wrap; padding: 14px 18px; }
.list-title select { font-weight: 630; color: #20354e; border: 0; font-size: 16px; min-height:36px; background: transparent; padding-right: 4px; cursor: pointer; max-width: 180px; }
.list-title option { font-size: 14px; }
.list-title { flex-wrap:wrap; }
.related { min-height:36px; padding:4px 10px; border-radius:8px; color:var(--text-body); }
.related[aria-pressed=true] { color:#164f9c; background:#eaf2ff; font-weight:600; }
.related:focus-visible { outline:2px solid #215fc8; outline-offset:2px; }
.layouts { gap: 2px; }
.view-switch { display:flex; padding:2px; background:var(--surface-subtle); border-radius:10px; }
.layouts button[aria-pressed=true] { background: #eaf2ff; color: #215fc8; }
.attention { margin: -8px 18px 8px; color: #52647b; font-size: 14px; line-height: 1.9; }
.attention strong, .attention .first-action { font-weight: 620; margin-right: 9px; }
.attention button { min-height: 36px; font-size: inherit; vertical-align: baseline; }
.attention button:first-of-type { margin-left: 5px; }
.layout-note { margin: 0 18px 14px; }
.definition { font-size: 13px; line-height: 1.65; }
.definition p { margin: 0 0 10px; }
.team-empty { margin: 0; }
.team-empty h3 { margin: 10px 0 0; font-size: 16px; color: #334961; }
.empty-actions { justify-content: center; gap: 18px; flex-wrap: wrap; margin-top: 20px; }
@media (max-width:935px) {
  .filters { grid-template-columns: repeat(2,minmax(0,1fr)); }
  .filters .team-link { justify-self: start; }
}
@media (max-width:680px) {
  .explorer { gap: 14px; }
  .overall { gap: 10px; padding: 8px 10px 12px; }
  .overall b { font-size: 15px; }
  .overall small { font-size: 12px; }
  .acceptance { min-width:116px; }
  header { padding-inline: 10px; }
  .list-title select { font-size: 14px; max-width: 130px; }
  .toggle-filters { margin-right: 0; width: 32px; }
  .toggle-filters span { display: none; }
  .filters { padding-inline: 10px; }
  header .team-icon { width: 32px; }
  .layouts { margin-left:auto; }
}
</style>
