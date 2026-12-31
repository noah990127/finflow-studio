<script setup lang="ts">
import { computed, ref, shallowRef, watch } from 'vue'
import { ArrowUpRight, CalendarClock, ChevronDown, CircleCheck, History, SunMedium, UsersRound, FileText } from 'lucide-vue-next'
import { get, write } from './api'
import { dateTime, namesOf, statusLabels } from './labels'
import { canAssignTasks, canLead } from './teamShortcuts'
import { decisionLabel } from './decisions'
import { actionLabels, message } from './formSupport'
import { objectiveSummary, remaining, states } from './objectives'
import type { Directory, Task } from './types'
import { pendingMethodLabel, type ReviewHead, type MethodEntry } from './playbooks'
import { todayQueues, visibleFocus, hostedDrafts, mailPriority, memberQueue, needsDraftLink, primaryQueue, mailLabel, explain, meetingAction, todayActions, type Agenda, type Changes, type Digest, type TodayAction } from './todayFocus'
import TeamPager from './TeamPager.vue'
import DeliveryRisks from './DeliveryRisks.vue'
import type { TaskIntent } from './workload'
import ImpactPanel from './ImpactPanel.vue'

const props = defineProps<{ directory: Directory; actor: string; revision: number; analyze?: () => void; counts?: Record<string,number>; shownTasks?: Task[]; selectedQueue?:string }>()
const emit = defineEmits<{ workload:[]; weekly:[]; act:[intent:TaskIntent]; open: [id: string]; decision: [id: string]; project: [id: string]; drill: [filter: string]
  methods: [entry: MethodEntry]; decisions: []; meetings: []; meeting: [id: string]; brief: [id: string] }>()
const tenant = props.directory.tenant.id
const digest = shallowRef<Digest>()
const agenda = shallowRef<Agenda>()
const expanded = ref(false)
const kind = ref<'SIGNALS'|'TASKS'>('TASKS')
const followPage = ref(1)
const followRetry = ref(0)
const followError = ref('')
type FollowItem = Digest['queue']['items'][number] | NonNullable<Digest['signals']>[number]
type FollowPage = { total: number; items: FollowItem[] }
const current = shallowRef<FollowPage>()
function selectQueue(next: 'SIGNALS'|'TASKS') {
  expanded.value = true
  kind.value = next
  followPage.value = 1
}
watch([digest, expanded, kind, followPage, followRetry], async ([data, visible, selected, number], _, cancel) => {
  current.value = undefined
  followError.value = ''
  if (!data || !visible) return
  const first = selected === 'TASKS' ? data.queue : { items:data.signals ?? [], total:data.signalCount ?? 0 }
  if (selected === 'SIGNALS' && !first.total) return selectQueue('TASKS')
  if (number <= 1) { current.value = first; return }
  if (number > Math.ceil(first.total / 10)) { followPage.value = Math.max(1, Math.ceil(first.total / 10)); return }
  let stale = false
  cancel(() => { stale = true })
  try {
    const result = await get<FollowPage>(tenant, '/today/follow-up', { kind:selected, page:number })
    if (stale) return
    if (!result.items.length) { followPage.value = 1; retry.value++; return }
    current.value = result
  } catch (e) { if (!stale) followError.value = message(e) }
})
const error = ref('')
const agendaIssue = ref('')
const retry = ref(0)
const names = computed(() => namesOf(props.directory))
const drafts = computed(() => hostedDrafts(agenda.value))
const mail = computed(() => mailPriority(agenda.value?.mailChecks))
const immediate = computed(() => canLead(props.directory) ? primaryQueue(props.counts) : memberQueue(props.counts))
const canCapture = computed(() => !!props.counts?.ACCEPTED_THIS_WEEK && !!props.directory.projects.length)
const pendingMethods = ref('')
const methodsIssue = ref(false)
const methodsRetry = ref(0)
// Read the first authorized page only; discard the content once the label is computed.
// The actual review opens the library and rechecks both status and project permissions.
watch([() => props.directory, () => props.revision, methodsRetry], async ([dir],[prior],cancel) => {
  let stale = false
  cancel(() => { stale = true })
  if (dir !== prior) { pendingMethods.value = ''; methodsIssue.value = false }
  if (!dir.managedProjects.length) return
  try {
    const page = await get<ReviewHead>(dir.tenant.id,'/playbooks',{view:'REVIEW',page:1})
    if (!stale) { pendingMethods.value = pendingMethodLabel(page); methodsIssue.value = false }
  } catch {
    if (!stale) { pendingMethods.value = ''; methodsIssue.value = true }
  }
}, { immediate:true })
const calendar = computed(() => digest.value && agenda.value
  ? meetingAction(agenda.value.upcoming, props.directory.managedProjects, Date.parse(digest.value.asOf)) : undefined)
