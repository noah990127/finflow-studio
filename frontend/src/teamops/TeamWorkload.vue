<script setup lang="ts">
import { computed, nextTick, ref, shallowRef, watch } from 'vue'
import { ArrowRight, Bot, Check, ChevronDown, ChevronRight, ChevronUp, CircleAlert, Search, UsersRound } from 'lucide-vue-next'
import { get } from './api'
import { indexUnits } from './directory'
import { dateTime, namesOf, riskLabels, statusLabels } from './labels'
import { assignmentFor, categories, followActions, keyOf, ordering, peopleFor, reviewLabel, type Filter,
  type LoadIntent, type LoadTasks, type Order, type Person, type TaskIntent, type Workload } from './workload'
import type { Directory, Task, TaskScope } from './types'
import TeamPager from './TeamPager.vue'

const props = defineProps<{ actor:string; directory:Directory; revision:number; assessmentLabel:string }>()
const emit = defineEmits<{ open:[id:string]; act:[intent:TaskIntent]; create:[scope:TaskScope]; weekly:[scope:TaskScope]; assess:[scope:TaskScope] }>()
const root = ref<HTMLElement>()
const queue = ref<HTMLElement>()
const data = shallowRef<Workload>()
const details = shallowRef<LoadTasks>()
const tenant = computed(() => props.directory.tenant.id)
const names = computed(() => namesOf(props.directory))
const project = ref('')
const unit = ref('')
const order = ref<Order>('focus')
const personKey = ref('')
const search = ref('')
const filter = ref<Filter>()
const page = ref(1)
const detailPage = ref(1)
const more = ref(true)
const rowCount = computed(() => more.value ? 12 : 4)
const detailSize = 3
const retry = ref(0)
const issue = ref('')
const taskIssue = ref('')
const busy = ref(false)
const loading = ref(false)
const collapsed = ref(false)
const hint = ref('')
const pendingOwner = ref('')
const scope = computed(() => ({ projectId:project.value, unitId:unit.value }))
const options = computed(() => {
  const d = props.directory
  const projects = new Set(d.managedProjects), units = new Set(d.managedUnits)
  return {
    projects:d.projects.filter(p => projects.has(p.id)),
    units:indexUnits(d.units,[]).rows.filter(u => units.has(u.id)),
  }
})
const scopeValue = computed({
  get: () => project.value ? 'p:' + project.value : unit.value ? 'u:' + unit.value : '',
  set: (id:string) => {
    project.value = id.startsWith('p:') ? id.slice(2) : ''
    unit.value = id.startsWith('u:') ? id.slice(2) : ''
    clearSearch()
    order.value = 'focus'
  },
})
const members = computed(() => data.value ? peopleFor(data.value, order.value, search.value, props.directory) : [])
const indexed = computed(() => new Map(props.directory.members.map(m=>[m.username,m])))
const selected = computed(() => members.value.find(p => keyOf(p) === personKey.value))
// An AI member is attributed to the delegating user. Never silently open a
// report for that user when the selected row represents just one of their agents.
const assessedOwner = computed(() => {
  const p = selected.value
  if (!p || 'name' in p || !p.open || p.inactive || !indexed.value.has(p.username)) return
  return { ...scope.value, owner:p.username }
})
const assign = computed(() => selected.value && assignmentFor(selected.value, props.directory, scope.value))
const visible = computed(() => members.value.slice((page.value-1)*rowCount.value,page.value*rowCount.value))
// Searching for an individual must not turn a single task into a full bar.
const scale = computed(() => {
  const rows = order.value === 'ai' ? data.value?.agents : data.value?.members
  return rows?.reduce((max,p) => Math.max(max,p.open),1) ?? 1
})
const summary = computed(() => data.value?.summary)
const focus = computed(() => selected.value || summary.value)
const selectedFilter = computed(() => filter.value || (selected.value || !focus.value?.risk ? 'OPEN' : 'RISK'))
const title = (p:Person) => 'name' in p ? p.name : p.displayName || p.username
const caption = (p:Person) => {
  if ('name' in p) return '由 ' + names.value.person(p.username) + ' 委派'
  const info = indexed.value.get(p.username)
  return [p.username, info?.position || (info?.unitId && names.value.unit(info.unitId))].filter(Boolean).join(' · ')
}
const metrics = computed(() => {
  const s = summary.value
  return s ? ([
    { key:'OPEN', count:s.open, label:'在手任务' },
    { key:'OVERDUE', count:s.overdue, label:'已逾期' },
    { key:'BLOCKED', count:s.blocked, label:'已阻塞' },
    { key:'NEEDS_HELP', count:s.feedback, label:'等我协调' },
    { key:'SUBMITTED', count:s.submitted, label:'待验收' },
    { key:'UNASSIGNED', count:s.unassigned, label:'待分派' },
    { key:'AI', count:s.ai, label:'AI 参与' },
  ] as const).filter(m => m.count || m.key === 'OPEN' || m.key === 'NEEDS_HELP' || selectedFilter.value === m.key) : []
})
function clearSearch() {
  search.value = hint.value = pendingOwner.value = personKey.value = ''
  filter.value = undefined
  page.value = detailPage.value = 1
}
function byMetric(id:Filter) {
  clearSearch()
  collapsed.value = false
  filter.value = id
  order.value = id === 'AI' || id === 'AI_REVIEW' ? 'ai' : 'focus'
  if (id !== 'AI') scrollTasks()
}
function scrollTasks() {
  void nextTick(() => {
    if (!queue.value || !stacked()) return
    queue.value.focus({ preventScroll:true })
    queue.value.scrollIntoView({ block:'start' })
  })
}
function stacked() {
  return !!queue.value && !!root.value && queue.value.clientWidth > root.value.clientWidth * .8
}
function returnToPeople(person:Person) {
  const index = members.value.findIndex(p => keyOf(p) === keyOf(person))
  if (index < 0) return
  page.value = 1 + Math.floor(index / rowCount.value)
  choose(person)
  void nextTick(() => {
    const button = root.value?.querySelectorAll<HTMLButtonElement>('.person')[index % rowCount.value]
    button?.focus({ preventScroll:true })
    button?.scrollIntoView({block:'nearest'})
  })
}
function choose(p:Person) {
  personKey.value = keyOf(p) === personKey.value ? '' : keyOf(p)
  if (filter.value !== 'AI_REVIEW') filter.value = order.value === 'ai' ? 'AI' : undefined
  hint.value = pendingOwner.value = ''
  detailPage.value = 1
  if (personKey.value) scrollTasks()
}
function showOwner() {
  if (!data.value || !pendingOwner.value) return
  const index = members.value.findIndex(p=>p.username === pendingOwner.value)
  if (index >= 0 && order.value !== 'ai') {
    personKey.value = keyOf(members.value[index]!)
    page.value = 1 + Math.floor(index / rowCount.value)
  } else {
    search.value = pendingOwner.value
    hint.value = index < 0 ? '当前管理范围和排序下未找到这位成员，请检查筛选。' : ''
  }
  pendingOwner.value = ''
}
function reveal(intent:LoadIntent = {order:'focus'}) {
  clearSearch()
  collapsed.value = false
  order.value = intent.order
  filter.value = intent.filter
  search.value = intent.search || ''
  project.value = intent.projectId || ''
  unit.value = intent.unitId || ''
  pendingOwner.value = intent.owner || ''
  if (search.value) hint.value = '同名成员请按账号区分，选择后查看任务。'
  void nextTick(() => {
    showOwner()
    root.value?.focus({ preventScroll:true })
    root.value?.scrollIntoView({block:'start'})
  })
}
defineExpose({ reveal })

