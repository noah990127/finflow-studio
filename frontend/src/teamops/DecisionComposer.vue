<script setup lang="ts">
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { Plus, Sparkles, X } from 'lucide-vue-next'
import { get, write } from './api'
import { message, timeZone } from './formSupport'
import { dateTime, namesOf, statusLabels } from './labels'
import type { Directory, Task, TaskDetail, TaskPage } from './types'
import { decisionCommand, decisionPeople, eligibleTask, type DecisionCandidates, type DecisionDetail, type DecisionDraft } from './decisions'
import TeamPager from './TeamPager.vue'

const props = defineProps<{ directory: Directory; actor: string; taskId?: string }>()
const emit = defineEmits<{ close: []; created: [detail: DecisionDetail] }>()
const tenant = props.directory.tenant.id
const names = computed(() => namesOf(props.directory))
const option = () => ({ title: '', impact: '' })
const draft = ref<DecisionDraft>({
  taskId: props.taskId || '', decider: '', dueAt: '', question: '', recommendation: '', options: [option(), option()],
})
const query = ref('')
const page = ref(1)
const size = 20
const results = shallowRef<TaskPage>()
const searching = ref(false)
const task = shallowRef<Task>()
const candidates = shallowRef<DecisionCandidates>()
const people = computed(() => decisionPeople(candidates.value?.deciders ?? [], props.actor))
const busy = ref(false)
const failure = ref('')
const taskIssue = ref('')
const candidateIssue = ref('')
const retry = ref(0)
const listRetry = ref(0)
const switched = ref(false)
const hasOptions = computed(() => !!draft.value.recommendation.trim() || draft.value.options.some(o => o.title.trim() || o.impact.trim()))
let mounted = true
onBeforeUnmount(() => { mounted = false })

type Brief = Pick<DecisionDraft, 'options' | 'recommendation'> & { model: string }
const modelEnabled = ref(false)
const reviewing = ref(false)
const generating = ref(false)
const brief = shallowRef<Brief>()
const briefIssue = ref('')
let generation = 0

// A missing or unavailable optional model must never block a manually written decision.
get<{ enabled: boolean }>(tenant, '/decision-brief-config')
  .then(config => { if (mounted) modelEnabled.value = config.enabled === true })
  .catch(() => { modelEnabled.value = false })

function discardBrief() {
  generation++
  reviewing.value = generating.value = false
  brief.value = undefined
  briefIssue.value = ''
}
watch([task, () => draft.value.question], discardBrief)

function refreshRequired(error: unknown) {
  discardBrief()
  task.value = candidates.value = undefined
  candidateIssue.value = message(error)
  listRetry.value++
}

async function generate() {
  const source = task.value
  const question = draft.value.question.trim()
  if (!source || !question || !modelEnabled.value || !reviewing.value || generating.value || !candidates.value?.canCreate) return
  const marker = ++generation
  generating.value = true
  briefIssue.value = ''
  try {
    const response = await write<Brief>(tenant, '/tasks/' + encodeURIComponent(source.id) + '/decision-brief', {
      confirmed: true, taskVersion: source.version, question,
    })
    if (mounted && marker === generation) brief.value = response
  } catch (e) {
    if (!mounted || marker !== generation) return
    // Both unavailable inference and concurrent task edits can return HTTP 409.
    const status = (e as {status?: number}).status
    let refresh = status === 403 || status === 404
    if (status === 409) {
      try {
        const latest = await get<TaskDetail>(tenant, '/tasks/' + encodeURIComponent(source.id))
        refresh = latest.task.version !== source.version
      } catch { refresh = true }
      if (!mounted || marker !== generation) return
    }
    if (refresh) refreshRequired(e)
    else briefIssue.value = message(e)
  } finally { if (marker === generation) generating.value = false }
}

function applyBrief() {
  if (!brief.value) return
  draft.value.options = brief.value.options.map(({ title, impact }) => ({ title, impact }))
  draft.value.recommendation = brief.value.recommendation
  discardBrief()
}

function search(text: string) {
  if (query.value === text.trim()) return
  query.value = text.trim()
  page.value = 1
}

function changePage(next: number) {
  if (searching.value || !results.value || next < 1 || next > Math.ceil(results.value.total / size)) return
  page.value = next
}

// The select keeps keyboard focus on the input while its footer is teleported.
function pageKey(event: KeyboardEvent) {
  if (!(event.target instanceof HTMLInputElement) || event.target.getAttribute('aria-expanded') !== 'true'
    || !results.value || results.value.total <= size || !['PageDown', 'PageUp'].includes(event.key)) return
  event.stopPropagation()
  event.preventDefault()
  changePage(page.value + (event.key === 'PageDown' ? 1 : -1))
}

watch([query, page, retry, listRetry, () => props.directory], async ([q, current], _, invalidate) => {
  if (props.taskId) return
  let active = true
  invalidate(() => { active = false })
  searching.value = true
  results.value = undefined
  taskIssue.value = ''
  try {
    const data = await get<TaskPage>(tenant, '/tasks', { filter: 'DECISION_ELIGIBLE', q, page: current, size })
    if (!active) return
    if (current > 1 && !data.items.length) {
      page.value = Math.max(1, Math.ceil(data.total / size))
      return
    }
    results.value = data
  } catch (e) {
    if (active) taskIssue.value = message(e)
  } finally { if (active) searching.value = false }
}, { immediate: true })

