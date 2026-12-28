<script setup lang="ts">
import { computed, ref, shallowRef, watch, onBeforeUnmount } from 'vue'
import { Target, ArrowRight, Plus, Trash2 } from 'lucide-vue-next'
import { ElMessage, ElMessageBox } from 'element-plus'
import { get, post, write } from './api'
import type { Directory } from './types'
import type { Objective } from './objectives'
import { dateTime, namesOf, statusLabels } from './labels'
import { defaultScope, message, toInstant, toLocal, unitPath } from './formSupport'
import ScopeFields from './ScopeFields.vue'
import { useAutomaticWeTask } from './useWeTaskWorkspace'
import './forms.css'

type Step = { title: string; criteria: string; after: number[]; dueAt: string; owner: string; reason: string }
type Preview = { steps: Step[]; engine: string; alerts: string[]; reviewers: string[]; suggestedReviewer: string
  people: { username: string; displayName: string; load: number }[]
  methods: { id: string; title: string; pitfalls: string; steps: string; checks: string }[] }
type Track = { id: string; goal: string; projectId: string; objectiveId?: string; method?: string; accepted: number
  late: number; returned: number; dueAt: string
  tasks: { id: string; title: string; dueAt: string; owner: string; progress: number; verified?: number; status: string }[] }
const props = defineProps<{ directory: Directory; actor: string; revision: number; objective?: Objective }>()
const emit = defineEmits<{ changed: [] }>()
const tenant = props.directory.tenant.id
const names = computed(() => namesOf(props.directory))
const opened = ref(false)
const tracking = ref(false)
const page = ref(1)
const records = shallowRef<{items: Track[]; more: boolean}>()
const model = ref(false)
const consent = ref(false)
const busy = ref(false)
const planning = ref(false)
const issue = ref('')
const scope = ref(defaultScope(props.directory, props.actor))
const project = computed(() => props.directory.projects.find(p => p.id === scope.value.projectId))
const title = ref('')
const deadline = ref('')
const preview = ref<Preview>()
const automatic = useAutomaticWeTask(tenant, () => preview.value && scope.value.projectId)
const method = ref('')
const reviewer = ref('')
const original = ref<Step[]>([])
const chosen = computed(() => preview.value?.methods.find(m => m.id === method.value))
const options = computed(() => preview.value?.people.map(p => ({ value: p.username,
  label: p.displayName + ' · ' + p.username + ' · 在办 ' + p.load })) ?? [])
