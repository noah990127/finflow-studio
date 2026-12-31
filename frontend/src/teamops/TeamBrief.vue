<script setup lang="ts">
import { briefDraftKey } from './briefDrafts'
import { computed, inject, nextTick, ref, shallowRef, watch } from 'vue'
import { ArrowRight, ArrowUpRight, ChevronRight, Copy, Sparkles, X } from 'lucide-vue-next'
import { asksForMyDecisions, briefText, draftScope, isDraftRequest, reportRequest, type BriefMode } from './brief'
import { closingCheck, scopeSummary } from './explorer'
import { loadIntent } from './workload'
import { actionsFor, shortcutFor, type Destination } from './teamShortcuts'
import ProjectAnswer from './ProjectAnswer.vue'
import MeetingAnswer from './MeetingAnswer.vue'
import { followup, meetingLookup, teamInvite, workFollowup } from './assistantQuery'
import TeamPublications from './TeamPublications.vue'
import { get, post } from './api'
import AgentReceipts from './AgentReceipts.vue'
import WorkReportCard from './WorkReportCard.vue'
import TaskSnapshot from './TaskSnapshot.vue'
import AgentConversation from './AgentConversation.vue'
import { offerPersonalDraft } from './agentHandoff'
import { directQuestion, workGoal } from './teamAgent'
import { meetingOperationRequest } from './meetingOperation'
import { dateTime, filterLabels, namesOf } from './labels'
import type { Brief, Directory, TaskScope } from './types'

const props = defineProps<{ actor: string; directory: Directory; scope: Record<string,string>; canCreate: boolean; hasTasks: boolean; searching?: boolean; admin?: boolean; revision: number }>()
const emit = defineEmits<{ shortcut: [target: Destination]; decisions: []; create: [seed: string, inferred: TaskScope]; open: [id: string]; drill: [filter: string, scope: TaskScope]; changed: [] }>()
const publications = ref<InstanceType<typeof TeamPublications>>()
const drafts = inject(briefDraftKey,undefined)
const draftKey = computed(()=>drafts?.key(props.actor,props.directory.tenant.id,props.scope) ?? '')
const prompt = ref('')
const dismissed = ref(false)
const mode = ref<BriefMode | 'agent'>('auto')
const agent = ref<InstanceType<typeof AgentConversation>>()
const editor = ref<HTMLInputElement>()
const available = ref(false)
const running = ref(false)
let capability: Promise<boolean>
function resetDialog() {
  agent.value?.reset()
  clear()
}
function converse(text: string) {
  const previous = !answer.value || answer.value.meetings || answer.value.projects || answer.value.filter === 'PROJECT_GUIDE' || question.value === text ? '' : question.value
  clear()
  prompt.value = ''
  agent.value?.submit(text,previous)
}
const shortcuts = computed(() => actionsFor(props.directory, !!props.admin))
const meetingAction = computed(() => ['auto','agent'].includes(mode.value) && meetingOperationRequest(prompt.value))
const shortcut = computed(() => !meetingAction.value && mode.value === 'auto' && !props.scope.projectId && !props.scope.owner && !props.scope.unitId
  && !/^(?:我|本人)的会议[?？。]*$/.test(prompt.value.trim())
  ? shortcutFor(prompt.value, shortcuts.value) : undefined)
const draft = computed(() => !meetingAction.value && mode.value !== 'agent' && !shortcut.value && isDraftRequest(prompt.value, mode.value, props.canCreate))
const inferred = computed(() => draft.value ? draftScope(props.directory, prompt.value, props.scope) : {})
const copyMessage = ref('')
const manualText = ref('')
const copyField = ref<HTMLTextAreaElement>()
const asking = ref(false)
const question = ref('')
const desktopRequested = ref(false)
const answer = shallowRef<Brief>()
const issue = ref('')
const isReport = computed(() => ['WEEK', 'THIS_WEEK', 'DAILY'].includes(answer.value?.filter ?? ''))
const reportScope = computed(() => props.directory.tenant.name + (props.scope.mine === 'true' ? ' · 与我相关的任务' : ' · 我可见的团队任务'))
const response = ref<HTMLElement>()
const names = computed(() => namesOf(props.directory))
const scoped = computed(() => !!(props.scope.projectId || props.scope.owner || props.scope.unitId))
const context = computed(() => scopeSummary(props.scope, names.value))
const canReport = computed(() => !running.value && !asking.value && (!prompt.value.trim() || !!answer.value && prompt.value === question.value))
const aiCheck = computed(() => available.value && mode.value !== 'query')
const check = computed(() => {
  const option = closingCheck(props.scope, aiCheck.value)
  if (!aiCheck.value || props.canCreate || props.scope.mine === 'true') return option
  return { ...option, detail: '梳理项目进展、协作卡点和还需向谁确认的事项',
    question: '请只读核对当前范围内我可见的团队任务，列出今天的进展、协作卡点、需要我配合的事项和接下来该向谁确认。引用任务、负责人、期限和最近记录，区分已提交与已验收。资料缺失标为待核实。只输出草稿，不修改、不发消息。' }
})
const showCheck = computed(() => props.hasTasks && !props.searching && mode.value !== 'draft'
  && !prompt.value && !running.value && !asking.value && !answer.value)