watch([() => draft.value.taskId, retry, () => props.directory], async ([taskId], [previous], invalidate) => {
  let active = true
  invalidate(() => { active = false })
  const decider = previous === taskId ? draft.value.decider : ''
  if (previous && previous !== taskId) switched.value = !!draft.value.question.trim() || hasOptions.value
  task.value = candidates.value = undefined
  candidateIssue.value = failure.value = draft.value.decider = ''
  if (!taskId) return
  try {
    const [detail, permissions] = await Promise.all([
      get<TaskDetail>(tenant, '/tasks/' + encodeURIComponent(taskId)),
      get<DecisionCandidates>(tenant, '/decisions/candidates', { taskId }),
    ])
    if (!active) return
    task.value = detail.task
    candidates.value = permissions
    if (people.value.some(p => p.value === decider)) draft.value.decider = decider
    else if (!decider && people.value.length === 1) draft.value.decider = people.value[0].value
  } catch (e) {
    if (!active) return
    if ([401, 403, 404].includes((e as {status?: number}).status || 0)) refreshRequired(e)
    else candidateIssue.value = message(e)
  }
}, { immediate: true })

async function create() {
  if (busy.value || !candidates.value || task.value?.id !== draft.value.taskId) return
  busy.value = true
  failure.value = ''
  try {
    const body = decisionCommand(draft.value, candidates.value, props.actor)
    const detail = await write<DecisionDetail>(tenant, '/decisions', body)
    if (mounted) emit('created', detail)
  } catch (e) {
    failure.value = message(e)
    if ([401, 403, 404, 409].includes((e as {status?: number}).status || 0)) refreshRequired(e)
  } finally { busy.value = false }
}
</script>