watch([tenant,scope,() => props.directory,() => props.revision,retry], async ([id,params,dir],[old,previous,last],cleanup) => {
  const changed = id !== old || params !== previous || dir !== last
  if (changed) { data.value = undefined; details.value = undefined }
  let stale = false
  cleanup(() => { stale = true })
  busy.value = true
  issue.value = ''
  try {
    const result = await get<Workload>(id, '/workload', params)
    if (stale) return
    data.value = result
    showOwner()
    if (personKey.value && !selected.value) {
      personKey.value = ''
      hint.value = '成员或权限已变化，已返回当前范围。'
    }
    page.value = Math.min(page.value,Math.max(1,Math.ceil(members.value.length / rowCount.value)))
  } catch (e) {
    if (!stale) {
      data.value = details.value = undefined
      issue.value = (e as Error).message
    }
  } finally { if (!stale) busy.value = false }
}, { immediate:true })

const target = computed(() => JSON.stringify([scope.value,selected.value && keyOf(selected.value),selectedFilter.value,detailPage.value]))
watch([data,target,collapsed],async ([snapshot,key,hidden],[,prior],cleanup) => {
  let stale = false
  cleanup(() => { stale = true })
  if (key !== prior || !snapshot || hidden) details.value = undefined
  taskIssue.value = ''
  loading.value = false
  if (!snapshot || hidden || !focus.value?.open) { details.value = undefined; return }
  const p = selected.value
  loading.value = true
  try {
    const response = await get<LoadTasks>(tenant.value, '/workload/tasks', {
      ...scope.value, owner:p?.username || '', agent:p && 'name' in p ? p.name : '',
      filter:selectedFilter.value, page:detailPage.value, size:detailSize,
    })
    if (stale) return
    if (!response.items.length && detailPage.value > 1) { detailPage.value = 1; return }
    details.value = response
  } catch (e) {
    if (!stale) {
      details.value = undefined
      taskIssue.value = (e as Error).message
      if ([401,403,404].includes((e as {status?:number}).status || 0)) {
        data.value = undefined
        issue.value = '权限已变化，请刷新后核对可管理的范围。'
      }
    }
  } finally { if (!stale) loading.value = false }
})
const actionNames = { GUIDANCE:'回复求助', REMIND:'催办', ASSIGN:'安排负责人', BLOCK:'反馈困难' }
function act(task:Task, action:TaskIntent['action']) {
  emit('act',{id:task.id, version:task.version, action})
}
function onSearch() {
  if (filter.value !== 'AI_REVIEW') filter.value = order.value === 'ai' ? 'AI' : undefined
  page.value = detailPage.value = 1
  personKey.value = pendingOwner.value = hint.value = ''
}
function changeOrder() {
  clearSearch()
  if (order.value === 'ai') filter.value = 'AI'
}
</script>