const examples = computed(() => props.hasTasks
  ? showCheck.value && !aiCheck.value ? ['生成周报'] : ['生成日报', '生成周报']
  : ['今天有哪些会议', '我的 WeTask 项目'])
function closeDay() {
  dismissed.value = true
  if (!aiCheck.value) return void run(check.value.question, true)
  clear()
  prompt.value = ''
  agent.value?.submit(check.value.question)
}
let sequence = 0
function clear() {
  sequence++
  asking.value = false
  issue.value = ''
  answer.value = undefined
}
// Do not pre-empt a typed draft, an action in progress or a narrower search.
const canAnalyze = computed(() => !!available.value && !asking.value && !running.value && !prompt.value.trim()
  && !props.scope.unitId && !props.scope.projectId && !props.scope.owner && props.scope.mine!=='true')
function analyzeDependencies() {
  if (!canAnalyze.value) return
  agent.value?.submit('请根据今日重点的前置关系分析谁在等谁。先列最值得协调的三件事，写清关联任务、时间证据、待谁决定和下一步建议。区分事实和推断，不重复累计影响数量。仅分析，不发消息、不执行变更。')
  editor.value?.scrollIntoView({block:'nearest'})
}
defineExpose({
  canAnalyze, analyzeDependencies,
  // The list can still be loading after choosing a person. The endpoint reads
  // the authorized owner scope directly, it never uses a previous page of rows.
  canAssess: computed(() => canReport.value && mode.value !== 'draft'),
  assessmentLabel: computed(() => aiCheck.value ? 'AI 查漏' : '生成个人日报'),
  assess() {
    if (!props.scope.owner || props.scope.owner === '~' || !canReport.value) return
    editor.value?.scrollIntoView({ block: 'center' })
    closeDay()
  },
  canReport,
  focusDraft() {
    editor.value?.focus()
    dismissed.value = true
    editor.value?.scrollIntoView({ block: 'center' })
    issue.value = running.value || asking.value ? '助手正在处理，请完成本次工作后再生成周报。' : '已保留未提交的内容。请先提交或清空，再生成周报。'
  },
  async weekly() {
    await run('生成周报', true)
    await nextTick()
    response.value?.scrollIntoView({ block: 'nearest' })
  },
  dispatched(seed: string) {
    if (prompt.value.trim() === seed) {
      prompt.value = ''
      clear()
    }
  },
})
watch([() => props.directory.tenant.id, () => props.actor], ([tenant], _, onCleanup) => {
  let current = true
  onCleanup(() => { current = false })
  resetDialog()
  available.value = false
  prompt.value = ''
  mode.value = 'auto'
  capability = get<{available:boolean}>(tenant,'/assistant')
    .then(r => current && (available.value = r.available)).catch(() => false)
}, { immediate: true })
// Keep only text typed by the employee. A report request or an answer
// rendered into the input must not turn into a new draft on navigation.
watch(draftKey, key => {
  resetDialog()
  const saved=drafts?.read(key)
  prompt.value=saved?.text ?? ''
  mode.value=saved?.mode === 'draft' && !props.canCreate ? 'auto' : saved?.mode ?? 'auto'
}, {immediate:true})
watch(prompt, text => {
  if (!text) drafts?.save(draftKey.value,'',mode.value)
}, {flush:'sync'})
function rememberInput(event:Event) {
  dismissed.value=false
  drafts?.save(draftKey.value,(event.target as HTMLInputElement).value,mode.value)
}
function switchMode() {
  resetDialog()
  if (drafts?.read(draftKey.value)) drafts.save(draftKey.value,prompt.value,mode.value)
}
watch(() => props.revision, () => {
  if (answer.value && !asking.value && !answer.value.meetings && !answer.value.projects && !['GUIDE','ASK_AI','PROJECT_GUIDE'].includes(answer.value.filter))
    void run(question.value, true, true)
})
watch(() => props.canCreate, allowed => { if (!allowed && mode.value === 'draft') mode.value = 'auto' })
watch(answer, () => { copyMessage.value = manualText.value = '' })

