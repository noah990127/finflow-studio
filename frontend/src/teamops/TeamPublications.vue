<script setup lang="ts">
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { ArrowLeft, ChevronRight, Search } from 'lucide-vue-next'
import { ElMessage, ElMessageBox } from 'element-plus'
import { get, post, write } from './api'
import { namesOf, dateTime } from './labels'
import { actions, factId, folders, personLabel, sections, states, summary, type Action, type Counts, type Entry,
  type Fact, type Folder, type Kind, type Page, type Person, type Report, type Result } from './publications'
import type { Directory } from './types'
import PublicationFacts from './PublicationFacts.vue'
import TeamPager from './TeamPager.vue'

const props = defineProps<{ directory: Directory; revision: number; projectId?: string }>()
const tenant = computed(() => props.directory.tenant.id)
const names = computed(() => namesOf(props.directory))
const open = ref(false)
const folder = ref<Folder>('SEARCH')
const counts = shallowRef<Counts>()
const countFailed = ref(false)
const page = ref(1)
const box = shallowRef<Page>()
const current = shallowRef<Entry>()
const report = shallowRef<Report>()
const days = ref(7)
const keyword = ref('')
const project = ref('')
const search = shallowRef<Result>()
const pageByKind = ref<Partial<Record<Kind, number>>>({})
const chosen = shallowRef<Fact[]>([])
const checked = computed(() => new Set(chosen.value.map(factId)))
const shown = computed(() => search.value?.sections.flatMap(s => s.items) ?? [])
const allChecked = computed(() => shown.value.every(f => checked.value.has(factId(f))))
const preview = ref(false)
const reviewers = shallowRef<Person[]>([])
const reviewer = ref('')
const readers = ref<string[]>([])
const people = computed(() => {
  const map = new Map<string, Person>()
  for (const m of props.directory.members) {
    if (m.enabled && m.accountEnabled !== false && m.username !== search.value?.actor) map.set(m.username, m)
  }
  const lead = reviewers.value.find(p => p.username === reviewer.value)
  if (lead) map.set(lead.username, lead)
  return [...map.values()].map(p => ({ value: p.username, label: personLabel(p) }))
})
const query = shallowRef<{ days: number; q: string; projectId: string }>()
const issue = ref('')
const working = ref(false)
const saving = ref(false)
let seq = 0, badge = 0
let closed = false
onBeforeUnmount(() => { closed = true; seq++; badge++ })

async function count() {
  const id = ++badge
  try {
    const result = await get<Counts>(tenant.value, '/publications/counts')
    if (id === badge) { counts.value = result; countFailed.value = false }
  } catch {
    if (id === badge) { counts.value = undefined; countFailed.value = true }
  }
}
function clear() {
  seq++
  box.value = current.value = report.value = search.value = query.value = undefined
  pageByKind.value = {}
  page.value = 1
  chosen.value = []
  preview.value = working.value = false
  reviewers.value = readers.value = []
  issue.value = reviewer.value = ''
}
function launch(data?: { days: number; q: string }) {
  days.value = data?.days ?? 7
  keyword.value = data?.q ?? ''
  project.value = props.directory.projects.some(p => p.id === props.projectId) ? props.projectId! : ''
  open.value = true
  if (countFailed.value) void count()
  choose(data ? 'SEARCH' : counts.value?.pending ? 'REVIEW' : counts.value?.unread ? 'RECEIVED' : 'SEARCH')
}
defineExpose({ launch })
function choose(next: Folder) {
  if (saving.value) return
  clear()
  folder.value = next
  if (next === 'SEARCH') void generate()
  else void list()
}
async function load<T>(request: Promise<T>, apply: (data: T) => void, failure?: () => void) {
  const id = ++seq
  issue.value = ''
  working.value = true
  try {
    const data = await request
    if (id === seq) apply(data)
  } catch (e) {
    if (id === seq) { failure?.(); issue.value = (e as Error).message }
  } finally {
    if (id === seq) working.value = false
  }
}

