<script setup lang="ts">
import { computed, ref, shallowRef, watch } from 'vue'
import { ArrowUpRight, CalendarClock, ChevronDown, CircleCheck, History, SunMedium } from 'lucide-vue-next'
import { get, write } from './api'
import { dateTime, namesOf, statusLabels } from './labels'
import { canLead } from './teamShortcuts'
import { decisionLabel } from './decisions'
import { actionLabels, message } from './formSupport'
import { objectiveSummary, remaining, states } from './objectives'
import type { Directory } from './types'
import { explain, meetingAction, todayActions, type Agenda, type Changes, type Digest, type TodayAction } from './todayFocus'
import TeamPager from './TeamPager.vue'

const props = defineProps<{ directory: Directory; actor: string; revision: number }>()
const emit = defineEmits<{ open: [id: string]; decision: [id: string]; project: [id: string]; drill: [filter: string]
  decisions: []; meetings: []; meeting: [id: string]; brief: [id: string] }>()
const tenant = props.directory.tenant.id
const digest = shallowRef<Digest>()
const agenda = shallowRef<Agenda>()
const expanded = ref(false)
const error = ref('')
const agendaIssue = ref('')
const retry = ref(0)
const names = computed(() => namesOf(props.directory))
const drafts = computed(() => agenda.value?.imports.filter(m => m.status === 'DRAFT') || [])
const calendar = computed(() => digest.value && agenda.value
  ? meetingAction(agenda.value.upcoming, props.directory.managedProjects, Date.parse(digest.value.asOf)) : undefined)
