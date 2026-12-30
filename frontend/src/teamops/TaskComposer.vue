<script setup lang="ts">
import { computed, h, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { ArrowLeft, ClipboardPenLine, Send, Sparkles } from 'lucide-vue-next'
import { get, requestId, write } from './api'
import { memberOptions } from './directory'
import { defaultScope, inScope, message, person, reviewersInScope, timeZone } from './formSupport'
import { deadlineOptions, dispatchMissing, draftCommand, needsDutyProject, planningFields, showSource, taskForm } from './taskComposer'
import { dateTime } from './labels'
import { meetingApi, type MeetingLink, type Suggestion } from './meetingApi'
import { methodSource, type PlaybookTask } from './playbooks'
import type { Directory, Task, TaskDetail, TaskInput, TaskPage } from './types'
import AssigneeField from './AssigneeField.vue'
import ScopeFields from './ScopeFields.vue'
import PrivateSnippet from './PrivateSnippet.vue'
import { useConnectors } from './useConnectors'
import { useAutomaticWeTask } from './useWeTaskWorkspace'
import './forms.css'

const props = defineProps<{
  tenant: string; directory: Directory; actor: string; unitId?: string; projectId?: string; seed?: string; owner?: string
  parent?: Task; draft?: Task; meeting?: MeetingLink; playbook?: PlaybookTask
}>()
const emit = defineEmits<{ close: []; saved: [id: string] }>()
let mounted = true
onBeforeUnmount(() => { mounted = false })
const fixed = props.draft || props.parent
const defaults = defaultScope(props.directory, props.actor, props.unitId, props.projectId)
const unitId = ref(fixed?.unitId ?? defaults.unitId)
const projectId = ref(fixed?.projectId ?? (!props.projectId && needsDutyProject(props.seed || '') ? '' : defaults.projectId))
const automatic = useAutomaticWeTask(props.tenant, () => projectId.value)
const text = ref(props.seed || '')
const allowModel = ref(!props.playbook)
const groupProject = ref('')
const targets = computed(() => props.directory.projects.filter(p => props.directory.managedProjects.includes(p.id)))
function insertSnippet(value: string, bound: string) {
  if (bound) {
    const project = targets.value.find(p => p.id === bound)
    if (!project || (projectId.value && projectId.value !== bound)) {
      ElMessage.error('请确认当前项目权限')
      return
    }
    unitId.value = project.unitId
    projectId.value = groupProject.value = bound
  }
  text.value = value
  allowModel.value = false
}
watch(text, value => { if (!value && !cards.value.length) groupProject.value = '' })
const { connectors } = useConnectors(() => props.directory)
const busy = ref(false)
const error = ref('')
const mode = ref('')
const warning = ref('')
const advanced = ref(!!props.playbook)
const current = ref(0)
const lastSaved = ref('')

const prepare = (item?: Suggestion | Task) => taskForm(props.actor, item)
const cards = ref<ReturnType<typeof prepare>[]>([])
if (props.draft || props.meeting) {
  const item = prepare(props.draft || props.meeting?.suggestion)
  if (!item.title && props.meeting) item.title = props.meeting.segment.text.slice(0, 240)
  cards.value = [item]
} else if (props.owner && inScope(props.directory,unitId.value,projectId.value).some(m=>m.username === props.owner)) {
  cards.value = [{ ...prepare(), owner:props.owner, reviewer:props.owner === props.actor ? '' : props.actor }]
} else if (props.playbook) {
  const { title, description, criteria } = props.playbook
  cards.value = [{ ...prepare(), title, description, criteria }]
}
const form = computed(() => cards.value[current.value])
const missing = computed(() => form.value ? dispatchMissing(form.value) : [])
const deadlines = computed(() => form.value && !form.value.due ? deadlineOptions() : [])
// Detach the review while editing the source so scope changes cannot erase its fields.
const previous = shallowRef<{ cards: typeof cards.value; index: number; source: string }>()
const source = computed(() => JSON.stringify([text.value, unitId.value, projectId.value, groupProject.value, allowModel.value]))
const canResume = computed(() => previous.value?.source === source.value)
const title = computed(() => props.draft ? '编辑任务草稿' : props.meeting ? '从会议创建任务' : props.parent ? '拆分子任务' : '安排任务')
const people = computed(() => inScope(props.directory, unitId.value, projectId.value))
const collaborators = computed(() => memberOptions(people.value.filter(m => m.username !== form.value?.owner && m.username !== form.value?.reviewer)))
const reviewers = computed(() => memberOptions(reviewersInScope(props.directory, unitId.value, projectId.value, people.value)))
const dependencies = ref<{ label: string; value: string }[]>([])
const dependencyError = ref('')
let generation = 0
async function findDependencies(q = '') {
  const marker = ++generation
  try {
    const result = await get<TaskPage>(props.tenant, '/tasks', { unitId: unitId.value, projectId: projectId.value, q, size: 30 })
    if (generation !== marker) return
    dependencies.value = result.items.filter(t => t.unitId === unitId.value && t.projectId === projectId.value
      && !['DRAFT', 'CANCELLED', 'PENDING_CONFIRMATION'].includes(t.status) && t.id !== props.draft?.id && t.id !== props.parent?.id)
      .map(t => ({ value: t.id, label: t.title }))
    dependencyError.value = ''
  } catch (e) {
    if (generation === marker) dependencyError.value = message(e)
  }
}

watch([unitId, projectId], () => {
  for (const card of cards.value) {
    if (!people.value.some(m => m.username === card.owner)) card.owner = ''
    card.collaborators = card.collaborators.filter(id => people.value.some(m => m.username === id))
    card.dependencyIds = []
    if (card.referenceType === 'project' && !projectId.value) card.referenceType = ''
    if (!reviewers.value.some(m => m.value === card.reviewer)) card.reviewer = props.actor
  }
  if (advanced.value) void findDependencies()
})

function manual(fallback = false) {
  error.value = ''
  if (!fallback) mode.value = warning.value = ''
  previous.value = undefined
  const card = prepare()
  card.title = text.value.trim().split('\n')[0].slice(0, 240)
  if (text.value.trim() !== card.title) card.description = text.value.trim().slice(0, 8000)
  cards.value = [card]
}

async function analyze() {
  if (busy.value) return
  if (canResume.value && previous.value) {
    cards.value = previous.value.cards
    current.value = previous.value.index
    previous.value = undefined
    error.value = ''
    return
  }
  if (!text.value.trim()) return
  if (!projectId.value && needsDutyProject(text.value)) {
    error.value = '请先选择关联项目，再按项目成员的岗位和技能核对分工。'
    return
  }
  busy.value = true
  error.value = ''
  try {
    const data = await meetingApi.intake(props.tenant, {
      requestId: requestId(), text: text.value.trim(), allowModel: allowModel.value, unitId: unitId.value, projectId: projectId.value,
    })
    mode.value = data.mode === 'MODEL' ? 'AI 建议' : '规则提取'
    warning.value = data.warning
    cards.value = data.items.map(prepare)
    previous.value = undefined
    if (!cards.value.length) {
      warning.value ||= '未识别到明确的行动项，请核对原文并补充。'
      manual(true)
    }
  } catch (e) { error.value = message(e) } finally { busy.value = false }
}

function input(confirmed: boolean): TaskInput {
  const f = form.value
  if (!f.title.trim()) throw new Error('请填写任务名称')
  if (f.owner && !people.value.some(m => m.username === f.owner)) throw new Error('请在当前组织或项目范围内选择负责人')
  if (f.owner && f.reviewer === f.owner) throw new Error('负责人不能验收自己的任务，请另选验收人')
  if (confirmed && missing.value.length) throw new Error('请补齐' + missing.value.join('和'))
  if (f.title.length > 240 || f.description.length > 8000 || f.criteria.length > 2000) throw new Error('名称、说明或验收标准过长，请精简后重试')
  return {
    ...planningFields(f,projectId.value,props.draft),
    ...(props.playbook ? methodSource(props.playbook, projectId.value) : {}),
    title: f.title.trim(), description: f.description.trim(), criteria: f.criteria.trim(), priority: f.priority,
    unitId: unitId.value, projectId: projectId.value, owner: f.owner, reviewer: f.reviewer,
    parentId: props.parent?.id || props.draft?.parentId, dependencyIds: f.dependencyIds,
    collaborators: f.collaborators.filter(c => c !== f.owner && c !== f.reviewer),
    meetingId: props.meeting?.meetingId || props.draft?.meetingId,
    segmentId: props.meeting?.segment.id || props.draft?.segmentId, confirmed,
  }
}

async function save(confirmed: boolean) {
  if (busy.value) return
  error.value = ''
  busy.value = true
  try {
    const body = input(confirmed)
    if (confirmed) {
      const who = body.owner ? '通知 ' + person(props.directory, body.owner) + '（' + body.owner + '）认领' : '登记为待分派任务'
      const accepted = await ElMessageBox.confirm(
        h('div', { class: 'ux-surface tf-form tf-stack', style: { maxHeight: '50dvh', overflow: 'auto' } }, [
          h('strong', body.title),
          h('p', who),
          automatic.value !== false && h('p', { class: 'tf-hint' },
            (automatic.value ? '' : '若项目已启用 WeTask 自动派单，') +
            (body.owner ? '派发后' : '指派负责人后') + '将在 WeTask 自动建单，同步任务名称、说明、验收标准、负责人、优先级和截止时间。'),
          body.plannedStartAt && h('p', '计划开始　' + dateTime(body.plannedStartAt)),
          props.playbook ? h('p', '来源　项目方法第 ' + props.playbook.version + ' 版')
            : body.referenceId && h('p', '来源编号　' + body.referenceId),
          props.draft && ['integration','email'].includes(props.draft.sourceType) && h('p', showSource(props.draft)),
          h('p', `截止时间　${dateTime(body.dueAt)}（${timeZone}）`),
          h('p', `验收人　${person(props.directory, body.reviewer)}（${body.reviewer}）`),
          h('p', { class: 'tf-pre' }, '验收标准　' + body.criteria),
        ]),
        '核对任务安排', { confirmButtonText: body.owner ? '确认派发' : '确认创建', cancelButtonText: '继续修改', closeOnClickModal: false },
      ).then(() => true, () => false)
      if (!accepted || !mounted) return
    }
    const result = props.draft
      ? await write<TaskDetail>(props.tenant, '/tasks/' + props.draft.id + '/actions', draftCommand(props.draft, body))
      : await write<TaskDetail>(props.tenant, '/tasks', body)
    lastSaved.value = result.task.id
    ElMessage.success(!confirmed ? '草稿已保存' : body.owner ? '已发出认领通知' : '已登记待分派任务')
    cards.value.splice(current.value, 1)
    if (cards.value.length) current.value = Math.min(current.value, cards.value.length - 1)
    else emit('saved', lastSaved.value)
  } catch (e) { error.value = message(e) } finally { busy.value = false }
}

function close() {
  if (!busy.value) lastSaved.value ? emit('saved', lastSaved.value) : emit('close')
}
function restart() {
  previous.value = { cards: cards.value, index: current.value, source: source.value }
  cards.value = []
  error.value = ''
  current.value = 0
}
onMounted(() => { if (!props.playbook && props.seed?.trim() && !form.value) void analyze() })
</script>

<template>
  <el-drawer :model-value="true" append-to-body class="tf-drawer" :title="title" size="min(610px, 100vw)"
    :close-on-click-modal="false" :close-on-press-escape="!busy" :show-close="!busy" :before-close="close">
    <div class="ux-surface tf-stack tf-form" :inert="busy && !!form">
      <div v-if="parent" class="tf-hint">父任务 · {{ parent.title }}</div>
      <ScopeFields v-model:unit-id="unitId" v-model:project-id="projectId" :directory="directory"
        :fixed="!!fixed || !!meeting || !!groupProject || !!playbook" :disabled="busy || cards.length > 1" />
      <template v-if="!form">
        <label class="tf-field">
          <span>一句话安排任务，也可分行填写多项</span>
          <textarea v-model="text" rows="4" maxlength="10000" :disabled="busy" autofocus
            placeholder="例如，请夏林明天下午3点前交付报表，验收标准：数据已复核。"
            @keydown.ctrl.enter.prevent="analyze" @keydown.meta.enter.prevent="analyze" />
        </label>
        <PrivateSnippet :tenant="tenant" :chat="connectors?.chat" :disabled="busy" :current="text"
          :max="10000" :project-id="projectId" :targets="targets" :composing="!fixed && !meeting" @insert="insertSnippet" />
        <p v-if="groupProject" class="tf-meta">已按群关联固定项目。清空安排后可切换项目。</p>
        <label class="tf-check"><input v-model="allowModel" type="checkbox" :disabled="busy" />允许使用组织配置的模型提取任务</label>
        <p v-if="busy" class="tf-meta" role="status">正在整理任务、匹配负责人和时间…</p>
        <p v-else-if="previous" class="tf-meta" role="status">{{ canResume ? '继续核对可保留刚才的修改。' : '重新整理将替换上次核对的内容。' }}</p>
        <p v-else class="tf-meta">先核对负责人、截止时间和验收标准。暂时没定的可以留空存草稿。</p>
      </template>
      <template v-else>
        <div v-if="meeting" class="tf-stack">
          <blockquote>{{ meeting.segment.at }} {{ meeting.segment.speaker }}　{{ meeting.segment.text }}</blockquote>
          <p class="tf-alert">此段原文将随任务共享给有权查看任务的人，请先核对内容。</p>
        </div>
        <div v-if="mode || form.reason" class="tf-row">
          <span class="tf-chip">{{ mode || '行动项建议' }} · 待确认</span>
          <small v-if="form.reason" class="tf-meta">{{ form.reason }}</small>
        </div>
        <p v-if="warning" class="tf-alert">{{ warning }}</p>
        <div v-if="cards.length > 1" class="tf-stack">
          <span class="tf-meta">待核对 {{ cards.length }} 项 · 逐项确认，仅派发当前任务</span>
          <div class="tf-row">
            <button v-for="(card, i) in cards" :key="i" class="tf-btn" :class="{primary: current === i}"
              :title="card.title" :aria-label="'第 ' + (i + 1) + ' 项 ' + card.title + ' ' + (card.due.replace('T', ' ') || '期限待确认')" :aria-pressed="current === i"
              :disabled="busy" @click="current = i; error = ''">
              <span>{{ i + 1 }}<template v-if="cards.length <= 4"> · {{ card.due.replace('T', ' ') || '期限待确认' }}<br/>{{ card.title.length > 36 ? card.title.slice(0, 35) + '…' : card.title }}</template></span>
            </button>
          </div>
        </div>
        <label class="tf-field"><span>任务名称</span><textarea v-model="form.title" class="title-text" rows="2" maxlength="240" placeholder="需要完成什么？" /></label>
        <div class="tf-grid">
          <AssigneeField v-model="form.owner" :tenant="tenant" :directory="directory" :unit-id="unitId" :project-id="projectId"
            :query="form.title" :duty="form.duty" :disabled="busy" />
          <div class="tf-field"><span>验收人</span>
            <el-select-v2 v-model="form.reviewer" filterable :options="reviewers" aria-label="验收人" no-match-text="未找到成员" />
            <small v-if="form.reviewer === form.owner" class="tf-error">请指定其他成员验收</small>
          </div>
        </div>
        <div class="tf-grid">
          <div class="tf-field">
            <label class="tf-field"><span>截止时间</span>
              <input v-model="form.due" type="datetime-local" :title="timeZone" />
            </label>
            <small v-if="form.reason" class="tf-meta">{{ timeZone }}</small>
            <div v-if="deadlines.length" class="tf-row">
              <button v-for="option in deadlines" :key="option.value" type="button" class="tf-link"
                @click="form.due = option.value">{{ option.label }}</button>
            </div>
          </div>
          <label class="tf-field"><span>优先级</span>
            <select v-model="form.priority">
              <option value="P0">P0 · 紧急</option><option value="P1">P1 · 高</option>
              <option value="P2">P2 · 常规</option><option value="P3">P3 · 低</option>
            </select>
          </label>
        </div>
        <label class="tf-field"><span>验收标准</span>
          <textarea v-model="form.criteria" maxlength="2000" rows="2" placeholder="例如，报表金额与明细逐项一致，并附复核记录。" />
        </label>
        <details class="tf-section" :open="advanced" @toggle="advanced = ($event.target as HTMLDetailsElement).open; if (advanced) findDependencies()">
          <summary>说明、开始时间、来源、协作人与前置任务{{ form.description || form.start || form.referenceType || form.collaborators.length || form.dependencyIds.length ? ' · 已填写' : '' }}</summary>
          <div class="tf-stack">
            <label class="tf-field"><span>任务说明</span><textarea v-model="form.description" rows="4" maxlength="8000" /></label>
            <div class="tf-grid">
              <label class="tf-field"><span>计划开始时间</span>
                <input v-model="form.start" type="datetime-local" :max="form.due" :title="timeZone" />
              </label>
              <p v-if="draft" class="tf-meta">来源 · {{ showSource(draft) }}</p>
              <p v-else-if="playbook" class="tf-meta">来源 · 项目方法第 {{ playbook.version }} 版</p>
              <label v-else-if="!meeting" class="tf-field"><span>任务来源</span>
                <select v-model="form.referenceType" @change="form.referenceId = ''">
                  <option value="">手动创建</option><option value="manager">负责人交办</option>
                  <option v-if="projectId" value="project">项目安排</option>
                  <option value="email">邮件编号</option><option value="integration">外部工单</option>
                </select>
              </label>
            </div>
            <label v-if="['email','integration'].includes(form.referenceType)" class="tf-field">
              <span>来源编号</span>
              <input v-model.trim="form.referenceId" maxlength="128" placeholder="仅填写可共享的编号" />
              <small class="tf-meta">手工登记，保存后不可修改。仅向有权查看任务的人展示，不读取外部内容。</small>
            </label>
            <div class="tf-field"><span>协作人</span>
              <el-select-v2 v-model="form.collaborators" :options="collaborators" :multiple-limit="30" filterable multiple clearable aria-label="协作人"
                no-match-text="未找到成员" placeholder="可选，多人协作" />
            </div>
            <div class="tf-field"><span>前置任务</span>
              <el-select-v2 v-model="form.dependencyIds" filterable remote :remote-method="findDependencies" :options="dependencies"
                :multiple-limit="30" multiple clearable aria-label="前置任务" placeholder="搜索本范围内的任务" no-data-text="暂无可选任务" no-match-text="未找到任务" />
              <small v-if="dependencyError" class="tf-error">{{ dependencyError }}</small>
            </div>
          </div>
        </details>
      </template>
    </div>
    <template #footer>
      <div class="ux-surface tf-form tf-stack">
        <p v-if="error" class="tf-error" role="alert">{{ error }}</p>
        <p v-else-if="form && !form.title.trim()" class="tf-meta" role="status">请先填写任务名称。</p>
        <p v-else-if="form && missing.length" class="tf-meta" role="status">请补齐{{ missing.join('、') }}，也可以先存草稿。</p>
        <div class="tf-row tf-between">
          <template v-if="!form">
            <button class="tf-link" :disabled="busy" @click="manual()"><ClipboardPenLine :size="15" />{{ previous ? '改为手动重填' : '手动填写' }}</button>
            <button class="tf-btn primary" :disabled="busy || (!text.trim() && !canResume)" @click="analyze"><Sparkles v-if="!canResume" :size="16" />{{ busy ? '整理中…' : canResume ? '继续核对' : previous ? '重新整理' : '整理为任务' }}</button>
          </template>
          <template v-else>
            <button v-if="!draft && !meeting && !playbook && !lastSaved" class="tf-link" :disabled="busy" @click="restart"><ArrowLeft :size="15" />返回输入</button>
            <span v-else />
            <div class="tf-buttons">
              <button v-if="!draft || draft.actions.includes('SAVE_DRAFT')" class="tf-btn" :disabled="busy" @click="save(false)">保存草稿</button>
              <button class="tf-btn primary" :disabled="busy || (!!form.duty && !form.owner)" @click="save(true)"><Send :size="15" />{{ form.owner || form.duty ? '核对并派发' : '创建待分派任务' }}</button>
            </div>
          </template>
        </div>
      </div>
    </template>
  </el-drawer>
</template>