async function generate(kind?: Kind, next = 1) {
  if (!kind) {
    clear()
    query.value = { days: days.value, q: keyword.value.trim(), projectId: project.value }
  }
  await load(post<Result>(tenant.value, '/publications/search', { ...query.value, kind, page: next }), data => {
    if (!kind || !search.value) search.value = data
    else {
      pageByKind.value[kind] = next
      search.value = {
        ...search.value, sections: search.value.sections.map(s => s.kind === kind ? data.sections[0] : s),
        metrics: kind === 'TASK' ? data.metrics : search.value.metrics,
      }
    }
  }, clear)
}
function toggle(fact: Fact) {
  chosen.value = checked.value.has(factId(fact)) ? chosen.value.filter(f => factId(f) !== factId(fact)) : [...chosen.value, fact]
}
function selectPage() {
  const ids = new Set(shown.value.map(factId))
  const rest = chosen.value.filter(f => !ids.has(factId(f)))
  chosen.value = allChecked.value ? rest : [...rest, ...shown.value].slice(0, 30)
}
async function prepare() {
  preview.value = true
  await load(post<Person[]>(tenant.value, '/publications/reviewers', chosen.value.map(f => f.key)), data => {
    reviewers.value = data
    if (!data.some(u => u.username === reviewer.value)) reviewer.value = data.length === 1 ? data[0].username : ''
  }, () => { preview.value = false; chosen.value = []; search.value = undefined })
}
async function list(next = 1) {
  page.value = next
  current.value = report.value = undefined
  await load(get<Page>(tenant.value, '/publications', { folder: folder.value, page: next }), data => {
    if (next > 1 && !data.items.length) { void list(1); return }
    box.value = data
  }, () => { box.value = undefined })
}
async function inspect(row: Entry) {
  if (row.id !== current.value?.id) report.value = undefined
  current.value = row
  await load(get<Report>(tenant.value, '/publications/' + row.id), result => {
    report.value = result
    if (row.unread) void mark(row.id)
  }, () => { report.value = undefined })
}
async function mark(id: string) {
  const version = seq
  try {
    await write(tenant.value, '/publications/' + id, { action: 'READ', confirmed: true })
    if (!closed) void count()
  } catch (e) {
    if (seq === version) issue.value = (e as Error).message
  }
}
const fallback = computed<Action[]>(() => {
  const status = current.value?.status
  if (status === 'PENDING' && folder.value === 'REVIEW') return ['REJECT']
  if ((folder.value === 'SENT' && status === 'PENDING') ||
      (status === 'PUBLISHED' && folder.value !== 'RECEIVED')) return ['WITHDRAW']
  return []
})
async function save(action?: Action) {
  if (working.value || saving.value) return
  const id = current.value?.id
  const label = action ? actions[action] : '提交审核'
  const audience = action ? report.value?.readers ?? [] : readers.value
  const peopleText = audience.map(u => names.value.person(u) === u ? u : names.value.person(u) + '（' + u + '）').join('、')
  const text = !action ? '请 ' + reviewer.value + ' 审核 ' + chosen.value.length + ' 条引用。审核通过后仅在站内发给 ' + peopleText + '。'
    : action === 'PUBLISH' ? '发布后 ' + peopleText + ' 可在站内查看这份简报。'
    : action === 'REJECT' ? '本次送审将结束，收件人不会收到简报。' : '撤回后收件人不能再通过此简报查看内容，已经阅读的信息无法收回。'
  saving.value = true
  try {
    const ok = await ElMessageBox.confirm(text, label, { confirmButtonText: '确认' + label, cancelButtonText: '取消' }).catch(() => false)
    if (!ok || closed || !open.value) return
    if (action && id) await write(tenant.value, '/publications/' + id, { action, confirmed: true })
    else if (!action) await write(tenant.value, '/publications', {
      keys: chosen.value.map(f => f.key), reviewer: reviewer.value, readers: readers.value, confirmed: true,
    })
    else return
    if (closed) return
    ElMessage.success(action === 'PUBLISH' ? '简报已发布到站内收件箱' : action ? '简报' + label + '成功' : '简报已送审')
    void count()
    saving.value = false
    choose(action ? folder.value : 'SENT')
  } catch (e) {
    issue.value = (e as Error).message
    if ([401, 403].includes((e as { status?: number }).status ?? 0)) {
      report.value = search.value = undefined
      preview.value = false
      chosen.value = []
    }
  } finally { saving.value = false }
}

watch(() => props.revision, () => {
  void count()
  if (!open.value || saving.value || working.value) return
  if (current.value) void inspect({ ...current.value, unread: false })
  else if (folder.value !== 'SEARCH') void list(page.value)
  else if (preview.value) void prepare()
  else if (shown.value.length || chosen.value.length) {
    const keys = [...new Map([...chosen.value, ...shown.value].map(f => [factId(f), f.key])).values()]
    const id = seq
    void post(tenant.value, '/publications/validate', keys).catch(() => {
      if (id === seq) { clear(); issue.value = '无法重新核对来源权限，请重新汇总。' }
    })
  }
}, { immediate: true })
// Source rights may change even without a publication update.
watch(() => props.directory, () => {
  if (open.value && !saving.value && folder.value === 'SEARCH') {
    clear()
    issue.value = '组织范围已更新，请重新汇总。'
  }
})
</script>