const focus = computed(() => digest.value ? todayActions(digest.value, calendar.value, drafts.value[0],
  id => id === props.actor ? '我负责' : names.value.person(id), !canLead(props.directory)) : [])
const lead = computed(() => canLead(props.directory))
const cards = computed(() => visibleFocus(focus.value,props.shownTasks,expanded.value))
const queues = computed(() => todayQueues(props.counts, lead.value, immediate.value))
const moreDrafts = computed(() => needsDraftLink(drafts.value, cards.value))
function follow(item: TodayAction) {
  switch (item.target) {
    case 'decision': return emit('decision', item.id)
    case 'task': return emit('open', item.id)
    case 'project': return emit('project', item.id)
    case 'meeting': return emit('meeting', item.id)
    case 'brief':
      if (props.directory.managedProjects.includes(item.id)) return emit('brief', item.id)
      return emit('meetings')
    case 'agenda': return emit('meetings')
  }
}
const extra: Record<string, string> = {
  DEPENDENCY_READY: '前置任务已全部验收', STAGE_PLAN: '确认执行计划', STAGE_SUBMIT: '提交阶段证据',
  STAGE_VERIFY: '阶段核验通过', STAGE_RETURN: '退回阶段证据',
}
const review = shallowRef<Digest>()
const changes = shallowRef<Changes>()
const page = ref(1)
const marking = ref(false)
const reviewIssue = ref('')
const reviewOpen = ref(false)
const readThrough = ref(0)
const remainingChanges = computed(() => Math.max(0, (changes.value?.total ?? 0) - readThrough.value * 20))
watch([() => props.revision, retry], async (_, __, invalidate) => {
  let stale = false
  invalidate(() => { stale = true })
  void get<Agenda>(tenant, '/agenda').then(a => {
    if (!stale) { agenda.value = a; agendaIssue.value = '' }
  }).catch(() => {
    if (!stale) { agenda.value = undefined; agendaIssue.value = '日程读取失败' }
  })
  try {
    const data = await get<Digest>(tenant, '/today')
    if (stale) return
    digest.value = data
    error.value = ''
    // A scope change must also invalidate any open review, including later pages.
    if (reviewOpen.value && !marking.value) {
      if (review.value?.since !== data.since) startReview()
      else if (review.value?.revision !== data.revision && data.since >= 0) void loadChanges(page.value)
    }
  } catch (e) {
    if (!stale) {
      digest.value = undefined
      error.value = message(e)
      reviewOpen.value = false
    }
  }
}, { immediate: true })

let request = 0
function startReview() {
  readThrough.value = 1
  review.value = digest.value
  changes.value = digest.value?.changes
  page.value = 1
  reviewIssue.value = ''
  reviewOpen.value = true
  request++
}
async function loadChanges(p: number) {
  const snapshot = review.value
  if (!snapshot || snapshot.since < 0) return
  const seq = ++request
  changes.value = undefined
  reviewIssue.value = ''
  try {
    const rows = await get<Changes>(tenant, '/today/changes', { since: snapshot.since, until: snapshot.revision, page: p })
    if (request !== seq) return
    if (p > 1 && !rows.items.length) return void loadChanges(1)
    if (rows.total !== snapshot.changes.total && p > 1) return void loadChanges(1)
    if (rows.total !== snapshot.changes.total) {
      review.value = {...snapshot, changes:rows}
      readThrough.value = 1
    }
    if (p === readThrough.value + 1) readThrough.value = p
    page.value = p
    changes.value = rows
    reviewIssue.value = ''
  } catch (e) {
    if (seq === request) reviewIssue.value = message(e)
  }
}
async function mark() {
  if (!review.value || marking.value || !changes.value || remainingChanges.value) return
  marking.value = true
  try {
    await write(tenant, '/today/checkpoint', { revision: review.value.revision, confirmed: true })
    reviewOpen.value = false
    retry.value++
  } catch (e) { reviewIssue.value = message(e) }
  finally { marking.value = false }
}
</script>