<template>
  <section ref="root" class="team-box workload ux-surface" tabindex="-1" aria-label="团队分工" :aria-busy="busy">
    <header class="tools">
      <div class="inline">
        <h2 class="ux-section-title"><UsersRound :size="17" aria-hidden="true"/>成员工作量</h2>
        <span v-if="data" class="ux-caption">{{ data.members.length }} 人</span>
        <button v-if="summary?.aiReview" class="team-link review" data-kind="AI_REVIEW" type="button"
          :aria-pressed="!selected && !collapsed && selectedFilter==='AI_REVIEW'" @click="byMetric('AI_REVIEW')">
          <Bot :size="16" aria-hidden="true"/> AI 参与待验收 {{ summary.aiReview }}
        </button>
      </div>
      <div class="inline actions">
        <select v-model="scopeValue" aria-label="分工统计范围">
          <option value="">全部管理范围</option>
          <optgroup v-if="options.units.length" label="部门与下属团队">
            <option v-for="u in options.units" :key="u.id" :value="'u:'+u.id">{{ u.path }}</option>
          </optgroup>
          <optgroup v-if="options.projects.length" label="项目">
            <option v-for="p in options.projects" :key="p.id" :value="'p:'+p.id">{{ p.name }}</option>
          </optgroup>
        </select>
        <button class="team-link" :disabled="!!issue || !data" type="button"
          :title="scopeValue ? '按所选管理范围生成周报，同步切换任务明细范围' : '按全部可见团队任务生成周报'"
          @click="emit('weekly',scope)">{{project ? '项目周报' : unit ? '部门周报' : '团队周报'}}</button>
        <button class="team-icon" :title="collapsed ? '展开团队分工' : '收起团队分工'" :aria-label="collapsed ? '展开团队分工' : '收起团队分工'" :aria-expanded="!collapsed" @click="collapsed=!collapsed">
          <ChevronDown v-if="collapsed" :size="17"/><ChevronUp v-else :size="17"/>
        </button>
      </div>
    </header>
    <p v-if="issue" class="team-alert" role="alert">{{ issue }} <button class="team-link" @click="retry++">重新读取</button></p>
    <p v-else-if="!data" role="status">正在汇总可管理的团队工作…</p>
    <template v-else>
      <div v-if="!collapsed || summary?.open" class="metrics" role="group" aria-label="按任务状态查看分工">
        <button v-for="m in metrics" :key="m.key" type="button" :data-kind="m.key" :class="{warn:m.count && ['NEEDS_HELP','OVERDUE','BLOCKED'].includes(m.key)}"
          :aria-pressed="!selected && !collapsed && selectedFilter === m.key" @click="byMetric(m.key)">
          <span>{{m.label}}</span><strong>{{m.count}}</strong>
        </button>
      </div>
      <div v-if="!collapsed" class="board">
        <div class="people">
          <div class="tools">
            <label class="search"><Search :size="15"/><input type="search" placeholder="姓名、账号或技能" aria-label="查找分工成员" v-model="search" @input="onSearch"/></label>
            <select v-model="order" aria-label="成员排序" @change="changeOrder">
              <option v-for="(label,key) in ordering" :value="key" :key="key">{{ label }}</option>
            </select>
          </div>
          <p v-if="order === 'less'" class="ux-caption">按执行中任务从少到多排列，排除当前不可用成员。分派前请确认工时和技能。</p>
          <p v-else-if="order === 'ai'" class="ux-caption">仅列已在团队任务中公开的委派，按负责人和 AI 名称分组。进度由负责人确认。</p>
          <p v-if="hint" role="status">{{hint}}</p>
          <div v-if="visible.length" class="person-list">
            <button type="button" v-for="p in visible" class="person" :key="keyOf(p)"
                :aria-pressed="personKey===keyOf(p)" @click="choose(p)">
              <span class="identity">
                <span class="avatar" aria-hidden="true"><Bot v-if="'name' in p" :size="17"/><template v-else>{{ Array.from(title(p))[0] }}</template></span>
                <span class="copy"><b>{{title(p)}}</b><small v-if="caption(p) !== title(p)" class="ux-caption">{{caption(p)}}</small></span>
              </span>
              <span class="bar">
                <span>在手 <b>{{p.open}}</b><template v-if="p.submitted"> · 待验 {{p.submitted}}</template></span>
                <i role="img" :aria-label="`在手 ${p.open} 项，其中有风险 ${p.risk} 项`" :title="`在手 ${p.open} 项，其中有风险 ${p.risk} 项`">
                  <i :style="{width:(p.open / scale * 100)+'%'}"><i v-if="p.open" :style="{width:(100*p.risk/p.open)+'%'}"/></i>
                </i>
              </span>
              <span class="state">
                <strong v-if="'inactive' in p && p.inactive" class="warn">需交接</strong>
                <strong v-else-if="'unavailable' in p && p.unavailable">暂不可用</strong>
                <strong v-else-if="p.feedback" class="warn">{{p.feedback}} 项求助</strong>
                <strong v-else-if="p.overdue" class="warn">{{p.overdue}} 项逾期</strong>
                <strong v-else-if="p.blocked" class="warn">{{p.blocked}} 项阻塞</strong>
                <strong v-else-if="p.due">{{p.due}} 项临期</strong>
                <strong v-else-if="p.stale">{{p.stale}} 项未更新</strong>
                <span v-else>{{p.open ? (p.risk ? p.risk+' 项风险' : '暂无风险') : '未见在手任务'}}</span>
                <small class="ux-caption" v-if="p.lastProgressAt">更新 {{ dateTime(p.lastProgressAt).slice(5) }}</small>
              </span>
              <ChevronRight :size="14" aria-hidden="true"/>
            </button>
          </div>
          <p v-else class="empty">{{search ? '未匹配到成员，请更换关键词。' : order === 'ai' ? '当前没有已公开的 AI 协作任务。' : '当前范围没有符合条件的成员。'}}</p>
          <div class="tools" v-if="members.length > 4">
            <button type="button" class="team-link" @click="more=!more;page=1">{{more ? '精简显示' : '展开名单'}} · {{members.length}} 人次</button>
            <TeamPager :size="rowCount" :total="members.length" :page="page" @change="page=$event"/>
          </div>
        </div>
        <div class="queue" ref="queue" tabindex="-1" role="region" :aria-label="selected ? title(selected) + '的任务' : '团队跟进'" :aria-busy="loading">
          <div class="tools">
            <div class="inline">
              <h3 class="ux-section-title">{{selected ? title(selected) : '团队跟进'}}</h3>
              <button v-if="selected" class="team-link" @click="returnToPeople(selected)">返回团队</button>
            </div>
            <select :value="selectedFilter" aria-label="筛选跟进事项" @change="filter=($event.target as HTMLSelectElement).value as Filter; detailPage=1">
              <option v-for="(label,key) in categories" :value="key" :key="key">{{label}}</option>
            </select>
          </div>
          <div v-if="selected" class="tools selection">
            <span class="ux-caption">{{caption(selected)}} · 在手 {{selected.open}} 项<template v-if="selected.overdue"> · {{selected.overdue}} 逾期</template><template v-if="selected.blocked"> · {{selected.blocked}} 阻塞</template><template v-if="selected.due"> · {{selected.due}} 临期</template></span>
            <button type="button" v-if="assessedOwner && assessmentLabel" class="team-link assess"
              :title="'按当前部门或项目与负责人筛选任务，并在助手中核对 ' + title(selected) + ' 的工作'"
              @click="emit('assess', assessedOwner)">{{ assessmentLabel }}</button>
            <button type="button" v-if="assign" class="team-link" @click="emit('create',assign)">安排新任务<ArrowRight :size="14"/></button>
          </div>
          <p v-if="taskIssue" role="alert">{{taskIssue}} <button class="team-link" @click="retry++">重试</button></p>
          <p v-else-if="loading && !details" role="status">正在读取任务…</p>
          <div v-else-if="!details?.items.length" class="empty">
            <Check :size="18"/><p>{{focus?.open ? '当前筛选下没有任务。' : '当前范围未记录在手任务。'}}</p>
            <button v-if="focus?.open && selectedFilter!=='OPEN'" class="team-link" @click="filter='OPEN';detailPage=1">查看在手任务</button>
          </div>
          <template v-else>
            <article v-for="task in details.items" :key="task.id">
              <button class="task-info" type="button" :title="task.title" @click="emit('open',task.id)">
                <strong>{{task.title}}</strong>
                <span class="inline ux-caption">
                  <b class="progress" :class="{warn:task.status==='BLOCKED'}">{{reviewLabel(task,names.person) || statusLabels[task.status]}} {{task.status==='SUBMITTED' ? 100 : task.progress}}%</b>
                  <span><template v-if="!selected || 'name' in selected">{{names.person(task.owner)}} · </template>{{task.projectId ? names.project(task.projectId) : names.unit(task.unitId)}}</span>
                </span>
                <span class="inline handoff" v-if="details.participants?.[task.id]">AI 参与 · {{ details.participants[task.id] }}</span>
                <span v-if="task.lastNote" class="note" :title="task.lastNote">{{task.lastNote}}</span>
                <span v-if="task.risks.length || task.dueAt" class="inline ux-caption">
                  <b v-if="task.risks.length" class="warn">{{task.risks.map(r=>riskLabels[r] || r).join(' · ')}}</b>
                  <span v-if="task.dueAt">{{dateTime(task.dueAt)}} 截止</span>
                </span>
              </button>
              <div class="inline follow">
                <button v-for="a in followActions(task,actor)" :key="a" class="team-btn" :disabled="loading || busy" @click="act(task,a)">{{a==='ASSIGN' && task.owner ? '改派' : actionNames[a]}}</button>
                <button v-if="!followActions(task,actor).length" class="team-link" @click="emit('open',task.id)">{{task.actions.includes('ACCEPT') ? '验收成果' : '查看详情'}}</button>
              </div>
            </article>
            <TeamPager :size="detailSize" :total="details.total" :page="detailPage" @change="detailPage=$event"/>
          </template>
        </div>
      </div>
      <details v-if="!collapsed">
        <summary><CircleAlert :size="15"/> 工作量说明 <span class="ux-caption">{{dateTime(data.asOf)}} 统计</span></summary>
        <p>只统计所选管理范围内未验收的正式任务，含待验收。条形长度按该范围内的最大在手数量计算，搜索成员不会改变比例。橙色表示有风险的任务，同一项风险不重复计数。临期指今天至未来 {{data.dueDays}} 天内到期且未逾期。更新时间只看执行反馈。</p>
        <p>任务数量不代表工时、空闲或绩效。「AI 参与待验收」只含有公开委派记录且已提交的任务。它们仍计在负责人名下，团队总量只算一次。私人待办、未同步到团队的其他系统工作不在统计内。</p>
      </details>
    </template>
  </section>