<template>
  <button type="button" class="team-link shortcut" @click="launch()">
    综合简报
    <b v-if="counts?.pending || counts?.unread">{{ counts.pending ? counts.pending + ' 待审' : counts.unread + ' 未读' }}</b>
    <b v-if="countFailed" title="收件状态暂不可用，点击重试">!</b>
  </button>
  <el-dialog v-model="open" title="综合简报" append-to-body width="min(850px, 96vw)" top="5vh"
    :close-on-click-modal="false" :close-on-press-escape="!saving" :show-close="!saving" @close="clear">
    <div class="publication ux-surface" :aria-busy="working || saving">
      <nav aria-label="简报">
        <button v-for="(name, key) in folders" :key="key" class="team-link" type="button" :disabled="saving"
          :aria-pressed="key === folder" @click="choose(key)">{{ name }}
          <b v-if="key === 'REVIEW' && counts?.pending">{{ counts.pending }}</b>
          <b v-if="key === 'RECEIVED' && counts?.unread">{{ counts.unread }}</b>
        </button>
      </nav>
      <p v-if="issue" role="alert" class="team-alert">{{ issue }}</p>
      <template v-if="folder === 'SEARCH' && !preview">
        <form @submit.prevent="generate()">
          <select v-model="days" class="team-input" aria-label="统计区间">
            <option :value="1">今天</option><option :value="7">近 7 天</option>
            <option :value="30">近 30 天</option><option :value="0">不限时间</option>
          </select>
          <el-select v-model="project" aria-label="项目范围" placeholder="全部可见项目" clearable filterable>
            <el-option v-for="item in directory.projects" :key="item.id" :value="item.id" :label="item.name" />
          </el-select>
          <input class="team-input" v-model="keyword" maxlength="100" aria-label="简报检索词" placeholder="搜索任务、纪要、决策、目标" />
          <button class="team-btn primary" :disabled="working"><Search :size="14" />汇总</button>
        </form>
        <p v-if="!search && !working" class="team-muted">按简报自己的时间和项目范围检索，仅读取你有权查看的记录。</p>
        <template v-if="search">
          <div class="snapshot">
            <div>{{ query?.projectId ? names.project(query.projectId) : '全部授权范围' }} · {{ search.start ? dateTime(search.start) : '最早记录' }} 至 {{ dateTime(search.asOf) }} 的更新{{ query?.q ? ' · 包含“' + query.q + '”' : '' }}</div>
            <strong>{{ search.sections.map(s => sections[s.kind] + ' ' + s.total).join(' · ') }}</strong>
            <span v-if="search.metrics.tasks">{{ summary(search.metrics) }}</span>
            <details v-if="search.metrics.accepted">
              <summary>按日验收（{{ search.zone }}）</summary>
              <span v-for="(n, date) in search.metrics.acceptedByDay" :key="date">{{ date }} · {{ n }} 项　</span>
            </details>
          </div>
          <p class="team-muted">按最新更新时间统计。仅含正式任务、已确认纪要、有效决策及在用目标。简报范围独立于任务筛选。</p>
          <div class="pick" v-if="shown.length">
            <button type="button" class="team-link" @click="selectPage">{{ allChecked ? '取消本页' : '选本页' }}</button>
            <button type="button" class="team-link" v-if="chosen.length" @click="chosen = []">清空</button>
            <span>{{ chosen.length }} / 30</span>
            <button type="button" class="team-btn primary" :disabled="!chosen.length || working" @click="prepare">核对并送审</button>
          </div>
          <div class="scroll">
            <section v-for="section in search.sections.filter(s => s.total)" :key="section.kind">
              <h3 class="ux-section-title">{{ sections[section.kind] }} · {{ section.total }}</h3>
              <PublicationFacts :directory="directory" :facts="section.items" :checked="checked" @toggle="toggle" />
              <TeamPager :page="pageByKind[section.kind] || 1" :size="5" :total="section.total" @change="generate(section.kind, $event)" />
            </section>
            <p v-if="!shown.length" class="team-empty">没有匹配的记录，可以放宽时间或更换关键词。</p>
          </div>
        </template>
      </template>
      <template v-else-if="preview">
        <button class="team-link" type="button" @click="preview = false" :disabled="working || saving"><ArrowLeft :size="15"/>返回选取</button>
        <p>仅发布以下 {{ chosen.length }} 条摘要，按所选来源重新统计。每位收件人须有全部来源的阅读权。</p>
        <div class="scroll"><PublicationFacts :directory="directory" :facts="chosen" /></div>
        <p class="team-alert" v-if="!reviewers.length && !working">没有其他人能审核全部来源。请按项目分开送审，或去掉范围受限的纪要。</p>
        <template v-else-if="reviewers.length">
          <div class="audience">
            <label>独立审核人<el-select v-model="reviewer" filterable aria-label="审核人" placeholder="选择独立审核人" :disabled="saving">
              <el-option v-for="p in reviewers" :key="p.username" :value="p.username" :label="personLabel(p)" />
            </el-select></label>
            <label>站内收件人<el-select-v2 v-model="readers" multiple filterable :multiple-limit="20" :options="people" :disabled="saving"
              placeholder="选择站内收件人，最多 20 人" aria-label="收件人" /></label>
          </div>
          <button class="team-btn primary send" :disabled="!reviewer || !readers.length || working || saving" @click="save()">提交审核</button>
        </template>
      </template>
      <template v-else-if="current">
        <button class="team-link" type="button" :disabled="saving" @click="list(page)"><ArrowLeft :size="15"/>返回列表</button>
        <template v-if="report">
          <h3 class="ux-section-title">综合简报 · {{ states[report.status] }}</h3>
          <p>{{ names.person(report.author) }} 提交于 {{ dateTime(report.createdAt) }} · 审核人 {{ names.person(report.reviewer) }}</p>
          <p v-if="report.readers.length">收件人 · {{ report.readers.map(names.person).join('、') }}</p>
          <div class="snapshot">
            <strong>选取 {{ report.facts.length }} 条更新 · 统计截至送审时</strong>
            <span v-if="report.metrics.tasks">{{ summary(report.metrics) }}</span>
            <span>来源链接打开最新授权版本</span>
          </div>
          <div class="scroll"><PublicationFacts :directory="directory" :facts="report.facts" /></div>
        </template>
        <footer v-if="!working">
          <button v-if="current.unread && !report && issue" class="team-btn" type="button"
            @click="mark(current.id).then(() => list(page))">标为已读</button>
          <button v-for="action in (report?.actions ?? fallback).filter(a => a !== 'READ')" :key="action"
            type="button" class="team-btn" :disabled="saving" :class="{ primary: action === 'PUBLISH' }" @click="save(action)">{{ actions[action] }}</button>
        </footer>
      </template>
      <div v-else-if="box" class="scroll">
        <button class="entry" v-for="row in box.items" :key="row.id" type="button" @click="inspect(row)">
          <b v-if="row.unread">未读</b>
          <span>综合简报 · {{ dateTime(row.createdAt) }} · {{ row.id.slice(0, 6) }}</span>
          {{ states[row.status] }}<ChevronRight :size="14"/>
        </button>
        <p v-if="!box.items.length" class="team-empty">这里还没有简报</p>
        <TeamPager :page="page" :size="10" :total="box.total" @change="list"/>
      </div>
      <p v-if="working" role="status" class="team-muted">正在核对资料与可见范围…</p>
    </div>
  </el-dialog>
