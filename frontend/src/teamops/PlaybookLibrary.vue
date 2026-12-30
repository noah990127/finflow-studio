<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { ArrowLeft, BookOpen, Plus, Search } from 'lucide-vue-next'
import { ElMessage, ElMessageBox } from 'element-plus'
import { get, write } from './api'
import { message } from './formSupport'
import { dateTime, namesOf } from './labels'
import { canDocument, cycleTime, firstPassRate, sourceScope, type MethodEntry, playbookStates, playbookSeed, reuseText, type MethodOutcomes, type Playbook, type PlaybookAction, type PlaybookTask } from './playbooks'
import PlaybookEditor from './PlaybookEditor.vue'
import PromptLibrary from './PromptLibrary.vue'
import type { Directory, Task, TaskPage } from './types'
import './forms.css'

const props = defineProps<{ directory: Directory; actor: string; revision: number; taskId?: string; initialEntry?: MethodEntry }>()
const emit = defineEmits<{
  open: [id: string]; changed: []; create: [value: { seed: string; projectId: string; unitId: string; playbook: PlaybookTask }]
}>()
const tenant = computed(() => props.directory.tenant.id)
const names = computed(() => namesOf(props.directory))
const views = { LIBRARY: '已发布', REVIEW: '待审核', HISTORY: '版本记录', SOURCES: '从任务整理' }
const recent = ref(props.initialEntry === 'WEEK')
const view = ref<keyof typeof views>(recent.value ? 'SOURCES'
  : props.initialEntry === 'REVIEW' && props.directory.managedProjects.length ? 'REVIEW' : 'LIBRARY')
const projectId = ref('')
const q = ref('')
const search = ref('')
const page = ref(1)
const more = ref(false)
const loading = ref(false)
const busy = ref(false)
const error = ref('')
const entries = ref<Playbook[]>([])
const outcomes = ref<Record<string, MethodOutcomes>>({})
const sources = ref<Task[]>([])
const retry = ref(0)
const editing = ref('')
const active = computed(() => props.taskId || editing.value)
const copyId = ref('')
const copyText = computed(() => {
  const entry = entries.value.find(item => item.id === copyId.value)
  const now = Date.now()
  return entry?.state === 'PUBLISHED' && entry.expiresAt && Date.parse(entry.expiresAt) > now
    ? reuseText(entry, 'AGENT', now) : ''
})
const canManage = (id: string) => props.directory.managedProjects.includes(id)
let generation = 0
let refreshPending = false
let timer: ReturnType<typeof setTimeout> | undefined
onBeforeUnmount(() => { generation++; clearTimeout(timer) })
watch([tenant, () => props.actor], () => {
  view.value = 'LIBRARY'
  recent.value = false
  search.value = q.value = projectId.value = editing.value = copyId.value = ''
  page.value = 1
})
watch(() => props.directory, directory => {
  if (view.value === 'REVIEW' && !directory.managedProjects.length) view.value = 'LIBRARY'
  if (projectId.value && !directory.projects.some(p => p.id === projectId.value)) projectId.value = ''
})
watch([projectId, view, q, recent], () => { page.value = 1; copyId.value = '' })
watch([page, active], () => { copyId.value = '' })
watch(view, () => { search.value = q.value = '' })
// Another teammate's edit must not silently cancel an open review confirmation.
watch(() => props.revision, () => {
  if (busy.value) refreshPending = true
  else retry.value++
})
watch([tenant, () => props.actor, active, projectId, view, page, q, retry, recent], async () => {
  const ticket = ++generation
  clearTimeout(timer)
  error.value = ''
  if (active.value) return
  loading.value = true
  entries.value = []
  outcomes.value = {}
  sources.value = []
  more.value = false
  const params = { projectId: projectId.value, page: page.value, q: q.value }
  try {
    if (view.value === 'SOURCES') {
      const response = await get<TaskPage>(tenant.value, '/tasks', { ...params, ...sourceScope(recent.value,props.directory.managedProjects,props.actor) })
      if (ticket !== generation) return
      sources.value = response.items.filter(t => canDocument(t, props.directory, props.actor))
      more.value = response.total > page.value * 20
    } else {
      const response = await get<{ items: Playbook[]; more: boolean; outcomes?: Record<string, MethodOutcomes> }>(tenant.value, '/playbooks', { ...params, view: view.value })
      if (ticket !== generation) return
      entries.value = response.items
      outcomes.value = response.outcomes ?? {}
      more.value = response.more
      const expiry = Math.min(...entries.value.filter(i => i.state === 'PUBLISHED' && i.expiresAt)
        .map(i => Date.parse(i.expiresAt!)))
      const wait = expiry - Date.now()
      if (Number.isFinite(wait) && wait > 0)
        timer = setTimeout(() => { retry.value++ }, Math.min(wait + 100, 2_147_483_000))
    }
  } catch (e) { if (ticket === generation) error.value = message(e) }
  finally { if (ticket === generation) loading.value = false }
}, { immediate: true })