let session = 0
onBeforeUnmount(() => session++)
function start() {
  const turn = ++session
  issue.value = ''
  busy.value = planning.value = false
  opened.value = true
  tracking.value = false
  preview.value = records.value = undefined
  model.value = consent.value = false
  page.value = 1
  method.value = ''
  scope.value = defaultScope(props.directory, props.actor, '', props.objective?.projectId || '')
  const goal = props.objective
  title.value = goal ? goal.name + '（目标 ' + goal.target + goal.unit + '）' : ''
  const next = new Date()
  next.setDate(next.getDate() + 7)
  next.setHours(18, 0, 0, 0)
  deadline.value = toLocal(goal?.dueAt || next.toISOString())
  void get<{ model: boolean }>(tenant, '/execution/config').then(v => {
    if (session === turn) model.value = v.model
  }).catch(() => { /* Local planning remains available. */ })
}
watch(project, (p, old) => {
  if (!opened.value || props.objective || preview.value) return
  if (!title.value || title.value === old?.goal) title.value = p?.goal.slice(0, 500) ?? ''
  if (p?.dueAt && Date.parse(p.dueAt) < Date.parse(toInstant(deadline.value) || '')) deadline.value = toLocal(p.dueAt)
})
watch([tracking, page, () => props.revision, opened], async (_, __, invalidate) => {
  if (!tracking.value || !opened.value) return
  let live = true
  invalidate(() => { live = false })
  try {
    const data = await get<{items: Track[]; more: boolean}>(tenant, '/execution/tracking', { page: page.value, objectiveId: props.objective?.id || '' })
    if (live) { records.value = data; issue.value = '' }
  } catch (e) {
    if (live) { records.value = undefined; issue.value = message(e) }
  }
})
const goal = computed(() => ({
  unitId: scope.value.unitId, projectId: scope.value.projectId, projectVersion: project.value?.version || 0,
  objectiveId: props.objective?.id ?? '', objectiveVersion: props.objective?.version ?? 0,
  goal: title.value.trim(), dueAt: toInstant(deadline.value), methodId: method.value,
}))
let reviewed = ''
let initialSteps = ''
const edited = computed(() => !!preview.value && (initialSteps !== JSON.stringify(preview.value.steps) || reviewer.value !== preview.value.suggestedReviewer))
async function discard() {
  if (!edited.value) return true
  return !!await ElMessageBox.confirm('当前分工有手动修改，继续后将丢弃这些修改。', '放弃修改？', {
    confirmButtonText: '放弃修改', cancelButtonText: '继续核对',
  }).catch(() => false)
}
async function back() {
  if (!await discard()) return
  preview.value = undefined
  issue.value = method.value = ''
}
async function close(done: () => void) {
  if ((!busy.value || planning.value) && await discard()) done()
}
async function plan(methodId = '') {
  if (busy.value || !await discard()) return
  issue.value = ''
  busy.value = true
  const turn = session
  planning.value = true
  try {
    const data = { ...goal.value, methodId }
    if (!data.dueAt || !data.goal) throw new Error('请填写目标和截止时间')
    const proposed = await post<Preview>(tenant, '/execution/propose', { goal: data, useModel: consent.value })
    if (turn !== session) return
    reviewer.value = proposed.suggestedReviewer
    method.value = methodId
    reviewed = JSON.stringify(data)
    original.value = proposed.steps.map(s => ({ ...s }))
    const local = proposed.steps.map(s => ({ ...s, dueAt: toLocal(s.dueAt) }))
    initialSteps = JSON.stringify(local)
    preview.value = { ...proposed, steps: local }
  } catch (e) { if (turn === session) issue.value = message(e) }
  finally { if (turn === session) busy.value = planning.value = false }
}
function remove(index: number) {
  const rows = preview.value!.steps
  rows.splice(index, 1)
  original.value.splice(index, 1)
  rows.forEach(row => { row.after = row.after.filter(n => n !== index + 1).map(n => n > index + 1 ? n - 1 : n) })
}
async function dispatch() {
  if (!preview.value || busy.value) return
  issue.value = ''
  busy.value = true
  try {
    if (reviewed !== JSON.stringify(goal.value)) throw new Error('目标或范围有变化，请返回并重新生成')
    const steps = preview.value.steps.map(s => ({ ...s, reason: '', dueAt: toInstant(s.dueAt) }))
    if (steps.some(s => !s.owner || !s.dueAt || !s.title.trim() || !s.criteria.trim())) throw new Error('请补齐每项分工的名称、负责人、验收标准与日期')
    if (steps.some(s => s.owner === reviewer.value)) throw new Error('请将验收人改为未参与执行的管理者')
    await write(tenant, '/execution/dispatch', { goal: goal.value, steps, reviewer: reviewer.value, confirmed: true })
    ElMessage.success(steps.length + ' 项工作已送达个人待办')
    preview.value = undefined
    title.value = method.value = ''
    page.value = 1
    tracking.value = true
    emit('changed')
  } catch (e) { issue.value = message(e) }
  finally { busy.value = false }
}
defineExpose({ start })
const link = (id: string, capture = false) => '#/team?tenant=' + encodeURIComponent(tenant) + (capture ? '&capture=' : '&task=') + encodeURIComponent(id)
</script>