async function copyReport() {
  const report = answer.value
  if (!report) return
  const text = reportScope.value + '\n' + briefText(report, props.directory.tenant.id, location.href)
  try {
    await navigator.clipboard.writeText(text)
    if (answer.value === report) {
      copyMessage.value = '简报与引用链接已复制'
      manualText.value = ''
    }
  } catch {
    if (answer.value !== report) return
    copyMessage.value = '浏览器未允许直接复制，请复制下方已选中文本。'
    manualText.value = text
    await nextTick()
    copyField.value?.focus()
    copyField.value?.select()
  }
}
async function submit() {
  if (asking.value || running.value) return
  if (meetingAction.value) return converse(prompt.value.trim())
  const request = ['auto','agent'].includes(mode.value) && loadIntent(prompt.value, props.directory, props.scope)
  if (request) {
    clear()
    if (!props.canCreate) {
      issue.value = '当前账号没有成员工作量的管理权限。可以查看自己的任务，或请团队负责人确认项目管理范围。'
      return
    }
    prompt.value = ''
    emit('shortcut',{action:'workloadView',request})
    return
  }
  if (mode.value === 'auto') {
    const seed = teamInvite(prompt.value)
    if (seed || prompt.value.trim() === '按工号添加') {
      if (props.directory.tenant.role !== 'ADMIN') {
        clear()
        issue.value = '仅组织管理员可以按工号添加成员。'
        return
      }
      emit('shortcut',{ action:'employees',seed })
      clear()
      prompt.value = ''
      return
    }
  }
  if (!shortcut.value) {
    const text = prompt.value.trim()
    if (!text) return
    const version = sequence
    const ready = available.value || await capability
    if (version !== sequence || text !== prompt.value.trim() || running.value || asking.value) return
    if (mode.value==='agent' && !ready) {
      issue.value='当前 Agent 不可用，你的输入已保留。可切换到直接查询。'
      return
    }
    const related = (!!answer.value?.meetings || answer.value?.filter === 'MEETINGS') && followup(text,true) !== text ||
      answer.value?.filter === 'WETASK_PROJECTS' && /绑定|关联/.test(text)
    if (ready && (mode.value === 'agent' || mode.value === 'auto' && !draft.value && workGoal(text) && !directQuestion(text)
        || mode.value === 'auto' && !draft.value && !related &&
        !reportRequest(text) && !asksForMyDecisions(text) && !directQuestion(text))) return converse(text)
    return run(text)
  }
  emit('shortcut', { action: shortcut.value.action })
  clear()
  prompt.value = ''
}
async function run(input: string, query = !draft.value, refresh = false) {
  const text = workFollowup(input, query && (!!answer.value?.meetings || answer.value?.filter === 'MEETINGS'),
    query && answer.value?.filter === 'WETASK_PROJECTS')
  if (!text || asking.value) return
  if (!query) {
    emit('create', text, inferred.value)
    return
  }
  if (!refresh) {
    const action = shortcutFor(text, shortcuts.value)?.action
    if ((action === 'myWeek' && !props.scope.mine) || (action === 'teamWeek' && props.scope.mine)) {
      clear()
      issue.value = '周报范围与当前视图不同。请从「快速查找」打开对应的周报，或切换视图后再按条件筛选。'
      return
    }
  }
  const report = reportRequest(text)
  if (!refresh && report && publications.value) {
    clear()
    publications.value.launch(report)
    return
  }
  if (!refresh && asksForMyDecisions(text)) {
    if (props.scope.unitId || props.scope.projectId || props.scope.owner) {
      clear()
      issue.value = '决策待办按本人汇总。请清除任务筛选，或打开「决策记录」查看。'
      return
    }
    emit('decisions')
    return
  }
  if (!refresh) resetDialog()
  const version = sequence
  asking.value = true
  if (!refresh) {
    prompt.value = text
    desktopRequested.value = meetingLookup(text)
  }
  question.value = text
  try {
    const { unitId, projectId, owner, mine } = props.scope
    const result = await post<Brief>(props.directory.tenant.id, '/brief', {
      unitId, projectId, owner, mine: mine === 'true', q: text,
    })
    if (version === sequence) {
      answer.value = result
      if (prompt.value===text) drafts?.save(draftKey.value,'',mode.value)
    }
  } catch (e) {
    if (version === sequence) { issue.value = (e as Error).message; answer.value = undefined }
  } finally {
    if (version === sequence) asking.value = false
  }
}
</script>

