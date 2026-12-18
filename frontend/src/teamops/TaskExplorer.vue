<script setup lang="ts">
import { computed, ref, shallowRef, watch } from 'vue'
import { AlarmClock, CalendarCheck2, CheckCheck, CircleAlert, CircleDashed, ClipboardCheck, Flag, Hand, Info, LayoutDashboard, List, ListTodo, RotateCcw, Search, SlidersHorizontal, Workflow } from 'lucide-vue-next'
import { get } from './api'
import { indexUnits, memberOptions } from './directory'
import { taskQuery } from './explorer'
import { dateTime, filterLabels } from './labels'
import { executionProgress, progressTotals, type Directory, type TaskPage, type TaskScope } from './types'
import TaskBreakdown from './TaskBreakdown.vue'
import TaskCollection from './TaskCollection.vue'
import TeamStart from './TeamStart.vue'
import type { Destination } from './teamShortcuts'
import TeamBrief from './TeamBrief.vue'
import TeamPager from './TeamPager.vue'

const props = defineProps<{ actor: string; mode: 'overview' | 'mine' | 'tasks'; directory: Directory; revision: number; scope: TaskScope; initialFilter?: string; initialSearch?: string; admin?: boolean }>()
const emit = defineEmits<{ shortcut: [target: Destination]; decisions: []; open: [id: string]; create: [input: TaskScope & { seed?: string }]; org: []; project: []; meetings: [] }>()
const manager = computed(() => !!(props.directory.managedUnits.length || props.directory.managedProjects.length))
const dashboard = props.mode === 'overview'
const mine = props.mode === 'mine'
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
const params = computed(() => taskQuery(scope.value, mine))
const filter = ref(props.initialFilter || (props.mode === 'tasks' ? 'ALL' : 'OPEN'))
const search = ref(props.initialSearch || '')
const query = ref(props.initialSearch || '')
const units = computed(() => indexUnits(props.directory.units, []).rows)
const people = computed(() => [
  { label: '待分派', value: '~' },
  ...memberOptions(props.directory.members).map(({ value, label }) => ({ value, label })),
])
const filtered = computed(() => !!(search.value || scope.value.unitId || scope.value.owner || scope.value.projectId))
const assistant = ref<InstanceType<typeof TeamBrief>>()
const empty = computed(() => !!result.value && !result.value.counts.ALL && !filtered.value)
const firstMember = computed(() => props.directory.tenant.role === 'ADMIN' &&
  props.directory.members.filter(m => m.enabled && m.accountEnabled !== false).length < 2)
const filterPanel = ref(false)
const cards = mine ? [
  { key: 'OPEN', icon: ListTodo }, { key: 'PENDING_CLAIM', icon: Hand }, { key: 'TODAY', icon: CalendarCheck2 },
  { key: 'BLOCKED', icon: CircleAlert }, { key: 'SUBMITTED', icon: ClipboardCheck },
] : [
  { key: 'OPEN', icon: CircleDashed }, { key: 'DECISION', icon: Flag }, { key: 'RISK', icon: CircleAlert },
  { key: 'OVERDUE', icon: AlarmClock }, { key: 'ACCEPTED', icon: CheckCheck },
]
const counts = computed(() => result.value?.counts ?? {})
const totals = computed(() => progressTotals(result.value?.groups ?? []))
const progress = computed(() => executionProgress(totals.value))
const attention = computed(() => {
  const focus = ['NEEDS_HELP', 'MY_APPROVAL', 'MY_REVIEW', 'STAGE_REVIEW', 'REASSIGN'].filter(k => counts.value[k])
  if (focus.length) return focus
  return ['WAITING_REPLY', 'OVERDUE', 'STALE', 'TODAY'].filter(k => counts.value[k])
})
const filters = computed(() => Object.keys(filterLabels).filter(k => k in counts.value && !(mine && k === 'MINE')))
const fetching = computed(() => ({ ...params.value, page: page.value, size, filter: filter.value, q: query.value }))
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
  filter.value = status
  page.value = 1
}
function drill(change: TaskScope, status: string) {
  scope.value = { ...scope.value, ...change }
  show(status)
}
function fromBrief(status: string, change: TaskScope) {
  search.value = query.value = ''
  drill({ unitId: change.unitId, projectId: change.projectId, owner: change.owner }, status)
}
function reset() {
  search.value = query.value = ''
  scope.value = {}
  filterPanel.value = false
  show('ALL')
}
function create(seed = '', inferred: TaskScope = {}) {
  const unitId = scope.value.unitId === '~' ? '' : scope.value.unitId || inferred.unitId
  const projectId = scope.value.projectId === '~' ? '' : scope.value.projectId || inferred.projectId
  emit('create', {unitId, projectId, seed})
}
defineExpose({ create, weekly: () => assistant.value?.weekly(), dispatched: (seed: string) => assistant.value?.dispatched(seed) })
</script>