<template>
  <section v-if="digest" class="today team-box ux-surface" :class="{expanded,leadView:lead}" aria-label="今日重点">
    <div class="headline">
      <h2 class="ux-section-title"><SunMedium :size="18"/>今日重点</h2>
      <template v-if="!focus.length">
        <span v-if="!agenda && !agendaIssue" class="quiet" role="status">正在读取日程…</span>
        <span v-else-if="!pendingMethods && !methodsIssue && !immediate && !agendaIssue && !digest.signalCount && !digest.blockers?.total && !digest.queue.total && !digest.decisionCount && !digest.objectives.behindCount && !digest.objectives.overdueCount && !mail.length && !drafts.length" class="quiet"><CircleCheck :size="16"/>当前没有优先事项</span>
      </template>
      <button v-if="immediate" class="team-link priority" :title="immediate.detail" @click="emit('drill',immediate.filter)">{{ immediate.label }}</button>
      <button v-if="digest.decisionCount" class="team-link" @click="emit('decision','')">待处理决策 {{ digest.decisionCount }}</button>
      <button v-else class="team-link" @click="emit('decisions')">决策记录</button>
      <button v-if="expanded || (digest.lastReview && digest.changes.total)" class="team-link" @click="startReview"><History :size="15"/>{{ digest.lastReview ? '新变化 ' + digest.changes.total : '跟踪变化' }}</button>
      <button class="team-link" :aria-expanded="expanded" @click="expanded = !expanded">{{ expanded ? '收起' : '查看简报' }}<ChevronDown :size="15"/></button>
    </div>
    <div v-if="!expanded && queues.length" class="queues" role="group" :aria-label="lead?'按需处理':'按进度查看'">
      <button v-for="q in queues" :key="q.filter" type="button" :class="{warn:q.warn}"
        :aria-pressed="q.filter===selectedQueue" @click="emit('drill',q.filter===selectedQueue ? 'OPEN' : q.filter)">
        <span>{{q.label}}</span><b>{{q.count}}</b><ArrowUpRight :size="15" aria-hidden="true"/>
      </button>
    </div>
    <div v-if="cards.length" class="priorities">
      <button v-for="(item, index) in cards" :key="item.target + ':' + item.id"
        type="button" :class="{ lead: index === 0 }" :title="[item.label, item.title, item.detail].join(' · ')" @click="follow(item)">
        <span class="action"><b>{{ item.label }}</b><span>{{ item.title }}</span></span>
        <small v-if="item.detail" class="ux-caption">{{ item.detail }}</small>
        <ArrowUpRight :size="16" aria-hidden="true"/>
      </button>
    </div>
    <DeliveryRisks v-if="digest.blockers" @refresh="retry++" :tenant="tenant" :actor="actor" :person="names.person"
      :initial="digest.blockers" :as-of="digest.asOf" :analyze="analyze" :key="tenant+':'+actor"
      @open="emit('open',$event)" @act="emit('act',$event)"/>
    <div class="facts" v-if="pendingMethods || methodsIssue || canCapture || agendaIssue || (!expanded && (digest.signalCount || digest.signalsTruncated)) || digest.queue.risks || moreDrafts || mail.length || (expanded && (digest.queue.assigned || digest.objectives.activeCount))">
      <button v-if="agendaIssue" type="button" class="warn" @click="retry++">日程未同步，重试</button>
      <button v-if="!expanded && (digest.signalCount || digest.signalsTruncated)" class="warn" @click="selectQueue('SIGNALS')">需协调 {{ digest.signalCount }}{{ digest.signalsTruncated ? '（部分）' : '' }}</button>
      <button v-if="expanded && digest.queue.assigned" @click="emit('drill','DELEGATED')">我交办的未结任务 {{ digest.queue.assigned }}</button>
      <button v-if="digest.queue.risks" class="warn" @click="emit('drill','DELEGATED_RISK')">交办有风险 {{ digest.queue.risks }}</button>
      <span v-if="expanded && digest.objectives.activeCount">
        {{ objectiveSummary(digest.objectives.activeCount, digest.objectives.metCount, digest.objectives.unreportedCount) }}
        <template v-if="digest.objectives.behindCount || digest.objectives.overdueCount"> · 滞后或逾期 {{ digest.objectives.behindCount + digest.objectives.overdueCount }}</template>
      </span>
      <button v-if="moreDrafts" @click="emit('meeting',drafts[0].meetingId)">待确认纪要 {{ drafts.length }}</button>
      <button v-if="mail.length" :class="{ warn: ['UNCERTAIN','FAILED'].includes(mail[0].state) }" @click="emit('meeting',mail[0].meetingId)">{{ mailLabel[mail[0].state] }}<template v-if="mail.length>1"> · 共 {{mail.length}} 封待核对</template></button>
      <button v-if="methodsIssue" type="button" class="warn" @click="methodsRetry++">方法审核未同步，重试</button>
      <button v-else-if="pendingMethods" type="button" class="priority" @click="emit('methods','REVIEW')">{{pendingMethods}}</button>
      <button v-if="canCapture" type="button" @click="emit('methods','WEEK')">从本周验收整理经验</button>
    </div>
    <div v-if="canAssignTasks(directory) || counts?.ALL" class="daily-actions">
      <button v-if="canAssignTasks(directory)" data-testid="today-workload-link" class="team-link" type="button" @click="emit('workload')">
        <UsersRound :size="16" aria-hidden="true"/>查看团队分工
      </button>
      <button v-if="counts?.ALL" class="team-link" type="button" @click="emit('weekly')">
        <FileText :size="16" aria-hidden="true"/>{{lead?'团队周报':'我的周报'}}
      </button>
    </div>
    <div v-if="expanded" class="briefing">
      <div>
        <div class="queue-switch" role="group" aria-label="跟进范围">
          <button type="button" :aria-pressed="kind==='TASKS'" @click="selectQueue('TASKS')">优先跟进 {{ digest.queue.total }}</button>
          <button v-if="digest.signalCount" type="button" :aria-pressed="kind==='SIGNALS'" @click="selectQueue('SIGNALS')">需协调 {{ digest.signalCount }}</button>
        </div>
        <p v-if="kind==='SIGNALS'" class="ux-caption">已逾期或 14 天内到期的工作，按协调原因和期限排序。忙闲和工作量仅供协调。</p>
        <p v-else class="ux-caption">优先处理协调与审批，再看执行和交办风险。</p>
        <p v-if="followError" role="alert" class="team-alert">{{ followError }} <button class="team-link" @click="followRetry++">重试</button></p>
        <p v-else-if="!current" role="status">正在读取跟进事项…</p>
        <div v-else class="follow-items">
          <button v-for="t in current.items" :key="t.id" class="row" @click="emit('open', t.id)">
            <template v-if="'status' in t">
              <span>{{ explain(t) }} · {{ t.title }}</span>
              <small class="ux-caption">{{ t.priority }} · {{ t.owner === actor ? '我' : names.person(t.owner) }} · {{ statusLabels[t.status] }} · {{ dateTime(t.dueAt) }}</small>
            </template>
            <template v-else>
              <span>{{ t.title }} · {{ names.person(t.owner) }}</span>
              <small class="ux-caption warn">{{ t.reason }}</small>
            </template>
          </button>
          <p v-if="!current.items.length">暂无需优先跟进的任务。</p>
          <TeamPager :page="followPage" :size="10" :total="current.total" @change="followPage = $event"/>
        </div>
        <button class="team-link" @click="emit('drill','MY_NEXT')">我能认领或推进的任务</button>
      </div>
      <div>
        <h3 class="ux-section-title">决策与目标</h3>
        <button v-for="d in digest.decisions" :key="d.id" class="row" @click="emit('decision',d.id)">
          <span>{{ decisionLabel(d) }} · {{ d.question }}</span>
          <small class="ux-caption">决策期限 {{ dateTime(d.dueAt) }}</small>
        </button>
        <button v-if="digest.decisionCount > digest.decisions.length" class="team-link" @click="emit('decision','')">查看全部待处理决策</button>
        <p v-if="!digest.decisionCount">暂无待处理决策。</p>
        <button v-for="o in digest.objectives.items.slice(0,5)" :key="o.id" class="row" @click="emit('project',o.projectId)">
          <span>{{ o.projectName }} · {{ o.name }}</span>
          <small class="ux-caption warn">{{ states[o.state] }} · {{ remaining(o) }}</small>
        </button>
        <button v-for="o in digest.objectives.unreported" :key="o.id" class="row" @click="emit('project',o.projectId)">
          <span>{{ o.projectName }} · {{ o.name }}</span>
          <small class="ux-caption">{{ Date.parse(o.dueAt) <= Date.parse(digest.asOf) ? '已到期，待补报' : '待填报' }} · {{ o.reporter ? names.person(o.reporter) : '项目管理者' }} · {{ dateTime(o.dueAt) }} 截止</small>
        </button>
        <button type="button" class="team-link" @click="emit('project','')">查看项目目标</button>
        <ImpactPanel v-if="canLead(directory)" :tenant="tenant" :actor="actor"
          :scope-key="JSON.stringify([directory.tenant.role, directory.managedUnits, directory.managedProjects])"/>
        <h3 class="ux-section-title"><CalendarClock :size="16"/>会议准备</h3>
        <button v-if="calendar" class="row" @click="follow(calendar.action)">
          <span>{{ calendar.action.label }} · {{ calendar.action.title }}</span>
          <small class="ux-caption">{{ calendar.action.detail }}</small>
        </button>
        <button v-for="m in drafts.slice(0,3)" :key="m.meetingId" class="row" @click="emit('meeting',m.meetingId)">待确认纪要 · {{ m.title }}</button>
        <button v-for="m in mail.slice(0,3)" :key="'mail-'+m.meetingId" class="row" @click="emit('meeting',m.meetingId)">{{ mailLabel[m.state] }} · {{m.title}}</button>
        <button class="team-link" @click="emit('meetings')">进入会议</button>
      </div>
    </div>
    <el-drawer v-model="reviewOpen" title="回顾任务变化" size="min(500px, 100vw)" append-to-body>
      <div v-if="review" class="ux-surface review">
        <p v-if="review.lastReview">自 {{ dateTime(review.lastReview) }} 至本次打开，其他人或系统对可见任务的最新操作。每项任务只列一次。</p>
        <p v-else>从本次打开开始，跟踪其他人更新的任务和已就绪的依赖。仅影响你的回顾列表，通知和任务状态保持不变。</p>
        <p v-if="reviewIssue" role="alert" class="team-alert">{{ reviewIssue }} <button class="team-link" @click="reviewOpen = false; retry++">关闭并刷新</button></p>
        <p v-else-if="!changes" role="status">正在读取变化…</p>
        <template v-else>
          <p v-if="review.lastReview && !changes.total">暂时没有新变化。</p>
          <button v-for="c in changes.items" :key="c.id" class="row" @click="reviewOpen = false; emit('open', c.id)">
            <span>{{ extra[c.action] || actionLabels[c.action] }} · {{ c.title }}</span>
            <small class="ux-caption">{{ c.actor === '@teamops' ? '系统' : names.person(c.actor) }} · {{ dateTime(c.at) }}</small>
          </button>
          <TeamPager :page="page" :size="20" :total="changes.total" @change="loadChanges"/>
          <p v-if="remainingChanges" role="status">还有 {{ remainingChanges }} 项变化，请继续查看后再标记已回顾。</p>
          <button v-else class="team-btn primary" :disabled="marking" @click="mark">{{ review.lastReview ? '已回顾全部 ' + changes.total + ' 项，继续跟踪' : '开始跟踪' }}</button>
        </template>
      </div>
    </el-drawer>
  </section>
  <p v-else-if="error" class="team-alert" role="alert">简报暂时不可用。{{ error }} <button class="team-link" @click="retry++">重试</button> <button class="team-link" @click="emit('decisions')">决策记录</button></p>