<template>
  <div class="brief">
    <div class="composer" @keydown.esc="dismissed = true">
      <form @submit.prevent="submit" :aria-busy="asking || running">
        <Sparkles :size="19" aria-hidden="true"/>
        <select v-if="canCreate || available || mode!=='auto'" v-model="mode" :disabled="running" aria-label="工作助手模式" @change="switchMode">
          <option value="auto">自动识别</option>
          <option v-if="available || mode==='agent'" value="agent" :disabled="!available">Agent</option>
          <option value="query">直接查询</option>
          <option v-if="canCreate" value="draft">拟任务</option>
        </select>
        <input ref="editor" @focus="dismissed = false" @input="rememberInput" v-model="prompt" :aria-label="mode === 'draft' ? '描述任务安排' : '查询团队进展'" :maxlength="(canCreate || available) && mode !== 'query' ? 2000 : 500"
          :aria-describedby="draft ? 'draft-scope' : undefined"
          :placeholder="mode === 'draft' ? '输入工作安排' : available && mode !== 'query' ? (canCreate ? '找出逾期任务，帮我整理跟进建议' : '查项目进展、会议结论，或让 AI 梳理协作卡点') : canCreate && mode === 'auto' ? '查项目、问会议，或直接交办' : '查项目、会议或团队任务'">
        <AgentReceipts v-if="!prompt.length" compact :tenant="directory.tenant.id" :actor="actor"/>
        <button v-if="prompt.length" class="team-icon" type="button" title="清空输入" aria-label="清空输入" @click="prompt = ''; editor?.focus()">
          <X :size="15"/>
        </button>
        <button v-if="showCheck" type="button" class="closing" :title="check.detail"
          :aria-describedby="scoped ? 'assistant-scope' : undefined" @click="showCheck && closeDay()">{{ check.label }}</button>
        <button v-else-if="shortcut" type="submit" class="send" :aria-label="'打开' + shortcut.label" :title="shortcut.label" :disabled="asking || running">
          <ArrowRight :size="17"/>
        </button>
        <button v-else-if="meetingAction" type="submit" class="send" aria-label="核对会议操作" title="核对会议操作" :disabled="asking || running">
          <ArrowRight :size="17"/>
        </button>
        <button v-else type="submit" class="send" :aria-label="draft ? '生成任务草稿' : '查询'" :title="draft ? '生成任务草稿' : '查询'" :disabled="asking || running || !prompt.trim()">
          <ArrowRight :size="17"/>
        </button>
      </form>
      <p v-if="scoped || searching || scope.mine === 'true'" id="assistant-scope" class="context ux-caption">
        助手范围 · {{ context || '可见团队任务' }}（不含列表状态和关键词）
      </p>
      <div v-if="meetingAction" class="suggest" role="status">
        <strong>核对 WeLink 会议</strong>确认后才会更改绑定或自动处理设置。
      </div>
      <div v-else-if="shortcut" class="suggest" role="status">
        <button type="button" class="team-link" @click="submit"><strong>{{ shortcut.label }}</strong><ArrowUpRight :size="14"/></button>
        {{ shortcut.detail }}
      </div>
      <div v-else-if="draft" id="draft-scope" class="suggest" role="status">
        <strong>将生成任务草稿{{ inferred.projectId ? ' · ' + names.project(inferred.projectId) : inferred.unitId ? ' · ' + names.unit(inferred.unitId) : '' }}</strong>
        可能调用组织配置的模型，核对后才能派发。
      </div>
      <div class="suggest examples" :class="{ hidden: dismissed || !!prompt.trim() || running }" aria-label="常用问题" role="group">
        <button v-for="example in examples" :key="example"
          type="button" :disabled="asking || running" @click="run(example, true)">{{ example }}<ArrowUpRight :size="12"/></button>
        <button v-if="directory.managedProjects.length && ['auto','agent'].includes(mode)"
          type="button" :disabled="asking || running" @click="converse('绑定例会并开启会后自动处理')">绑定例会并开启会后自动处理<ArrowUpRight :size="12"/></button>
        <TeamPublications ref="publications" :directory="directory" :revision="revision" :project-id="scope.projectId"/>
      </div>
    </div>
    <AgentConversation :actor="actor" ref="agent" :directory="directory" :scope="scope" :can-create="canCreate"
      @device="emit('shortcut',{action:'device'})" @changed="emit('changed')"
      @focus="editor?.focus(); dismissed = !!$event" @personal="offerPersonalDraft(actor,$event)" @busy="running = $event" @open="emit('open',$event)"
      @draft="emit('create',$event,draftScope(directory,$event,scope))" @direct="run($event,true)"/>
    <p v-if="issue" class="team-alert" role="alert">{{ issue }}</p>
    <div v-if="asking && !answer" class="team-box team-empty" role="status">正在查询你有权查看的信息…</div>
    <section v-if="answer" ref="response" class="team-box response" aria-live="polite">
      <header>
        <h2 class="team-heading">{{ question }}</h2>
        <button class="team-icon" title="关闭回答" aria-label="关闭回答" @click="clear"><X :size="17"/></button>
      </header>
      <strong v-if="isReport && !answer.report">{{ reportScope }}</strong>
      <WorkReportCard v-if="answer.report" :actor="actor" :brief="answer" :tenant="directory.tenant.id" @open="emit('open',$event)"/>
      <MeetingAnswer v-else-if="answer.meetings" :actor="actor" :tenant="directory.tenant.id" :result="answer.meetings" :live="desktopRequested"
        @device="emit('shortcut',{action:'device'})" @meetings="emit('shortcut',{action:'meetings'})"/>
      <ProjectAnswer v-else-if="answer.projects" :tenant="directory.tenant.id" :result="answer.projects" :summary="answer.answer"/>
      <TaskSnapshot v-else-if="answer.sources.length" :answer="answer" :person="names.person" @open="emit('open',$event)"/>
      <p v-else>{{ answer.answer }}</p>
      <div v-if="available && mode === 'auto' && !answer.meetings && !answer.projects && !['PROJECT_GUIDE'].includes(answer.filter)">
        <button type="button" class="team-link" @click="converse(question)">交给 Agent 分析</button>
      </div>
      <p v-if="!available && ['GUIDE','ASK_AI'].includes(answer.filter)" class="ux-caption">当前可直接查询或管理会议。若需模型分析，请管理员检查工作台 Agent 的运行状态和团队对话权限。</p>
      <span v-if="!answer.report" class="team-muted">{{ answer.method }} · {{ dateTime(answer.asOf) }}</span>
      <footer>
        <details v-if="answer.sources.length">
          <summary>查看引用任务（{{ answer.sources.length }}）</summary>
          <button v-for="task in answer.sources" :key="task.id" class="team-link" type="button" @click="emit('open', task.id)">
            {{ task.title }} · {{ names.person(task.owner) }}<ChevronRight :size="14"/>
          </button>
        </details>
        <button v-if="isReport && !answer.report" type="button" class="team-link" @click="copyReport">
          <Copy :size="15"/>复制简报
        </button>
        <button v-if="['GUIDE','ASK_AI','PROJECT_GUIDE'].includes(answer.filter)" type="button" class="team-link"
          @click="offerPersonalDraft(actor,question)">转到个人 Agent 处理</button>
        <button v-if="answer.filter === 'GUIDE' || answer.filter === 'ASK_AI'" type="button" class="team-link" @click="run('我有哪些 WeTask 项目',true)">查我的 WeTask 项目</button>
        <button v-if="answer.filter === 'PROJECT_GUIDE'" type="button" class="team-link" @click="run('我有哪些项目',true)">查看我的工作台项目</button>
        <button v-if="answer.filter === 'WETASK_PROJECTS' && directory.managedProjects.length" type="button" class="team-link" @click="emit('shortcut',{action:'connect'})">管理项目连接</button>
        <button v-if="answer.filter === 'FOCUS'" type="button" class="team-link" @click="emit('decisions')">查看待决策事项</button>
        <button v-if="answer.filter === 'DECISION'" type="button" class="team-link" @click="emit('decisions')">查看我的待处理决策</button>
        <button v-if="filterLabels[answer.filter]" class="team-link" @click="emit('drill', answer.filter, answer)">
          查看{{ filterLabels[answer.filter] }}明细<ArrowRight :size="15"/>
        </button>
      </footer>
      <p v-if="copyMessage" class="team-muted" role="status">{{ copyMessage }}</p>
      <textarea v-if="manualText" ref="copyField" class="team-input" :value="manualText" rows="6" readonly aria-label="简报与引用链接" />
    </section>
  </div>