<template>
  <div class="explorer ux-surface">
    <TeamBrief :actor="actor" ref="assistant" :admin="admin" @shortcut="emit('shortcut', $event)" v-if="mode !== 'tasks'" :directory="directory" :scope="params" :can-create="manager" :revision="revision"
      @open="emit('open', $event)" @create="create" @drill="fromBrief" @decisions="emit('decisions')">
      <button v-if="!filtered" type="button" class="team-link toggle-filters" :aria-expanded="filterPanel"
        @click="filterPanel = !filterPanel">
        <SlidersHorizontal :size="15"/>{{ filterPanel ? '收起筛选' : '搜索与筛选' }}
      </button>
    </TeamBrief>
    <div v-if="mode === 'tasks' || filterPanel || filtered" class="filters">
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
    <p v-if="error" role="alert" class="team-alert">{{ error }}<button class="team-link" @click="scope = { ...scope }">重试</button></p>
    <div v-else-if="!result" class="team-box team-empty" role="status">正在读取任务…</div>
    <template v-if="result">
      <div v-if="mode !== 'tasks' && !empty" class="cards team-box" aria-label="任务指标">
        <div v-if="dashboard" class="overall" aria-live="polite" aria-atomic="true">
          <b>{{ busy ? '正在更新…' : '已验收 ' + totals.accepted + ' / ' + totals.formal + ' 项' }}</b>
          <div class="track" aria-hidden="true" title="已通过验收的正式任务占比">
            <i :style="{ width: (busy || !totals.formal ? 0 : totals.accepted * 100 / totals.formal) + '%' }" />
          </div>
          <button v-if="!busy && counts.SUBMITTED" type="button" class="pending"
            :aria-pressed="filter === 'SUBMITTED'" @click="show(filter === 'SUBMITTED' ? 'ALL' : 'SUBMITTED')">
            {{ counts.SUBMITTED }} 项待验收
          </button>
          <small title="包含已提交、尚未验收的工作">任务总进展 {{ busy ? '…' : progress == null ? '—' : progress + '%' }}</small>
        </div>
        <button v-for="card in cards" :key="card.key" type="button" :class="card.key"
          :aria-pressed="filter === card.key" @click="show(filter === card.key ? 'ALL' : card.key)">
          <span><component :is="card.icon" :size="16"/>{{ filterLabels[card.key] }}</span>
          <strong>{{ busy ? '…' : counts[card.key] }}</strong>
        </button>
      </div>
      <div class="body" :class="{ dashboard: dashboard && !empty }">
        <div class="team-box listing" :aria-busy="busy">
          <header v-if="!empty">
            <div class="list-title">
              <select aria-label="按任务状态筛选" :value="filter" @change="show(($event.target as HTMLSelectElement).value)">
                <option v-for="key in filters" :key="key" :value="key">{{ filterLabels[key] }} · {{ counts[key] }}</option>
              </select>
              <el-popover trigger="click" placement="bottom-start" :width="280">
                <template #reference>
                  <button type="button" class="team-icon" title="统计口径" aria-label="统计口径"><Info :size="15"/></button>
                </template>
                <div class="definition">
                  <p v-if="mine">我的任务包含本人负责、协作或待我验收的事项。</p>
                  <p>指标和分布遵循部门、项目、负责人和文本筛选。状态仅筛选下方明细，优先展示需要我处理和待跟进的任务，再按优先级和期限排序。</p>
                  <p v-if="dashboard">进度条显示已验收占比。任务总进展是可见正式任务的平均执行进度，每项权重相同。待验收和已验收按 100% 计算，其他任务按最近填报值计算。草稿、待确认和已取消的任务不参与统计。</p>
                  <p>未完成指未验收的正式任务，排除草稿、待确认和已取消。风险包括阻塞、临期、逾期、待延期审批、长期未更新、拒领、依赖未完成，每项任务只计一次。</p>
                  <p v-if="dashboard">需要我处理只列出你能直接协调、审批延期、验收和分派的工作。发出协调意见后归入「已协调待反馈」，由负责人确认何时恢复。</p>
                  <p>待跟进包括待我验收的任务，以及管理范围内待分派、逾期、阻塞、拒领和申请延期的任务。需要选择方案的事项在「决策中心」单独统计。</p>
                  <span>统计时间 {{ dateTime(result.asOf) }}</span>
                </div>
              </el-popover>
            </div>
            <div class="layouts">
              <button v-for="(value,key) in layouts" :key="key" type="button" class="team-icon" :title="value.name"
                :aria-label="value.name" :aria-pressed="layout === key" @click="layout = key">
                <component :is="value.icon" :size="16"/>
              </button>
            </div>
          </header>
          <p v-if="dashboard && !busy && totals.formal" class="attention">
            <button v-if="counts.PRIORITY" class="team-link first-action" @click="show('PRIORITY')">{{ counts.PRIORITY }} 项需要我处理</button>
            <strong v-else>{{ attention.length ? '接下来关注' : '暂无待协调、审批、分派或验收的任务' }}</strong>
            <template v-for="(status, index) in attention" :key="status">
              <span v-if="index">、</span>
              <button class="team-link" @click="show(status)">{{ counts[status] }} 项{{ filterLabels[status] }}</button>
            </template>
          </p>
          <p v-if="busy" role="status" class="team-empty">正在更新明细…</p>
          <template v-else-if="result.items.length">
            <p v-if="layout !== 'list'" class="team-muted layout-note">当前页 {{ result.items.length }} 项，按{{ layout === 'board' ? '任务阶段' : '截止时间' }}分组</p>
            <TaskCollection :tasks="result.items" :directory="directory" :layout="layout" :mine="mine" @open="emit('open', $event)"/>
            <TeamPager :page="page" :total="result.total" :size="size" @change="page = $event"/>
          </template>
          <TeamStart v-else-if="empty && dashboard && manager" :directory="directory" :admin="!!admin" @shortcut="emit('shortcut', $event)"/>
          <div v-else-if="empty" class="team-empty">
            <ClipboardCheck :size="30"/>
            <h3>{{ mine ? '暂无与你相关的任务' : '还没有任务' }}</h3>
            <template v-if="manager && !mine">
              <p v-if="firstMember">先添加一位成员，再交办第一项工作。没有账号可在「组织」中邀请。</p>
              <p v-else-if="dashboard">在上方输入谁在何时交付什么，核对后派发。也可以从会议中提取任务。</p>
              <p v-else>点击「新建任务」输入一句安排，或从会议中提取任务。</p>
              <div class="empty-actions">
                <button v-if="directory.tenant.role === 'ADMIN'" :class="firstMember ? 'team-btn primary' : 'team-link'" @click="emit('org')">添加成员</button>
                <button class="team-link" @click="emit('project')">管理项目</button>
                <button class="team-link" @click="emit('meetings')">记录会议</button>
              </div>
            </template>
            <p v-else>分给你的工作也会出现在个人工作台的「团队待办」。打开任务即可认领、更新进展、求助和交付。</p>
          </div>
          <div v-else class="team-empty">
            <p>{{ filtered ? '没有符合筛选条件的任务' : '当前没有「' + filterLabels[filter] + '」的任务' }}</p>
            <button type="button" class="team-link" @click="reset">查看全部任务</button>
          </div>
        </div>
        <TaskBreakdown v-if="dashboard && !empty" :groups="result.groups" :unit-id="scope.unitId" :directory="directory" @drill="drill"/>
      </div>
    </template>
  </div>