function refresh() {
  editing.value = ''
  if (view.value === 'SOURCES') view.value = 'HISTORY'
  retry.value++
  emit('changed')
}
async function act(item: Playbook, action: PlaybookAction) {
  if (busy.value) return
  const ticket = generation
  busy.value = true
  error.value = copyId.value = ''
  try {
    let reason = ''
    if (action === 'RETURN') {
      const reply = await ElMessageBox.prompt('请说明需要补充或移除的内容。', '退回修改',
        { inputPattern: /\S/, inputErrorMessage: '请填写退回原因', confirmButtonText: '退回', cancelButtonText: '取消' }).catch(() => null)
      if (!reply) return
      reason = reply.value
    } else if (action === 'APPROVE' || action === 'WITHDRAW') {
      const approve = action === 'APPROVE'
      const ok = await ElMessageBox.confirm(approve
        ? '确认内容已脱敏，可以向该项目成员发布？上一版会同时下架。'
        : '撤回后将无法继续审核或复用这一版。已复制的内容无法收回。', item.content.title,
      { confirmButtonText: approve ? '确认发布' : '撤回', cancelButtonText: '取消' }).catch(() => false)
      if (!ok) return
    }
    if (ticket !== generation) return
    const updated = await write<Playbook>(tenant.value, '/playbooks/' + encodeURIComponent(item.id) + '/actions',
      { action, version: item.version, reason, confirmed: true })
    if (ticket !== generation) return
    if (action === 'TASK' || action === 'AGENT') {
      item.uses = updated.uses
      const text = reuseText(updated, action)
      if (action === 'TASK') {
        const project = props.directory.projects.find(p => p.id === updated.projectId)
        if (!project || !canManage(project.id)) throw new Error('项目权限已变化，请刷新')
        emit('create', { seed: text, projectId: project.id, unitId: project.unitId, playbook: playbookSeed(updated) })
      } else {
        try {
          await navigator.clipboard.writeText(text)
          ElMessage.success('已复制方法，可粘贴到获准使用的个人助手。')
        } catch { if (ticket === generation) copyId.value = item.id }
      }
    } else refresh()
  } catch (e) { if (ticket === generation) error.value = message(e) }
  finally {
    busy.value = false
    if (refreshPending) { refreshPending = false; retry.value++ }
  }
}
</script>