</template>

<style scoped>
.shortcut { color: #526b90; font-weight: 400; min-height: 36px; }
.publication { color: #334760; overflow-wrap: anywhere; line-height: 1.5; }
nav, .pick, footer, .entry { display: flex; align-items: center; flex-wrap: wrap; gap: 10px; }
nav { gap: 4px 18px; border-bottom: 1px solid #e1e8f1; margin-bottom: 14px; }
nav button { color: #627590; padding: 8px 0; border-bottom: 2px solid transparent; }
nav button[aria-pressed="true"] { color: #215fc8; border-color: currentColor; }
b { font-size: var(--font-caption); font-weight: 600; padding: 1px 6px; border-radius: 8px; background: #eff4ff; color: #215fc8; }
form, .audience { display: grid; grid-template-columns: 110px minmax(120px,1fr) minmax(150px,2fr) auto; align-items: center; gap: 8px; }
form > *, .audience > * { min-width: 0; }
.audience { grid-template-columns: 1fr 1.5fr; margin: 14px 0; }
.snapshot { display: grid; gap: 4px; margin: 12px 0; padding: 12px 15px; background: #f2f6fc; border-radius: 8px; }
.snapshot > div, .snapshot > span:last-child { font-size: var(--font-body); }
summary { cursor: pointer; }
.publication .team-link { min-height: 36px; }
.scroll { max-height: 46vh; overflow: auto; overscroll-behavior: contain; padding-right: 6px; }
section { margin-top: 12px; }
.pick span { margin-left: auto; color: #667992; }
footer { justify-content: flex-end; margin: 12px 0; }
.send { display: flex; margin-left: auto; }
.entry { width: 100%; text-align: left; border: 0; background: white; border-bottom: 1px solid #e1e8f1; padding: 15px 4px; color: #37516f; }
.entry:hover { background: #f4f8ff; }
.entry span { flex: 1; min-width: 0; }
@media(max-width: 680px) {
  form { grid-template-columns: 1fr auto; }
  form select { grid-column: 1 / 3; }
  form :deep(.el-select) { grid-column: 1 / 3; }
  .audience { grid-template-columns: minmax(0,1fr); }
  nav { gap: 4px 12px; }
  .pick { gap: 7px; }
}
</style>