const focus = computed(() => digest.value ? todayActions(digest.value, calendar.value, drafts.value[0],
  id => id === props.actor ? '我负责' : names.value.person(id), !canLead(props.directory)) : [])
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
    if (reviewOpen.value && review.value?.revision !== data.revision) void loadChanges(page.value)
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
  try {
    const rows = await get<Changes>(tenant, '/today/changes', { since: snapshot.since, until: snapshot.revision, page: p })
    if (request !== seq) return
    if (p > 1 && !rows.items.length) return void loadChanges(1)
    page.value = p
    changes.value = rows
    reviewIssue.value = ''
  } catch (e) {
    if (seq === request) reviewIssue.value = message(e)
  }
}
async function mark() {
  if (!review.value || marking.value) return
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
  <section v-if="digest" class="today team-box ux-surface" aria-label="今日重点">
    <div class="headline">
      <h2 class="ux-section-title"><SunMedium :size="18"/>今日重点</h2>
      <template v-if="!focus.length">
        <span v-if="!agenda && !agendaIssue" class="quiet" role="status">正在读取日程…</span>
        <span v-else-if="expanded" class="quiet"><CircleCheck :size="16"/>当前没有优先事项</span>
      </template>
      <button v-if="digest.decisionCount" class="team-link" @click="emit('decision','')">待处理决策 {{ digest.decisionCount }}</button>
      <button v-else class="team-link" @click="emit('decisions')">决策记录</button>
      <button v-if="expanded || (digest.lastReview && digest.changes.total)" class="team-link" @click="startReview"><History :size="15"/>{{ digest.lastReview ? '新变化 ' + digest.changes.total : '跟踪变化' }}</button>
      <button class="team-link" :aria-expanded="expanded" @click="expanded = !expanded">{{ expanded ? '收起' : '查看简报' }}<ChevronDown :size="15"/></button>
    </div>
    <div v-if="focus.length" class="priorities">
      <button v-for="(item, index) in (expanded ? focus.slice(0, 1) : focus)" :key="item.target + ':' + item.id"
        type="button" :class="{ lead: index === 0 }" :title="[item.label, item.title, item.detail].join(' · ')" @click="follow(item)">
        <span class="action"><b>{{ item.label }}</b><span>{{ item.title }}</span></span>
        <small v-if="item.detail" class="ux-caption">{{ item.detail }}</small>
        <ArrowUpRight :size="16" aria-hidden="true"/>
      </button>
    </div>
    <div class="facts" v-if="agendaIssue || (!expanded && (digest.signalCount || digest.signalsTruncated)) || digest.queue.risks || drafts.length || (expanded && (digest.queue.assigned || digest.objectives.activeCount))">
      <button v-if="agendaIssue" type="button" class="warn" @click="retry++">日程未同步，重试</button>
      <button v-if="!expanded && (digest.signalCount || digest.signalsTruncated)" class="warn" @click="expanded = true">需协调 {{ digest.signalCount }}{{ digest.signalsTruncated ? '（部分）' : '' }}</button>
      <button v-if="expanded && digest.queue.assigned" @click="emit('drill','DELEGATED')">我交办的未结任务 {{ digest.queue.assigned }}</button>
      <button v-if="digest.queue.risks" class="warn" @click="emit('drill','DELEGATED_RISK')">交办有风险 {{ digest.queue.risks }}</button>
      <span v-if="expanded && digest.objectives.activeCount">
        {{ objectiveSummary(digest.objectives.activeCount, digest.objectives.metCount, digest.objectives.unreportedCount) }}
        <template v-if="digest.objectives.behindCount || digest.objectives.overdueCount"> · 滞后或逾期 {{ digest.objectives.behindCount + digest.objectives.overdueCount }}</template>
      </span>
      <button v-if="drafts.length" @click="emit('meetings')">待确认纪要 {{ drafts.length }}</button>
    </div>
    <div v-if="expanded" class="briefing">
      <div>
        <template v-if="digest.signalCount || digest.signalsTruncated">
          <p v-if="digest.signalsTruncated" class="ux-caption">本次仅核对最早到期的 2,000 项，完整清单请看下方的团队任务。</p>
          <h3 class="ux-section-title">需协调 · {{ digest.signalCount }}</h3>
          <p class="ux-caption">逾期及未来 14 天到期的工作，优先展示 10 条。忙闲和工作量仅用于协调。</p>
          <button v-for="s in digest.signals" :key="s.id" class="row" @click="emit('open',s.id)">
            <span>{{ s.title }} · {{ names.person(s.owner) }}</span><small>{{ s.reason }}</small>
          </button>
        </template>
        <h3 class="ux-section-title">优先跟进</h3>
        <p class="ux-caption">先看协调与审批，再看执行和交办风险。组内按优先级、期限排列，最多 10 项。</p>
        <button v-for="t in digest.queue.items" :key="t.id" class="row" @click="emit('open', t.id)">
          <span>{{ explain(t) }} · {{ t.title }}</span>
          <small class="ux-caption">{{ t.priority }} · {{ t.owner === actor ? '我' : names.person(t.owner) }} · {{ statusLabels[t.status] }} · {{ dateTime(t.dueAt) }}</small>
        </button>
        <p v-if="!digest.queue.items.length">暂无需优先跟进的任务。</p>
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
        <h3 class="ux-section-title"><CalendarClock :size="16"/>会议准备</h3>
        <button v-if="calendar" class="row" @click="follow(calendar.action)">
          <span>{{ calendar.action.label }} · {{ calendar.action.title }}</span>
          <small class="ux-caption">{{ calendar.action.detail }}</small>
        </button>
        <button v-for="m in drafts.slice(0,3)" :key="m.meetingId" class="row" @click="emit('meeting',m.meetingId)">待确认纪要 · {{ m.title }}</button>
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
          <button class="team-btn primary" :disabled="marking" @click="mark">{{ review.lastReview ? '已回顾全部 ' + changes.total + ' 项，继续跟踪' : '开始跟踪' }}</button>
        </template>
      </div>
    </el-drawer>
  </section>
  <p v-else-if="error" class="team-alert" role="alert">简报暂时不可用。{{ error }} <button class="team-link" @click="retry++">重试</button> <button class="team-link" @click="emit('decisions')">决策记录</button></p>
</template>

<style scoped>
.today { padding: 10px 16px; }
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
.priorities .action span, .priorities small { white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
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
.row { display: grid; width: 100%; padding-block: 9px; border-bottom: 1px solid var(--line); gap: 3px; }
.row > * { min-width: 0; }
.review .primary { margin-top: 16px; }
@media(max-width: 790px) {
  .headline { flex-wrap: wrap; gap: 4px 12px; }
  .quiet { flex-basis: 100%; order: 2; }
  .priorities { flex-direction: column; gap: 0; }
  .priorities button { flex: auto; }
  .priorities button:not(.lead) { padding: 6px 12px; background: transparent; }
  .priorities button:not(.lead) small { display: none; }
  .briefing { grid-template-columns: minmax(0, 1fr); }
  .today { padding-inline: 12px; }
  .facts { gap: 0 12px; }
}
</style>