<template>
  <section class="tf-form ux-surface tf-stack methods" aria-label="项目方法库">
    <template v-if="active">
      <button v-if="!taskId" class="tf-link back" @click="editing = ''"><ArrowLeft :size="16"/> 返回列表</button>
      <PlaybookEditor :task-id="active" :directory="directory" :actor="actor" @changed="refresh"/>
    </template>
    <template v-else>
      <header class="tf-row tf-between">
        <h2 class="ux-section-title"><BookOpen :size="18"/> {{ view === 'SOURCES' ? '已验收任务' : '项目经验' }}</h2>
        <PromptLibrary v-if="view !== 'SOURCES'" :actor="actor" :tenant="tenant" :disabled="busy"/>
        <button v-if="view !== 'SOURCES'" class="tf-btn primary" @click="view = 'SOURCES'"><Plus :size="16"/>从任务整理</button>
        <button v-else class="tf-link" @click="view = 'LIBRARY'"><ArrowLeft :size="16"/> 返回方法库</button>
      </header>
      <form class="tf-row controls" @submit.prevent="q = search.trim(); retry++">
        <label v-if="view === 'SOURCES'" class="tf-field">验收时间
          <select v-model="recent">
            <option :value="true">本周验收</option>
            <option :value="false">全部时间</option>
          </select>
        </label>
        <label v-else class="tf-field">范围
          <select v-model="view">
            <option value="LIBRARY">已发布</option>
            <option v-if="directory.managedProjects.length" value="REVIEW">待审核</option>
            <option value="HISTORY">版本记录</option>
          </select>
        </label>
        <label class="tf-field">项目
          <select v-model="projectId"><option value="">全部项目</option>
            <option v-for="p in directory.projects" :key="p.id" :value="p.id">{{ p.name }}</option>
          </select>
        </label>
        <label class="tf-field term">关键词
          <input v-model="search" type="search" maxlength="100" :placeholder="view === 'SOURCES' ? '已验收任务名称或说明' : '名称、场景、步骤或验收标准'" />
        </label>
        <button class="tf-btn" :disabled="loading"><Search :size="16"/>搜索</button>
      </form>
      <p v-if="error" role="alert" class="tf-error">{{ error }} <button class="tf-link" @click="retry++">刷新</button></p>
      <label v-if="copyText" class="tf-field">浏览器未允许自动复制，请手动复制到获准使用的个人助手。
        <textarea readonly rows="5" :value="copyText" @focus="($event.target as HTMLTextAreaElement).select()"/>
      </label>
      <p v-if="loading" role="status">正在读取{{ views[view] }}…</p>
      <template v-else-if="view === 'SOURCES'">
        <p v-if="!sources.length && !error" class="tf-meta">本页没有可整理的项目任务。仅限已验收任务的负责人或项目管理者。
          <button v-if="recent" class="tf-link" @click="recent=false">查看全部时间</button></p>
        <article v-for="task in sources" :key="task.id" class="tf-card tf-row tf-between">
          <div><h3 class="ux-section-title">{{ task.title }}</h3><span class="ux-caption">{{ names.project(task.projectId) }}</span></div>
          <button class="tf-btn" @click="editing = task.id">整理经验</button>
        </article>
      </template>
      <template v-else>
        <p v-if="!entries.length && !error" class="tf-meta">
          {{ q || projectId ? '未找到匹配的方法，请更换关键词或项目。' : view === 'LIBRARY' ? '暂无已发布的方法。可以从已验收的项目任务中整理第一条经验。' : view === 'REVIEW' ? '没有待审核的申请。' : '还没有可查看的版本记录。' }}
        </p>
        <article v-for="entry in entries" :key="entry.id" class="tf-card tf-stack method">
          <div class="tf-row">
            <h3 class="ux-section-title">{{ entry.content.title }}</h3>
            <span class="tf-chip" :class="{ done: entry.state === 'PUBLISHED' }">{{ playbookStates[entry.state] }}</span>
            <span class="ux-caption">{{ names.project(entry.projectId) }} · 第 {{ entry.version }} 版 · 复用请求 {{ entry.uses }} 次<template v-if="outcomes[entry.id]?.tasks === 0"> · 暂无关联任务</template></span>
          </div>
          <p>{{ entry.content.scenario }}</p>
          <details v-if="outcomes[entry.id]?.tasks">
            <summary>本版关联 {{ outcomes[entry.id].tasks }} 项 · 已验收 {{ outcomes[entry.id].accepted }} 项 · 返工 {{ outcomes[entry.id].reworked }} 项</summary>
            <div class="tf-stack body">
              <p>预填建单 {{ outcomes[entry.id].tasks - outcomes[entry.id].planned }} 项，计划下发 {{ outcomes[entry.id].planned }} 项。合计含取消 {{ outcomes[entry.id].cancelled }} 项。</p>
              <p v-if="outcomes[entry.id].accepted">
                已验收中 {{ outcomes[entry.id].firstPass }} 项一次通过<template v-if="firstPassRate(outcomes[entry.id])">，一次通过率 {{ firstPassRate(outcomes[entry.id]) }}</template>，平均从正式下发到验收用时 {{ cycleTime(outcomes[entry.id].averageSeconds) }}。
              </p>
              <p v-else>尚无已验收任务，暂时无法计算一次通过率和平均交付周期。</p>
              <p v-if="outcomes[entry.id].returns">全部关联任务共被退回 {{ outcomes[entry.id].returns }} 次，修订时可先核对步骤和验收标准。</p>
              <p class="ux-caption"><template v-if="outcomes[entry.id].accepted < 5">验收样本少于 5 项。</template>只统计可追溯的正式任务，任务难度和人员安排都会影响结果。</p>
            </div>
          </details>
          <details :open="view === 'REVIEW'">
            <summary>步骤与验收标准</summary>
            <div class="tf-stack body">
              <p class="tf-pre">{{ entry.content.steps }}</p>
              <p class="tf-pre"><strong>验收标准</strong>　{{ entry.content.checks }}</p>
              <p v-if="entry.content.pitfalls" class="tf-pre"><strong>注意事项</strong>　{{ entry.content.pitfalls }}</p>
              <p class="ux-caption">{{ names.person(entry.author) }} 整理于 {{ dateTime(entry.createdAt) }}
                <template v-if="entry.reviewer"> · {{ names.person(entry.reviewer) }} 审核于 {{ dateTime(entry.reviewedAt) }}</template>
                <template v-if="entry.expiresAt"> · 有效至 {{ dateTime(entry.expiresAt) }}</template>
                <template v-else> · 发布后 {{ entry.validDays }} 天有效</template>
              </p>
              <p v-if="entry.feedback" class="tf-alert">退回意见　{{ entry.feedback }}</p>
              <div class="tf-row">
                <button v-if="entry.taskId" class="tf-link" @click="$emit('open', entry.taskId)">查看来源任务</button>
                <button v-if="entry.taskId && entry.state !== 'PENDING' && (canManage(entry.projectId) || entry.author === actor)"
                  class="tf-link" @click="editing = entry.taskId">从最新版修订</button>
                <button v-if="['PUBLISHED','PENDING'].includes(entry.state) && (canManage(entry.projectId) || entry.author === actor)"
                  class="tf-link danger" :disabled="busy" @click="act(entry, 'WITHDRAW')">撤回</button>
              </div>
            </div>
          </details>
          <div v-if="entry.state === 'PUBLISHED'" class="tf-row">
            <button v-if="canManage(entry.projectId)" class="tf-btn primary" :disabled="busy" @click="act(entry,'TASK')">预填任务</button>
            <button class="tf-btn" :disabled="busy" @click="act(entry,'AGENT')">复制给个人助手</button>
          </div>
          <div v-if="entry.state === 'PENDING' && canManage(entry.projectId)" class="tf-row">
            <button class="tf-btn primary" :disabled="busy" @click="act(entry,'APPROVE')">审核发布</button>
            <button class="tf-btn" :disabled="busy" @click="act(entry,'RETURN')">退回修改</button>
          </div>
        </article>
      </template>
      <nav v-if="page > 1 || more" class="tf-row" aria-label="方法库翻页">
        <button class="tf-btn" :disabled="page <= 1 || loading" @click="page--">上一页</button>
        第 {{ page }} 页 <button class="tf-btn" :disabled="!more || loading" @click="page++">下一页</button>
      </nav>
    </template>
  </section>
</template>
<style scoped>
.methods { gap: 16px; min-width: 0; container-type: inline-size; }
.methods h2 { display: flex; align-items: center; gap: 8px; font-size: var(--font-section); }
.methods :is(article, h3, article > div) { min-width: 0; overflow-wrap: anywhere; }
.controls { align-items: end; }
.controls .tf-field { flex: 1 1 120px; }
.controls .term { flex: 2 1 210px; }
.method { gap: 8px; }
.method .body { gap: 8px; max-height: 420px; overflow: auto; }
.back { justify-self: start; }
@container (max-width: 400px) {
  .controls .term { flex-basis: 150px; }
}
</style>