</template>

<style scoped>
.today { padding: 12px 18px; container-type:inline-size; }
.queues, .daily-actions { display:flex; gap:8px; flex-wrap:wrap; align-items:center; }
.queues { margin-top:8px; }
.queues button { display:flex; gap:8px; align-items:center; padding:8px 12px; background:var(--surface-subtle);
  border:1px solid #eaf0f7; border-radius:9px; color:#354f70; }
.queues button b { color:#215fc8; font-size:var(--font-section); font-variant-numeric:tabular-nums; }
.queues .warn b { color:#b34d1d; }
.queues button svg { color:#637c9b; margin-left:auto; }
.queues button[aria-pressed=true] { color:#184d9e; background:#edf4ff; border-color:#87b4fd; }
.queues button:hover { background:#f0f6ff; border-color:#bfdaff; }
.daily-actions { gap:18px; }
@media(min-width:1120px) {
  .leadView:not(.expanded) { padding:16px 18px; }
  .leadView:not(.expanded) .headline { gap:2px 16px; }
  .leadView:not(.expanded) .headline h2 { flex:1 0 48%; }
  .leadView:not(.expanded) .headline .priority { margin-left:auto; }
  .leadView:not(.expanded) .queues { display:grid; grid-template-columns:minmax(0,1fr); margin-block:12px; }
  .leadView:not(.expanded) .queues button { gap:12px; min-height:50px; }
  .leadView:not(.expanded) .queues button span { margin-right:auto; }
  .leadView:not(.expanded) .queues button svg { margin-left:0; }
  .leadView:not(.expanded) .daily-actions { border-top:1px solid var(--line); padding-top:10px; margin-top:10px; }
  .today:not(.leadView,.expanded) .queues { display:inline-flex; }
  .today:not(.leadView,.expanded) .daily-actions { float:right; margin-top:10px; }
}
@container(max-width:480px) {
  .queues { gap:6px; }
  .queues button { gap:4px; padding:6px 7px; }
  .queues button svg { display:none; }
}
.today .headline .priority,.today .facts .priority { color:#164f9c; font-weight:600; }
.today .headline .priority { background:#eef5ff; border-radius:8px; padding:4px 10px; }
.today :is(button,.headline,.facts,.briefing,.priorities) { min-width:0; max-width:100%; overflow-wrap:anywhere; }
.headline, h2, h3, .facts, .quiet { display: flex; align-items: center; gap: 8px; }
h2, h3 { margin: 0; }
h2 svg { color: #c47717; }
.headline { gap: 16px; flex-wrap: wrap; }
.headline h2 { margin-right: auto; }
.today button, .review button { min-height: 36px; line-height: 1.5; overflow-wrap: anywhere; }
.quiet { flex: 1; min-width: 0; color: var(--text-muted); }
.priorities { display: flex; gap: 8px; margin: 4px 0 6px; }
.priorities button, .facts button, .row { border: none; padding: 0; background: none; color: var(--text-body); text-align: left; }
.priorities button {
  display: grid; grid-template-columns: minmax(0, 1fr) auto; align-items: center; gap: 2px 8px;
  border-radius: 8px; padding: 8px 12px; flex: 1; min-width: 0; background: var(--surface-subtle);
}
.priorities .lead { flex-grow: 1.2; background: #eef5ff; }
.priorities .action { min-width: 0; display: flex; align-items: baseline; gap: 8px; }
.priorities .action b { font-weight: 600; flex: none; }
.priorities .action span, .priorities small { display:-webkit-box; overflow:hidden; -webkit-box-orient:vertical; -webkit-line-clamp:2; }
.priorities .action span { min-width:0; }
.priorities svg { grid-column: 2; grid-row: 1 / 3; color: #63758e; }
.priorities .lead :is(svg, b), .priorities button:hover, .facts button:hover, .row:hover { color: #215fc8; }
.priorities button:hover { background: #e6f0ff; }
.today button:focus-visible, .review button:focus-visible { outline: 2px solid #215fc8; outline-offset: 2px; }
.facts { gap: 0 22px; flex-wrap: wrap; }
.facts button { color: #54657a; }
.facts button.warn, .warn { color: #ad481b; }
.briefing { margin-top: 8px; padding: 16px 0 6px; border-top: 1px solid var(--line); display: grid; gap: 24px; grid-template-columns: repeat(2,minmax(0,1fr)); }
.briefing h3:not(:first-child) { margin-top: 16px; }
.briefing p, .review p { line-height: 1.5; margin: 8px 0; }
.queue-switch { display:flex; flex-wrap:wrap; gap:6px; }
.queue-switch button { border:0; background:none; border-radius:8px; padding:6px 10px; color:var(--text-muted); }
.queue-switch button[aria-pressed="true"] { background:#eef5ff; color:#215fc8; font-weight:600; }
.briefing > div, .follow-items { min-width:0; }
.follow-items :deep(.team-pagination), .review :deep(.team-pagination) { flex-wrap:wrap; padding:10px 0; }
.row { display: grid; width: 100%; padding-block: 9px; border-bottom: 1px solid var(--line); gap: 3px; }
.row > * { min-width: 0; }
.review .primary { margin-top: 16px; }
@container(max-width: 790px) {
  .headline { flex-wrap: wrap; gap: 4px 12px; }
  .quiet { flex-basis: 100%; order: 2; }
  .priorities { flex-direction: column; gap: 0; }
  .priorities button { flex: auto; }
  .priorities button:not(.lead) { padding: 6px 12px; background: transparent; }
  .priorities button:not(.lead) small { -webkit-line-clamp:1; }
  .briefing { grid-template-columns: minmax(0, 1fr); }
  .facts { gap: 0 12px; }
}
@container(max-width:440px) {
  .today .headline h2 { flex:1 0 52%; }
  .headline .priority { margin-left:auto; }
  .today .headline { gap:0 12px; }
  .headline .team-link:last-child { margin-left:auto; }
}
</style>