<template>
  <el-drawer :model-value="true" append-to-body class="tf-drawer" title="发起决策" size="min(650px, 100vw)"
    :show-close="!busy" :close-on-press-escape="!busy" :close-on-click-modal="false" :before-close="() => emit('close')">
    <div class="tf-form ux-surface tf-stack" :inert="busy">
      <div v-if="!taskId" class="tf-field" @keydown.capture="pageKey">
        <span>关联任务</span>
        <el-select v-model="draft.taskId" aria-label="关联任务" filterable remote fit-input-width :remote-method="search"
          :loading="searching" placeholder="搜索你负责或管理的未完成任务">
          <template #label>
            <span>{{ task ? task.title + ' · ' + names.person(task.owner) : candidateIssue ? '请重新选择任务' : '正在核对任务…' }}</span>
          </template>
          <template #empty>
            <span role="status">{{ searching ? '正在查找任务…' : taskIssue ? '任务读取失败' : query ? '未找到任务，请尝试其他关键词' : '暂无可关联的任务' }}</span>
          </template>
          <el-option v-for="row in results?.items" :key="row.id" class="decision-task-option" :value="row.id"
            :label="row.title + ' · ' + names.person(row.owner)" />
          <template #footer v-if="results && results.total > size">
            <div class="task-pages ux-surface" aria-live="polite" title="按 Page Up 或 Page Down 翻页" @mousedown.prevent>
              <TeamPager :total="results.total" :page="page" :size="size" @change="changePage" />
            </div>
          </template>
        </el-select>
      </div>
      <div v-if="taskIssue || candidateIssue" class="tf-error tf-row" role="alert">
        {{ candidateIssue || taskIssue }} <button type="button" class="tf-link" @click="retry++">重新读取</button>
      </div>
      <p v-else-if="!draft.taskId" class="tf-meta">选择任务后，可请有管理权限的同事在多个方案中作出决定。</p>
      <p v-else-if="!task" role="status">正在核对任务和决策权限…</p>
      <template v-if="task">
        <div>
          <h3 v-if="taskId || task.title.length > 18" class="ux-section-title">{{ task.title }}</h3>
          <p class="ux-caption">{{ names.project(task.projectId) }} · {{ names.person(task.owner) }} 负责 · {{ statusLabels[task.status] }}<template
            v-if="task.dueAt"> · 任务截止 {{ dateTime(task.dueAt) }}</template></p>
        </div>
        <p v-if="candidates && !people.length && eligibleTask(task, directory, actor)" class="tf-alert" role="alert">没有其他可选的决策者，请联系管理员检查任务管理权限。</p>
        <p v-else-if="candidates && !candidates.canCreate" class="tf-alert" role="alert">当前任务不允许你发起决策。请核对任务状态、负责人和管理权限。</p>
        <p v-else-if="switched" class="tf-alert">已切换关联任务，请重新核对问题、方案和可见范围。</p>
      </template>
      <template v-if="candidates?.canCreate && people.length">
        <label class="tf-field"><span>决策问题</span>
          <textarea v-model="draft.question" rows="2" maxlength="500" placeholder="需要决定什么？说明背景和主要约束。" />
        </label>
        <div class="tf-grid">
          <div class="tf-field">
            <span>决策者</span>
            <el-select-v2 v-model="draft.decider" :options="people" filterable aria-label="决策者" placeholder="选择决策者"
              no-match-text="未找到成员" no-data-text="没有可选成员" />
          </div>
          <label class="tf-field"><span>决策期限</span>
            <input v-model="draft.dueAt" type="datetime-local" :title="timeZone" />
          </label>
        </div>
        <div class="tf-row tf-between">
          <h3 class="ux-section-title">备选方案</h3>
          <div class="tf-row">
            <button v-if="modelEnabled && !reviewing" type="button" class="tf-link" :disabled="!draft.question.trim()"
              @click="reviewing = true"><Sparkles :size="15" />让 Agent 拟方案</button>
            <button v-if="draft.options.length < 6" type="button" class="tf-link" @click="draft.options.push(option())"><Plus :size="15" />添加方案</button>
          </div>
        </div>
        <div v-if="reviewing && task" class="tf-stack tf-card brief">
          <template v-if="brief">
            <h3 class="ux-section-title">方案草案</h3>
            <span class="ux-caption">模型 · {{ brief.model }}</span>
            <div v-for="(item, i) in brief.options" :key="i">
              <strong>方案 {{ i + 1 }} · {{ item.title }}</strong>
              <p class="tf-pre">{{ item.impact }}</p>
            </div>
            <p class="tf-pre"><strong>建议</strong>　{{ brief.recommendation }}</p>
            <p v-if="hasOptions" class="tf-alert">应用后将替换已填写的方案、影响和建议。请先核对草案。</p>
          </template>
          <template v-else>
            <p>确认后，系统会遮盖可识别的敏感信息，再把以下三项交给管理员配置的模型。请检查是否仍有机密内容。草案不会自动保存或提交。</p>
            <blockquote><strong>决策问题</strong>　{{ draft.question.trim() }}<br /><strong>任务标题</strong>　{{ task.title }}<br /><strong>验收标准</strong>　{{ task.criteria || '未填写' }}</blockquote>
            <p v-if="briefIssue" class="tf-error" role="alert">{{ briefIssue }}</p>
          </template>
          <div class="tf-buttons">
            <button type="button" class="tf-link" @click="discardBrief">{{ brief ? '放弃草案' : '收起' }}</button>
            <button v-if="brief" type="button" class="tf-btn" @click="applyBrief">{{ hasOptions ? '替换方案和建议' : '应用草案' }}</button>
            <button v-else type="button" class="tf-btn" :disabled="generating" @click="generate">{{ generating ? '正在拟方案…' : '确认生成' }}</button>
          </div>
        </div>
        <div class="tf-grid options">
          <section v-for="(row, i) in draft.options" :key="i" class="tf-stack tf-card">
            <div class="tf-row tf-between">
              <strong>方案 {{ i + 1 }}</strong>
              <button v-if="draft.options.length > 2" type="button" class="team-icon" :aria-label="'移除方案 ' + (i+1)"
                title="移除方案" @click="draft.options.splice(i,1)"><X :size="16" /></button>
            </div>
            <input v-model="row.title" class="tf-input" maxlength="120" :aria-label="'方案 ' + (i+1)" placeholder="方案名称" />
            <label class="tf-field"><span>影响</span>
              <textarea v-model="row.impact" :aria-label="'影响 ' + (i+1)" maxlength="1000" rows="3" placeholder="预期收益、成本与风险" />
            </label>
          </section>
        </div>
        <label class="tf-field"><span>建议</span>
          <textarea v-model="draft.recommendation" rows="2" maxlength="1000" placeholder="建议选哪个方案？为什么？" />
        </label>
        <p class="tf-meta">你负责执行和反馈，决策者负责选择方案和复核结果。决策内容对有权限的提请人和任务管理者可见。</p>
      </template>
    </div>
    <template #footer>
      <div class="tf-form ux-surface tf-stack">
        <p v-if="failure" role="alert" class="tf-error">{{ failure }}</p>
        <div class="tf-buttons">
          <button class="tf-btn" :disabled="busy" @click="emit('close')">取消</button>
          <button class="tf-btn primary" :disabled="busy || !candidates?.canCreate || !draft.decider" @click="create">
            {{ busy ? '提交中…' : '提交决策' }}
          </button>
        </div>
      </div>
    </template>
  </el-drawer>
</template>

<style scoped>
.options .tf-stack { gap: 8px; background: var(--surface-subtle); }
.decision-task-option { white-space: normal; overflow-wrap: anywhere; height: auto; min-height: 36px; padding-block: 8px; line-height: 1.5; }
.task-pages :deep(.team-pagination) { padding: 0; flex-wrap: wrap; font-size: var(--font-body); }
.task-pages :deep(.team-btn) { min-width: 36px; min-height: 36px; }
.brief { gap: 10px; }
.brief blockquote { font-size: var(--font-body); }
</style>