</template>

<style scoped>
form, .suggest, .suggest button, header, footer { display: flex; align-items: center; }
form { padding: 8px 12px 8px 17px; background: linear-gradient(100deg, #f8fbff, #fff 38%); border: 1px solid #c7d7ef; border-radius: 12px; box-shadow: 0 2px 6px #1a52b007; color: #215fc8; gap: 10px; }
form:focus-within { border-color: #6699ed; box-shadow: var(--focus-ring); }
select { background: transparent; border: none; font-weight: 600; }
input { flex: 1; min-width: 0; padding: 5px 8px; outline: 0; font: inherit; border: none; background: transparent; color: #1c2f49; }
input::placeholder { color: #728198; }
.send { background: #215fc8; color: white; display: grid; place-items: center; width: 36px; height: 36px; border: 0; border-radius: 8px; }
.closing { flex:none; border:1px solid #c7d7ef; color:#164f9c; font-size:var(--font-body,14px); font-weight:600; background:#f2f7ff; border-radius:8px; min-height:36px; padding:4px 12px; }
.closing:hover { background:#e4efff; }
.closing:focus-visible { outline:2px solid #215fc8; outline-offset:2px; }
.context { margin:4px 0 0; overflow-wrap:anywhere; }
.send:disabled { background: #e6eefb; color: #6485b8; }
.suggest { flex-wrap: wrap; gap: 4px 18px; padding: 4px 3px 0; color: #556b88; font-size: var(--font-body, 14px); }
.suggest button { gap: 2px; padding: 1px 0; border: 0; background: transparent; font-size: var(--font-body, 14px); min-height: 36px; color: #526b90; }
.suggest button:hover { color: #215fc8; }
/* Suggestions float so leaving the editor cannot move a target between pointerdown and click.
   Pending or unread reports stay in the normal flow and remain accessible at rest. */
.composer { position: relative; }
.examples:not(:has(.shortcut b)) {
  position: absolute; z-index: 5; top: calc(100% + 4px); left: 0; max-width: 100%; box-sizing: border-box;
  background: white; border: 1px solid #dbe5f1; border-radius: 10px; box-shadow: 0 6px 20px #16396912; padding: 4px 12px;
}
.composer:not(:focus-within) .examples:not(:has(.shortcut b)),
.examples.hidden:not(:has(.shortcut b)) { display: none; }
.composer:not(:focus-within) .examples > button:not(.shortcut), .examples.hidden > button:not(.shortcut) { display: none; }
.response { margin-top: 12px; padding: 18px 22px; overflow-wrap: anywhere; }
header, footer { justify-content: space-between; gap: 12px; }
.suggest strong { color: #215fc8; overflow-wrap: anywhere; }
header h2 { min-width: 0; overflow-wrap:anywhere; }
.response p { white-space: pre-wrap; overflow-wrap: anywhere; line-height: 1.9; }
footer { margin-top: 12px; flex-wrap: wrap; align-items: flex-start; border-top: 1px solid #e7ecf4; padding-top: 12px; }
details { flex: 1; min-width: min(100%,180px); }
summary { cursor: pointer; }
details button { display: flex; max-width: 100%; overflow-wrap: anywhere; margin-top: 10px; text-align: left; }
@media(max-width:650px) {
  .closing { padding-inline:7px; }
  .suggest { gap: 8px; }
  .suggest span, .suggest svg, form > svg { display: none; }
  .suggest button { white-space: nowrap; }
  form { padding-inline: 8px; gap: 2px; }
}
</style>