<template>
  <button type="button" :class="objective ? 'tf-link' : 'team-btn'" @click="start">
    <Target :size="16"/>{{ objective ? '分工与跟踪' : '定目标' }}
  </button>
  <el-dialog v-if="opened" :model-value="true" append-to-body width="min(690px, 95vw)" class="execution-dialog"
    title="目标与执行" :close-on-click-modal="false" :show-close="!busy || planning" :close-on-press-escape="!busy || planning"
    :before-close="close" @close="opened = false; session++">
    <div class="tf-form tf-stack">
      <div class="tf-row" v-if="!preview">
        <button class="tf-link" :aria-pressed="!tracking" :disabled="busy" @click="tracking = false; issue = ''">安排工作</button>
        <button class="tf-link" :aria-pressed="tracking" :disabled="busy" @click="tracking = true; issue = ''">执行跟踪</button>
      </div>
      <template v-if="tracking">
        <p v-if="!records && !issue" role="status">正在核对进展…</p>
        <p v-if="records && !records.items.length" class="tf-hint">还没有执行计划。填写目标即可生成建议。</p>
        <article v-for="r in records?.items" :key="r.id" class="tf-card tf-stack">
          <div>
            <h3>{{ r.goal }}</h3>
            <p class="tf-meta">{{ r.projectId ? names.project(r.projectId) + ' · ' : '' }}{{ dateTime(r.dueAt) }} 截止</p>
            <p v-if="r.method" class="tf-meta">复用方法 · {{ r.method }}</p>
          </div>
          <div>
            <p>已验收 {{ r.accepted }} / {{ r.tasks.length }} 项 · 退回 {{ r.returned }} 次 · 逾期验收 {{ r.late }} 项</p>
            <progress :value="r.accepted" :max="r.tasks.length" aria-label="任务验收进展"/>
          </div>
          <a v-for="(t, i) in r.tasks" :key="t.id" class="work" :href="link(t.id)">
            <strong>{{ i + 1 }}. {{ t.title }}</strong>
            <span>{{ names.person(t.owner) }} · {{ statusLabels[t.status] }} · {{ dateTime(t.dueAt) }} 截止</span>
            <small v-if="!['ACCEPTED','CANCELLED'].includes(t.status)">自报 {{ t.progress }}% {{ t.verified != null ? ' · 核验 ' + t.verified + '%' : '' }}</small>
          </a>
          <a v-if="r.projectId && r.accepted === r.tasks.length" class="tf-link" :href="link(r.tasks[r.tasks.length - 1]!.id, true)">复盘并保存为项目方法 <ArrowRight :size="15"/></a>
        </article>
        <div class="tf-buttons" v-if="page > 1 || records?.more">
          <button class="tf-btn" :disabled="page === 1" @click="page--">上一页</button>
          <button class="tf-btn" :disabled="!records?.more" @click="page++">下一页</button>
        </div>
      </template>
      <form v-else-if="!preview" @submit.prevent="plan()">
        <fieldset :disabled="busy" class="tf-stack">
          <label class="tf-field"><span>希望达成什么结果？</span>
            <textarea rows="3" v-model="title" maxlength="500" required placeholder="写一个目标，或用 → 连接前后步骤，分号分隔并行任务"/>
          </label>
          <ScopeFields v-model:unit-id="scope.unitId" v-model:project-id="scope.projectId" :directory="directory" :fixed="!!objective" :disabled="busy"/>
          <label class="tf-field"><span>目标截止时间</span><input type="datetime-local" v-model="deadline" required /></label>
          <label v-if="model" class="tf-check"><input type="checkbox" v-model="consent"/>允许已配置的模型根据去标识的目标和选用的方法建议分工</label>
          <div class="tf-row tf-between">
            <span class="tf-meta">{{ consent ? '模型拟定步骤，本地匹配成员' : '使用本地规则、技能与工作量' }} · 核对后再派发</span>
            <button class="tf-btn primary" :disabled="busy">{{ busy ? '正在规划…' : '生成分工' }}<ArrowRight :size="14"/></button>
          </div>
        </fieldset>
      </form>
      <template v-else>
        <div>
          <h3>{{ title }}</h3>
          <span class="tf-meta">{{ project?.name || unitPath(directory, scope.unitId) }} · {{ preview.engine }}{{ preview.reviewers.length === 1 ? ' · 由我验收' : '' }}</span>
        </div>
        <label class="tf-field" v-if="preview.reviewers.length > 1">
          <span>谁来验收这组工作？</span>
          <select v-model="reviewer" :disabled="busy">
            <option v-for="id in preview.reviewers" :key="id" :value="id">{{ id === actor ? '我本人' : names.person(id) + ' · ' + id }}</option>
          </select>
          <small>交付后进入验收人的个人待办，你仍可跟踪目标和处理风险。</small>
        </label>
        <details v-if="preview.methods.length">
          <summary>参考项目方法 {{ preview.methods.length }}</summary>
          <div class="tf-stack">
            <div v-for="m in preview.methods" :key="m.id">
              <strong>{{ m.title }}</strong><p class="tf-pre">{{ m.steps }}</p>
              <p class="tf-meta">{{ m.checks }} {{ m.pitfalls }}</p>
              <button class="tf-link" :disabled="busy || method === m.id" @click="plan(m.id)">{{ method === m.id ? '已选用' : '按此方法重新生成' }}</button>
            </div>
          </div>
        </details>
        <p v-if="chosen?.pitfalls" class="tf-hint">{{ chosen.pitfalls }}</p>
        <p v-if="automatic" class="tf-hint">确认派发后，每项任务都会在 WeTask 自动建单。</p>
        <p v-for="alert in preview.alerts" :key="alert" class="tf-alert">{{ alert }}</p>
        <fieldset :disabled="busy" class="tf-stack">
          <div v-for="(s,i) in preview.steps" :key="i" class="tf-card tf-stack">
            <div class="tf-row">
              <b>{{ i + 1 }}</b><input v-model="s.title" class="tf-input task-title" maxlength="240" :aria-label="'任务名称 ' + (i+1)" />
              <button class="tf-link" :disabled="preview.steps.length === 1" :aria-label="'移除第' + (i+1) + '项'" @click="remove(i)"><Trash2 :size="16"/></button>
            </div>
            <div class="tf-grid">
              <div class="tf-field"><span>负责人</span>
                <el-select-v2 v-model="s.owner" filterable :aria-label="'负责人 ' + (i+1)" :disabled="busy" :options="options" placeholder="选择成员"/>
                <small v-if="original[i]?.owner === s.owner && original[i]?.title === s.title && s.dueAt === toLocal(original[i]?.dueAt)">{{ s.reason }}</small>
              </div>
              <label class="tf-field"><span>截止时间</span><input v-model="s.dueAt" type="datetime-local" :max="deadline"/></label>
            </div>
            <label class="tf-field"><span>验收标准</span><textarea v-model="s.criteria" rows="2" maxlength="2000" /></label>
            <div v-if="i" class="tf-row"><span class="tf-meta">需先验收</span>
              <label v-for="n in i" :key="n" class="tf-check"><input type="checkbox" :value="n" v-model="s.after"/>第 {{ n }} 项</label>
            </div>
          </div>
          <button v-if="preview.steps.length < 8" class="tf-link" @click="preview.steps.push({title:'',criteria:'',owner:'',reason:'',dueAt:deadline,after:[]})"><Plus :size="14"/>补充一项</button>
          <div class="tf-buttons">
            <button class="tf-btn" @click="back">返回目标</button>
            <button class="tf-btn primary" :disabled="busy" @click="dispatch">确认派发 {{ preview.steps.length }} 项</button>
          </div>
        </fieldset>
      </template>
      <p v-if="planning && consent" class="tf-hint" role="status">模型正在拟定分工。可以关闭窗口，未确认的建议不会派发。本次调用可能仍计入用量。</p>
      <p class="tf-error" role="alert" v-if="issue">{{ issue }}</p>
    </div>
  </el-dialog>
</template>

<style scoped>
fieldset { border: 0; padding: 0; margin: 0; min-width: 0 }
.task-title { flex: 1 }
[aria-pressed="true"] { font-weight: 650; border-bottom: 2px solid #215fc8; border-radius: 0 }
[aria-pressed="false"] { color: #61758c }
.work { display: grid; color: #215fc8; border-top: 1px solid #eef1f7; padding-top: 9px; text-decoration: none }
.work strong { color: inherit }
.work span, .work small { color: #5e7188; font-size: 13px }
progress { display:block; width:100%; height: 7px; margin-top: 6px; accent-color: #2462cc }
</style>