</template>

<style scoped>
.toggle-filters { margin-left: auto; min-height: 36px; }
.explorer { display: grid; gap: 12px; grid-template-columns: minmax(0,1fr); }
.filters { display: grid; grid-template-columns: repeat(3,minmax(0,1fr)) minmax(160px,1.6fr) auto; gap: 10px; align-items: center; }
.filters :deep(.el-select__wrapper), .search { min-height: 37px; border-radius: 8px; background: white; box-shadow: 0 0 0 1px #dbe2ed inset; }
.filters :deep(.el-select__wrapper.is-focused), .search:focus-within { box-shadow: 0 0 0 1px #6699ed inset, var(--focus-ring); }
.search { display: flex; align-items: center; gap: 7px; padding: 0 12px; color: #798aa2; }
.search input { min-width: 0; flex: 1; background: none; border: 0; outline: 0; font: inherit; color: var(--text-strong); }
.search input::placeholder { color: #8494aa; }
.cards { display: grid; grid-template-columns: repeat(5, minmax(0,1fr)); padding: 12px; gap: 6px; }
.overall {
  grid-column: 1 / -1; display: flex; align-items: center; gap: 16px; flex-wrap: wrap;
  padding: 5px clamp(10px, 2vw, 25px) 14px; border-bottom: 1px solid #edf1f6; font-variant-numeric: tabular-nums;
}
.overall b { color: #184d9e; font-size: 16px; font-weight: 600; }
.overall button.pending { color: #184d9e; padding: 6px 10px; min-height: 36px; font-size: 14px; background: var(--surface-hover); }
.overall button.pending:focus-visible { outline: 2px solid #215fc8; outline-offset: 2px; }
.overall small { margin-left: auto; color: #536782; font-size: 14px; overflow-wrap: anywhere; }
.track { flex: 1; height: 6px; border-radius: 6px; background: #e6eef9; }
.track i { display: block; height: 100%; background: #3674d4; border-radius: inherit; }
.cards button { position: relative; background: none; border: 1px solid transparent; border-radius: 8px; padding: 10px clamp(10px, 2vw, 25px); text-align: left; color: #536782; }
.cards button:hover { background: #f6f9fd; }
.cards button[aria-pressed=true] { background: #f2f7ff; border-color: #d6e6ff; color: #215fc8; }
.cards span { display: flex; align-items: center; gap: 8px; font-size: 13px; }
.cards strong { display: block; font-weight: 630; font-size: clamp(24px, 2.5vw, 32px); line-height: 1.2; color: #1a2c42; margin-top: 9px; font-variant-numeric: tabular-nums; }
.cards .RISK svg, .cards .PENDING_CLAIM svg { color: #bc7108; }
.cards .OVERDUE svg, .cards .BLOCKED svg { color: #c64533; }
.cards .ACCEPTED svg { color: #168471; }
.cards .DECISION svg, .cards .SUBMITTED svg { color: #215fc8; }
.body { min-width: 0; }
.dashboard { display: grid; grid-template-columns: minmax(0,1.8fr) minmax(330px,1fr); gap: 18px; align-items: start; }
.listing { overflow: hidden; }
header, .list-title, .layouts, .empty-actions { display: flex; align-items: center; }
header { justify-content: space-between; gap: 8px; flex-wrap: wrap; padding: 14px 18px; }
.list-title select { font-weight: 630; color: #20354e; border: 0; font-size: 16px; background: transparent; padding-right: 4px; cursor: pointer; max-width: 180px; }
.list-title option { font-size: 14px; }
.layouts { gap: 2px; }
.layouts button[aria-pressed=true] { background: #eaf2ff; color: #215fc8; }
.attention { margin: -2px 20px 15px; color: #52647b; font-size: 13px; line-height: 1.9; }
.attention strong, .attention .first-action { font-weight: 620; margin-right: 9px; }
.attention button { font-size: inherit; vertical-align: baseline; }
.attention button:first-of-type { margin-left: 5px; }
.layout-note { margin: 0 18px 14px; }
.definition { font-size: 13px; line-height: 1.65; }
.definition p { margin: 0 0 10px; }
.team-empty { margin: 0; }
.team-empty h3 { margin: 10px 0 0; font-size: 16px; color: #334961; }
.empty-actions { justify-content: center; gap: 18px; flex-wrap: wrap; margin-top: 20px; }
@media (max-width:935px) {
  .dashboard { grid-template-columns: minmax(0,1fr); }
  .filters { grid-template-columns: repeat(2,minmax(0,1fr)); }
  .filters .team-link { justify-self: start; }
}
@media (max-width:680px) {
  .explorer { gap: 14px; }
  .cards { padding: 5px; gap: 1px; }
  .overall { gap: 10px; padding: 9px 7px 13px; }
  .overall b { font-size: 15px; }
  .overall small { font-size: 12px; }
  .track { order: 1; flex-basis: 100%; }
  .cards button { padding: 10px 0; text-align: center; }
  .cards span { font-size: 12px; justify-content: center; }
  .cards span svg { display: none; }
  .cards strong { font-size: 20px; }
  header { padding-inline: 10px; }
  .list-title select { font-size: 14px; max-width: 130px; }
  header .team-icon { width: 30px; }
}
</style>