</template>

<style scoped>
.workload { container-type:inline-size; padding:16px; display:grid; grid-template-columns:minmax(0,1fr); gap:16px; scroll-margin-top:74px; min-width:0; overflow-wrap:anywhere; }
.workload:focus-visible { outline:2px solid #215fc8; outline-offset:2px }
.workload :is(h2,h3,p) { margin:0 }
.workload :is(button,input,select) { min-width:0; max-width:100% }
.workload .team-link { min-height:36px; }
.workload :is(button,summary,select) { cursor:pointer }
.workload :is(button,summary,select,input):focus-visible { outline:2px solid #286ac3; outline-offset:2px }
.workload select,.search { color:var(--text-body); border:1px solid #dce4ee; border-radius:8px; background:white; padding:5px 8px; min-height:36px; }
.workload select { max-width:min(245px,100%) }
.workload select:hover,.search:focus-within { border-color:#8baedc }
.workload :is(h2,.inline,.tools,.search,.identity,summary) { display:flex; gap:8px; align-items:center; min-width:0 }
.workload :is(h2,.inline,.tools) { flex-wrap:wrap }
.tools { justify-content:space-between }
.inline.actions { max-width:100% }
.metrics { display:grid; grid-template-columns:repeat(auto-fit,minmax(116px,1fr)); gap:4px; border-radius:10px; background:var(--surface-subtle); padding:4px; }
.metrics button { display:flex; min-height:36px; align-items:baseline; gap:4px 10px; flex-wrap:wrap; text-align:left; padding:10px 14px; background:transparent; border:1px solid transparent; border-radius:8px; color:var(--text-body); }
.metrics button[aria-pressed=true] { color:#164f9c; background:white; border-color:#b1ccf0; box-shadow:0 1px 2px #193b8110 }
.metrics button:hover,.person:hover,.task-info:hover { background:var(--surface-hover); }
.metrics strong { font-size:var(--font-title); font-weight:600; line-height:1.2; font-variant-numeric:tabular-nums; }
.metrics button.warn strong,.workload .warn { color:#aa461a }
.metrics button.warn { color:var(--text-body) }
.board { display:grid; grid-template-columns:minmax(0, 1fr) minmax(0, 1.16fr); gap:20px; min-width:0; }
.people,.queue { display:flex; flex-direction:column; min-width:0; gap:8px }
.queue { border-left:1px solid #e6ebf1; padding-left:20px; scroll-margin-top:112px; }
.queue:focus-visible { outline:2px solid #286ac3; outline-offset:3px; border-radius:6px }
.selection { background:var(--surface-subtle); border-radius:8px; padding:4px 10px; gap:2px 12px }
.selection .ux-caption { flex:1 1 auto; color:var(--text-body) }
.search { flex:1 1 130px; padding-block:0 }
.search input { width:100%; background:transparent; border:0; height:32px; }
.search svg,.identity .avatar { flex:none }
.person-list { display:grid; gap:2px }
.person { display:grid; width:100%; gap:10px; grid-template-columns:minmax(125px,1.2fr) minmax(90px,1fr) minmax(104px,.95fr) 14px;
  align-items:center; text-align:left; background:white; border:1px solid transparent; border-radius:8px; padding:10px; color:inherit; scroll-margin-top:112px }
.person[aria-pressed=true] { border-color:#bed5f5; background:#eff6ff; box-shadow:inset 3px 0 #215fc8 }
.person[aria-pressed=true] :is(.copy b,svg) { color:#175cab }
.person > svg { color:var(--text-muted) }
.state,.copy,.bar { display:grid; min-width:0; gap:2px }
.person b, .person strong { font-weight:600 }
.person .avatar { display:grid; place-items:center; width:32px; height:32px; border-radius:50%; background:#e8f1ff; color:#1c5fab; font-weight:600 }
.person:not([aria-pressed=true]) .avatar { color:#526782; background:#f1f4f8 }
.person[aria-pressed=true] .avatar { color:white; background:#215fc8 }
.bar { gap:6px; font-variant-numeric:tabular-nums }
.bar i { display:block; height:6px; background:#e8eef5; overflow:hidden; border-radius:4px }
.bar i i { background:#578ad8 }
.bar i i i { background:#df8951 }
.state { text-align:right }
.state > span { color:var(--text-muted) }
.queue article { display:flex; gap:12px; justify-content:space-between; align-items:center; border-top:1px solid #e8edf3; padding-top:8px; }
.selection + article { border:0; padding-top:0 }
.task-info { padding:4px; display:grid; grid-template-columns:minmax(0,1fr); gap:4px; text-align:left; background:transparent; border:none; color:var(--text-strong); border-radius:6px; flex:1 }
.task-info .inline { gap:2px 8px }
.progress { color:#175cab; font-weight:600; font-variant-numeric:tabular-nums }
.workload .review,.workload .handoff { color:#175cab; min-width:0; gap:4px 8px }
.workload .review { min-height:36px; border-radius:8px; padding:4px 8px; background:#eff6ff }
.workload .review[aria-pressed=true] { box-shadow:0 0 0 1px #9dbde6 inset }
.task-info strong,.note { display:-webkit-box; -webkit-box-orient:vertical; -webkit-line-clamp:2; overflow:hidden }
.note { color:var(--text-body) }
.inline.follow { justify-content:flex-end; max-width:142px }
.follow .team-btn { padding-inline:9px }
.follow .team-btn:first-child { color:#175cab; border-color:#c3d8f6 }
.empty { display:flex; gap:8px; align-items:center; justify-content:center; flex-wrap:wrap; color:var(--text-muted); min-height:90px; }
details { border-top:1px solid #edf1f5; padding-top:8px }
summary { width:fit-content; min-height:36px; flex-wrap:wrap; color:var(--text-body) }
summary::after { content:'展开'; color:#215fc8 }
details[open] summary::after { content:'收起' }
details p { padding-top:6px }
@container (max-width:1060px) {
  .metrics button { flex-direction:column; padding:8px; }
  .inline.follow { max-width:90px }
}
@container (max-width:850px) {
  .board { grid-template-columns:minmax(0,1fr) }
  .queue { border:none; border-top:1px solid #dfe6ee; padding:14px 0 0 }
  .metrics button { flex-direction:row }
  .inline.follow { max-width:142px }
}
@container (max-width:490px) {
  .workload select { max-width:100% }
  .inline.actions { width:100%; gap:6px }
  .actions select { flex:1 1 110px }
  .metrics button { padding:6px 8px; justify-content:space-between; gap:4px }
  .person { grid-template-columns:minmax(0,1fr) minmax(98px,.72fr); gap:4px 8px; padding:8px }
  .person .bar { grid-column:1 / -1; grid-template-columns:min(44%,118px) minmax(0,1fr); gap:8px; align-items:center }
  .selection .ux-caption { flex-basis:100%; padding-top:4px }
  .state { grid-row:1; grid-column:2 }
  .person > svg { display:none }
  .queue article { align-items:stretch; flex-direction:column; padding-block:6px }
  .inline.follow { justify-content:flex-start; max-width:100% }
  .people :deep(.team-pagination) { flex-wrap:wrap; padding:0 }
  summary .ux-caption { order:1; flex-basis:100% }
}
</style>
