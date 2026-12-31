<script setup lang="ts">
import DesktopUpdateBadge from "../teamops/DesktopUpdateBadge.vue"
import AccountSettings from '../components/AccountSettings.vue'
import { takePersonalDraft } from '../teamops/agentHandoff'
import PersonalDay from '../teamops/PersonalDay.vue'
import PersonalInbox from '../teamops/PersonalInbox.vue'
import { showInboxKey } from '../teamops/usePersonalWeTask'
import { provideOfficeRooms } from '../stores/officeRooms'
import { get as teamGet, post as teamPost, write as teamWrite } from '../teamops/api'
import { useTaskReturn } from '../teamops/taskReturn'
import { personalPrompt, suggestedMethod, withStages, withMethod, type TaskRef } from '../teamops/personal'
import { canAssist } from '../teamops/personalEvidence'
import type { Playbook } from '../teamops/playbooks'
import type { StagePlan } from '../teamops/stages'
import type { Task, TaskDetail } from '../teamops/types'
import { desktopManagerKey } from '../teamops/desktopScopes'
import { useDraft } from '../composables/useDraft'
import { computed, toRef, defineAsyncComponent, inject, nextTick, onBeforeUnmount, onMounted, provide, reactive, ref, watch } from 'vue'
import { ArrowLeft, CalendarDays, Check, ListChecks, UsersRound, UserRound } from 'lucide-vue-next'
import { Braces, ChevronDown, ChevronRight, ClipboardPaste, Database, Eye, EyeOff, File, FileOutput, FileSpreadsheet, FileText, FolderOpen, Globe2, LayoutGrid, LogOut, MoreHorizontal, Pencil, Plus, Search, Server, Trash2, Upload, Workflow as WorkflowIcon, X } from 'lucide-vue-next'
import ConnectionWorkspace from '../components/ConnectionWorkspace.vue'
import ProjectLibrary from '../components/ProjectLibrary.vue'
import LibraryEntryView from '../components/LibraryEntryView.vue'
import { readableName, type CatalogEntry } from '../domain/resourceCatalog'
import AssistantPanel from '../components/AssistantPanel.vue'
import DailyDesk from '../components/DailyDesk.vue'
import PersonalStart from '../components/PersonalStart.vue'
import { availableMaterials, materialPrompt, type PersonalStartRequest } from '../domain/personalStart'
import BrowserLiveView from '../components/BrowserLiveView.vue'
import AgentWorkOverview from '../components/AgentWorkOverview.vue'
import { activeAgentWorkContext, workStatus, workStatusLabels } from '../domain/agentWork'
import { internalResourceIds } from '../domain/resourceVisibility'
import type { AgentWork } from '../api/client'
import ResourceWorkbench from '../components/ResourceWorkbench.vue'
import { api, type CitationSource, type PasteImportPreview, type Project, type ProjectWorkspace, type WorkflowNode, type WorkspaceFolder, type WorkspaceResource, type WorkspaceRootKind } from '../api/client'
import { buildDatabaseJdbcUrl, defaultDatabasePort, parseDatabaseConnection, type DatabaseSourceType } from '../domain/databaseConnection'
import { MAX_UPLOAD_FILES, formatUploadSize, MAX_UPLOAD_FILE_BYTES, MAX_UPLOAD_SELECTION_BYTES, uploadSelectionError } from '../domain/fileUpload'
import { sourceDropAccepts } from '../domain/sourceDrop'
import DataView from './DataView.vue'
import { useProjectsStore } from '../stores/projects'
import { useAssistantStore } from '../stores/assistant'
import { ElMessage, ElMessageBox } from 'element-plus'
import { workSharing, type WorkShareState, type WorkShareLink } from '../api/workSharing'

type Tab = { id: string; title: string; kind: 'home' | 'data' | 'resource' | 'connections' | 'library' | 'browser'; taskId?: string; entry?: CatalogEntry; resource?: WorkspaceResource }
type UiRoot = 'DATA' | 'KNOWLEDGE' | 'OUTPUT'
type SourceFilter = 'ALL' | 'FILE' | 'DATABASE' | 'API' | 'WEB' | 'OUTPUT'
type PasteFormat = 'AUTO' | 'CSV' | 'TSV' | 'MARKDOWN_TABLE' | 'JSON' | 'TEXT'
const props = defineProps<{ project: Project | null; loading: boolean; error: string; account: string; admin?: boolean }>()
const accountSettingsOpen = ref(false)
const emit = defineEmits<{ logout: [] }>()
const openDesktop = inject(desktopManagerKey)!
const projectStore = useProjectsStore()
const works = ref<AgentWork[]>([]), selectedWorkId = ref('')
const sharedLinks = ref<WorkShareLink[]>([]), sharedState = ref<WorkShareState | null>(null)
const sharedSelection = ref<string | null>(null), sharedSourceId = ref('')
const sharedRouteLoading = ref(window.location.hash.startsWith('#/work-share'))
// A personal space is a storage destination. Only explicit navigation opens the project editor.
const projectOpen = ref(false)
const sharedActive = computed(() => !!sharedSelection.value)
const OfficeCollaboration = defineAsyncComponent(() => import('../components/OfficeCollaboration.vue'))
const officeRooms = provideOfficeRooms(() => sharedActive.value || sharedRouteLoading.value ? '' : props.account,
  () => props.project?.id)
const officeTarget = officeRooms.target
function closeOffice(refresh: boolean) {
  officeRooms.dismiss()
  if (refresh && props.project) void refreshLibrary()
}
const currentProjectName = computed(() => sharedActive.value ? sharedState.value?.project.name ?? '共享项目' : props.project?.name)
const sharedProjects = computed(() => [...new Map(sharedLinks.value.map(s => [s.projectId, { ...s, flowCount: sharedLinks.value.filter(f => f.projectId === s.projectId).length }])).values()])
const receivedProjects = computed(() => sharedProjects.value.filter(s => s.permission !== 'OWNER' && !projectStore.projects.some(p => p.id === s.projectId)))
function sharedLabel(item?:WorkShareLink){return item?.permission==='OWNER'?'我共享':item?.sharedBy?`${item.sharedBy}共享`:'共享给我'}
const currentSharedLabel = computed(() => sharedLabel(sharedLinks.value.find(s => s.id === sharedSelection.value)))
const sharedFlows = computed(() => sharedLinks.value.filter(f => f.projectId === (sharedState.value?.project.id ?? props.project?.id) && (sharedActive.value || f.permission !== 'OWNER')))
const showPersonalWork = computed(() => !sharedActive.value)
const sharedResources = computed(() => {
  const state = sharedState.value
  if (!state) return []
  const internal = internalResourceIds(state.fixed.artifacts?.map(a => a.resourceId) ?? [], [state.work])
  for (const run of state.fixed.runs) for (const stage of run.businessStages ?? []) for (const output of stage.outputs) if (output.role === 'INTERNAL') internal.add(output.resourceId)
  const current = new Set(state.work.stages.flatMap(stage => [...stage.inputs, ...stage.outputs]).map(r => r.resourceId))
  return state.resources.filter(r => current.has(r.id) && !internal.has(r.id))
})
const sharedSource = computed(() => sharedState.value?.resources.find(r => r.id === sharedSourceId.value))
let sharedRouteGeneration = 0, sharedTimer: ReturnType<typeof setTimeout> | undefined
function openTeam(destination: string = '/team') {
  if (openingDraft.value || startingAgentWork.value || uploadingFiles.value) {
    notice.value = '正在准备工作，请稍后再切换工作台'
    return
  }
  if (assistant.canInterrupt) {
    notice.value = '请先完成或中止当前任务，再切换工作台'
    return
  }
  window.location.hash = destination
}
function openSharedFlow(id: string) {
  if (assistant.canInterrupt) { notice.value = '请先完成或中止当前任务，再切换工作'; return }
  projectManagerOpen.value = false
  if (sharedSelection.value === id) { sharedSourceId.value = ''; activeTabId.value = 'home'; navigationOpen.value = false; return }
  window.location.hash = `/work-share/${id}`
}
function leaveSharedWork() {
  sharedRouteGeneration++; clearTimeout(sharedTimer); sharedSelection.value = null; sharedState.value = null; sharedSourceId.value = ''
  sharedRouteLoading.value = false
  if (window.location.hash.startsWith('#/work-share')) history.replaceState(null, '', `${location.pathname}${location.search}#/`)
  if (props.project) void loadWorkspace()
}
async function refreshSharedState() {
  clearTimeout(sharedTimer)
  const id = sharedSelection.value, version = sharedRouteGeneration
  if (!id) return
  try {
    const state = await workSharing.state(id)
    if (version === sharedRouteGeneration) { sharedState.value = state; notice.value = '' }
  } catch (e) { if (version === sharedRouteGeneration) notice.value = e instanceof Error ? e.message : '共享工作同步失败' }
  finally { if (version === sharedRouteGeneration) sharedTimer = setTimeout(refreshSharedState, 2500) }
}
async function syncSharedRoute() {
  const parts = window.location.hash.split('/'); const version = ++sharedRouteGeneration
  clearTimeout(sharedTimer)
  if (parts[1] !== 'work-share') { sharedRouteLoading.value = false; sharedSelection.value = null; sharedState.value = null; sharedSourceId.value = ''; return }
  if (assistant.canInterrupt) { notice.value = '请先完成或中止当前任务，再切换工作'; return }
  sharedRouteLoading.value = true
  try {
    const state = await workSharing.state(parts[2])
    if (version !== sharedRouteGeneration) return
    sharedLinks.value = await workSharing.list()
    if (version !== sharedRouteGeneration) return
    sharedState.value = state; sharedSelection.value = state.id
    sharedSourceId.value = ''; activeTabId.value = 'home'; assistant.open = true; focusMode.value = false
    projectManagerOpen.value = false; navigationOpen.value = false
    sharedTimer = setTimeout(refreshSharedState, 2500)
  } catch (e) { if (version === sharedRouteGeneration) { leaveSharedWork(); notice.value = `无法打开该共享工作，已返回你的工作台。${e instanceof Error ? e.message : ''}` } }
  finally { if (version === sharedRouteGeneration) sharedRouteLoading.value = false }
}
function showSharedSource(id: string) { sharedSourceId.value = id; navigationOpen.value = false }
const focusMode = ref(false), navigationOpen = ref(false)
const bulkMode = ref(false), selectedResources = ref<string[]>([]), deletingResources = ref(false)
const bulkMoving = ref(false), movingBusy = ref(false)
async function confirmAction(message: string) {
  try { await ElMessageBox.confirm(message, '确认操作', { confirmButtonText: '确认执行', cancelButtonText: '取消', type: 'warning', distinguishCancelAndClose: true }); return true } catch { return false }
}
function chooseResource(resource: WorkspaceResource) {
  if (!bulkMode.value) return openResource(resource)
  selectedResources.value = selectedResources.value.includes(resource.id) ? selectedResources.value.filter(id => id !== resource.id) : [...selectedResources.value, resource.id]
}
async function deleteSelectedResources() {
  if (deletingResources.value) return
  const selected = (workspace.value?.resources ?? []).filter(r => selectedResources.value.includes(r.id))
  if (!selected.length) return
  const references = works.value.filter(w => w.stages.some(s => [...s.inputs, ...s.outputs].some(r => selectedResources.value.includes(r.resourceId))))
  if (!await confirmAction(`删除以下 ${selected.length} 项及其历史版本？此操作不可撤销。\n${selected.map(r => `${r.name}（第 ${r.currentVersion} 版）`).join('\n')}\n受影响工作：${references.map(w => w.goal).join('、') || '未发现已登记引用'}\n逐项执行，失败项会保留并列出。`)) return
  deletingResources.value = true
  const failures: string[] = [], removed: string[] = []
  try {
    await loadWorkspace()
    for (const resource of selected) {
      const current = workspace.value?.resources.find(r => r.id === resource.id)
      if (!current || current.currentVersion !== resource.currentVersion) { failures.push(`${resource.name}：版本或状态已变化，请重新选择`); continue }
      try { await removeResource(resource); removed.push(resource.id) }
      catch (e) { failures.push(`${resource.name}：${e instanceof Error ? e.message : '删除失败'}`) }
    }
    selectedResources.value = selectedResources.value.filter(id => !removed.includes(id))
    await loadWorkspace()
    notice.value = `已删除 ${removed.length} 项。${failures.length ? `未删除 ${failures.length} 项：${failures.join('；')}` : '全部完成。'}`
  } finally { deletingResources.value = false }
}
async function selectWork(id: string) {
  if (!props.project) return
  const projectId = props.project.id
  if (assistant.canInterrupt && assistant.sessionId !== id) { notice.value = '请先完成或停止当前助手任务，再切换工作'; return }
  try {
    leaveSharedWork()
    await assistant.ensureSession(props.project.id)
    await assistant.switchSession(id)
    if (props.project?.id !== projectId) return
    if (assistant.sessionId !== id) throw new Error('工作对话未能打开，请重试')
    selectedWorkId.value = id; activeTabId.value = 'home'; navigationOpen.value = false
    assistant.setWorkbenchContext('work', works.value.find(w => w.sessionId === id)?.goal ?? '当前工作')
  } catch (e) { notice.value = e instanceof Error ? e.message : '工作未能打开' }
}
const startingAgentWork = ref(false)
async function startAgentWork() {
  if (!props.project || assistant.canInterrupt || startingAgentWork.value) return
  const projectId = props.project.id
  startingAgentWork.value = true
  try {
    leaveSharedWork()
    await assistant.createNewSession(projectId)
    if (props.project?.id !== projectId) return
    selectedWorkId.value = assistant.sessionId
    assistant.open = true; activeTabId.value = 'home'
    assistant.setWorkbenchContext('project-home', props.project.name)
    await nextTick()
    window.dispatchEvent(new Event('finflow:focus-agent-input'))
  } catch (e) { notice.value = e instanceof Error ? e.message : '工作未能创建' }
  finally { startingAgentWork.value = false }
}
const assistant = useAssistantStore()
// Drafts must follow session changes even while the home page has no AssistantPanel.
useDraft(() => `assistant:${assistant.sessionProjectId}:${assistant.sessionId}`, toRef(assistant, 'input'))
const activeAgentWork = computed(() => activeAgentWorkContext(assistant))
const canvasWorkId = computed(() => {
  const active = activeAgentWork.value
  // Never fall back to the previous project's work while the live context is changing.
  if (active && !sharedActive.value) return active.sessionId
  if (selectedWorkId.value) return selectedWorkId.value
  // Align the canvas with the conversation restored for this personal project.
  if (!sharedActive.value && assistant.sessionProjectId === props.project?.id &&
      (assistant.input || works.value.some(work => work.sessionId === assistant.sessionId))) return assistant.sessionId
  return ''
})
const workflowOptions = computed(() => [
  ...(showPersonalWork.value ? works.value.map(work => ({
    key: 'work:' + work.sessionId, title: work.title || work.stages.at(-1)?.title || '未命名工作',
    status: workStatusLabels[workStatus(work)] ?? work.status,
  })) : []),
  ...sharedFlows.value.map(flow => ({ key: 'share:' + flow.id, title: flow.title + ' · ' + sharedLabel(flow), status: '' })),
])
const workflowKey = computed(() => {
  if (sharedSourceId.value || activeTabId.value !== 'home') return ''
  if (sharedActive.value) return 'share:' + sharedSelection.value
  const id = canvasWorkId.value || works.value[0]?.sessionId
  return works.value.some(work => work.sessionId === id) ? 'work:' + id : ''
})
const currentWorkflow = computed(() => workflowOptions.value.find(option => option.key === workflowKey.value))
const pickerPlaceholder = computed(() => workflowOptions.value.length ? '选择工作流' : loadingWorkspace.value || sharedRouteLoading.value ? '加载中…' : '暂无工作流')
function chooseWorkflow(event: Event) {
  const select = event.currentTarget as HTMLSelectElement
  const key = select.value
  select.value = workflowKey.value
  if (key.startsWith('share:')) openSharedFlow(key.slice(6))
  else if (key.startsWith('work:')) void selectWork(key.slice(5))
}
const SIDEBAR_WIDTH_KEY = 'finflow:resource-sidebar-width'
const sidebarWidth = ref(288), resizingSidebar = ref(false)
let sidebarOrigin = 0
const workspace = ref<ProjectWorkspace | null>(null), search = ref(''), notice = ref(''), loadingWorkspace = ref(false)
const sourceFilter = ref<SourceFilter>('ALL'), sourceDropActive = ref(false)
const showInternalFiles = ref(false)
const libraryRef = ref<InstanceType<typeof ProjectLibrary>>()
function openLibraryEntry(entry:CatalogEntry){ openTab({id:`library-${entry.key}`,title:entry.title,kind:'library',entry}); navigationOpen.value=false }
function refreshOpenCatalogEntries(entries:CatalogEntry[]){for(const tab of tabs.value){if(!tab.entry)continue;const current=entries.find(e=>e.key===tab.entry?.key);if(current){tab.entry=current;tab.title=current.title}}}
function openConnections(){ openTab({id:'connections',title:'外部连接',kind:'connections'}); navigationOpen.value=false }
function addConnection(kind: 'database' | 'api') { openAdd('DATA'); chooseAdd(kind) }
async function refreshLibrary(){await loadWorkspace();await libraryRef.value?.refresh()}
const internalFiles = computed(() => internalResourceIds(workspace.value?.internalResourceIds, works.value))
const inbox = ref<InstanceType<typeof PersonalInbox>>()
provide(showInboxKey, () => inbox.value?.show())
const calendarAvailable = computed(() => !!props.account && props.account.toLowerCase() !== 'default' && !sharedActive.value && !sharedRouteLoading.value)
const inboxCount = ref<number | null>(0)
const inboxHint = ref('')
const weTaskInbox = ref(false)
// Project auto-draft permissions must remain manageable even before the first assignment.
const hasTeams = ref(false)
const inboxVisible = computed(() => inboxCount.value !== 0 || weTaskInbox.value || hasTeams.value)
const inboxLabel = computed(() => weTaskInbox.value ? '我的待办' : inboxCount.value == null ? '待办重试' : '团队待办')
const inboxDescription = computed(() => inboxCount.value == null ? '暂时无法获取待办，点击重试'
  : ['共 ' + inboxCount.value + ' 项', inboxHint.value].filter(Boolean).join('，'))
function updateInbox(count: number | null, hint: string, weTask = false, member = false) {
  inboxCount.value = count
  inboxHint.value = hint
  weTaskInbox.value = weTask
  hasTeams.value = member
}
watch([sharedActive, sharedRouteLoading, () => props.account], () => updateInbox(0, ''))
const personalOutputs = computed(() => (workspace.value?.resources ?? []).filter(resource =>
  resource.projectId === props.project?.id && resource.group === 'OUTPUT' && !internalFiles.value.has(resource.id)))
const { related, save: saveTaskReturn, returnToTask } = useTaskReturn(() => {
  if (!hasTeams.value || sharedActive.value || sharedRouteLoading.value || !props.account || !assistant.sessionId
    || !props.project || assistant.sessionProjectId !== props.project.id) return
  return { actor: props.account, projectId: props.project.id, sessionId: assistant.sessionId }
}, {
  read: scope => teamGet('', '/inbox/draft-link', scope),
  save: command => teamPost('', '/inbox/draft-link', command),
  open: target => inbox.value?.inspect(target),
  warn: text => ElMessage.warning(text),
})
const handoff = ref<{ target: TaskRef; version: number; prompt: string; projectId: string
  previous?: PersonalWork; looking?:boolean
  plan?: StagePlan; method?: Playbook; includePlan?: boolean; includeMethod?: boolean; issue?: string }>()
const handoffError = ref('')
let disposed = false
type PersonalWork = {projectId:string;sessionId:string}
function lastWork(target:TaskRef) {
  return teamGet<PersonalWork|undefined>('', '/inbox/draft-link/latest', {tenantId:target.tenantId,id:target.id})
}
async function continueWork() {
  const draft=handoff.value
  if (!draft?.previous || startingAgentWork.value || assistant.canInterrupt) return
  startingAgentWork.value=true
  handoffError.value=''
  const intended=draft.previous
  const current=()=>!disposed && handoff.value===draft && !sharedActive.value && !assistant.canInterrupt
  try {
    const previous=await lastWork(draft.target)
    if (!current()) return
    if (!previous || previous.projectId!==intended.projectId || previous.sessionId!==intended.sessionId) {
      draft.previous=previous
      throw new Error('任务关联已有变化，请核对后重新选择。')
    }
    const {projectId,sessionId}=previous
    const project=projectStore.projects.find(p=>p.id===projectId)
    if (!project) throw new Error('个人项目不可用，请刷新后再试。')
    if (props.project?.id!==projectId) selectProject(project)
    await nextTick()
    if (!current() || props.project?.id!==projectId) return
    await assistant.ensureSession(projectId)
    if (!current() || props.project?.id!==projectId) return
    if (!assistant.sessions.some(s=>s.id===sessionId)) {
      const sessions=(await api.listAssistantSessions()).filter(s=>s.projectId===projectId)
      if (!current() || props.project?.id!==projectId) return
      assistant.sessions=sessions
    }
    await assistant.switchSession(sessionId)
    if (!current() || props.project?.id!==projectId) return
    if (assistant.sessionId!==sessionId || assistant.sessionProjectId!==projectId)
      throw new Error('原对话暂时不可用，请刷新后再试。')
    projectOpen.value = true
    selectedWorkId.value=sessionId
    activeTabId.value='home'
    assistant.setWorkbenchContext('project-home',project.name)
    assistant.open=true
    focusMode.value=projectManagerOpen.value=navigationOpen.value=false
    handoff.value=undefined
    inbox.value?.close()
    await nextTick()
    window.dispatchEvent(new Event('finflow:focus-agent-input'))
  } catch (error) {
    if (handoff.value===draft) handoffError.value=(error as Error).message
  } finally { startingAgentWork.value=false }
}
function suggestWork(target: TaskRef, task: Task) {
  handoffError.value = ''
  handoff.value = { target, version: task.version, prompt: personalPrompt(task), projectId: props.project?.id || '' }
  const draft = handoff.value
  const original=draft.prompt
  draft.looking=true
  void lastWork(target).then(previous=>{draft.previous=previous})
    .catch(()=>{draft.issue='未能确认上次工作。可以重试或另建个人草稿。'})
    .finally(()=>{draft.looking=false})
  const unavailable = () => { draft.issue = '部分项目参考资料不可用。仍可使用任务和验收标准。' }
  void teamGet<StagePlan>(target.tenantId, '/tasks/' + encodeURIComponent(target.id) + '/stages').then(plan => {
    if (plan.taskVersion !== draft.version || !plan.stages.length || handoff.value!==draft) return
    draft.plan = plan
    // Do not append anything after the author starts editing or preparing a session.
    if (!startingAgentWork.value && draft.prompt===original && original.length+1+withStages(plan).length<=12000)
      addReference('plan')
  }).catch(unavailable)
  if (task.projectId) void teamGet<{ items: Playbook[] }>(target.tenantId, '/playbooks',
    { projectId: task.projectId, view: 'LIBRARY', page: 1 }).then(result => {
      draft.method = suggestedMethod(task, result.items)
    }).catch(unavailable)
}
function addReference(kind: 'plan' | 'method') {
  const draft = handoff.value
  if (!draft || startingAgentWork.value) return
  try {
    const extra = kind === 'plan' ? withStages(draft.plan!) : withMethod(draft.method!)
    if (kind==='plan' && draft.includePlan) {
      const section='\n'+extra
      if (!draft.prompt.includes(section)) throw new Error('阶段内容已经编辑过，请直接在草稿中修改，以免覆盖你的文字。')
      draft.prompt = draft.prompt.replace(section,'')
      draft.includePlan=false
      handoffError.value=''
      return
    }
    const next = draft.prompt + '\n' + extra
    if (next.length > 12000) throw new Error('加入后超过 12000 字，请精简草稿。')
    draft.prompt = next
    if (kind === 'plan') draft.includePlan = true
    else draft.includeMethod = true
    handoffError.value = ''
  } catch (e) { handoffError.value = (e as Error).message }
}
async function prepareWork() {
  const draft = handoff.value
  if (!draft || startingAgentWork.value) return
  startingAgentWork.value = true
  handoffError.value = ''
  try {
    const { target } = draft
    const { task } = await teamGet<TaskDetail>(target.tenantId, '/tasks/' + encodeURIComponent(target.id))
    if (disposed || handoff.value !== draft) return
    if (task.version !== draft.version || !canAssist(task, props.account)) throw new Error('团队任务已变化，请关闭草稿并重新查看任务。')
    if (sharedActive.value || assistant.canInterrupt || props.loading || (props.project?.id || '') !== draft.projectId) {
      throw new Error('请先完成当前工作，确认个人项目后再试。')
    }
    if (draft.includePlan && draft.plan) {
      const plan = await teamGet<StagePlan>(target.tenantId, '/tasks/' + encodeURIComponent(target.id) + '/stages')
      if (plan.taskVersion !== draft.version || plan.version !== draft.plan.version)
        throw new Error('阶段已更新，请重新核对后再准备草稿。')
    }
    if (draft.includeMethod && draft.method) {
      const current = await teamWrite<Playbook>(target.tenantId, '/playbooks/' + encodeURIComponent(draft.method.id) + '/actions',
        { action: 'AGENT', version: draft.method.version, reason: '', confirmed: true })
      if (current.state !== 'PUBLISHED' || current.version !== draft.method.version || current.projectId !== task.projectId)
        throw new Error('项目方法已下架或已更新，请重新核对。')
    }
    if (disposed || handoff.value !== draft || sharedActive.value || assistant.canInterrupt
      || (props.project?.id || '') !== draft.projectId) return
    // An account with no projects can start here directly. The dialog names the new project.
    const project = props.project ?? await projectStore.ensurePersonalSpace()
    await nextTick()
    if (disposed || props.project?.id !== project.id || sharedActive.value) return
    const id = await assistant.createNewSession(project.id)
    if (disposed) return
    if (!id || assistant.sessionId !== id || assistant.sessionProjectId !== project.id || assistant.canInterrupt ||
        props.project?.id !== project.id || assistant.input || sharedActive.value) throw new Error('无法打开空白对话，原内容已保留。请重试。')
    projectOpen.value = true
    saveTaskReturn({ actor: props.account, projectId: project.id, sessionId: id }, target, draft.version)
    selectedWorkId.value = id
    activeTabId.value = 'home'
    assistant.setWorkbenchContext('project-home', project.name)
    assistant.openWithSuggestion(draft.prompt.trim())
    focusMode.value = projectManagerOpen.value = navigationOpen.value = false
    handoff.value = undefined
    inbox.value?.close()
    await nextTick()
    window.dispatchEvent(new Event('finflow:focus-agent-input'))
  } catch (e) { handoffError.value = e instanceof Error ? e.message : '个人草稿创建失败' }
  finally { startingAgentWork.value = false }
}
watch(() => props.project?.id, () => { showInternalFiles.value = false })
watch(showInternalFiles, () => { selectedResources.value = [] })
const projectManagerOpen = ref(false), projectFormOpen = ref(false), editingProjectId = ref(''), projectName = ref(''), projectDescription = ref(''), savingProject = ref(false)
const firstGoal = defineModel<string>('personalGoal',{default:''})
const landing = computed(() => (!projectOpen.value || !props.project) && !sharedActive.value && !sharedRouteLoading.value)
const tabBar=computed(()=>!sharedActive.value && !landing.value &&
  (tabs.value.length>1 || calendarAvailable.value || inboxVisible.value || !!related.value))
const fromTeam = ref(takePersonalDraft(props.account))
const draftReview = ref(!!fromTeam.value)
async function openPersonalDraft() {
  if (!fromTeam.value.trim()) return
  await preparePersonal({goal:fromTeam.value.trim()},true)
  if (assistant.input === fromTeam.value.trim() && !personalIssue.value) draftReview.value = false
}
const openingDraft = ref(false), personalIssue = ref('')
const daily=ref<InstanceType<typeof DailyDesk>>()
async function dailyProject() {
  if (disposed || sharedActive.value || sharedRouteLoading.value || props.loading || props.error || openingDraft.value)
    throw new Error('请先返回个人项目')
  openingDraft.value=true
  try {
    const target=props.project ?? await projectStore.ensurePersonalSpace()
    await nextTick()
    if (disposed || props.project?.id!==target.id || sharedActive.value) throw new Error('项目已切换，请重新核对')
    projectManagerOpen.value=navigationOpen.value=focusMode.value=false
    return target
  } finally { openingDraft.value=false }
}
const hasPersonalDraft = computed(() => assistant.sessionProjectId === props.project?.id && !!assistant.input.trim())
const starterMaterials = computed(() => availableMaterials(props.project?.id ?? '', workspace.value?.resources ?? [], internalFiles.value, true))

async function preparePersonal({ goal, resource, files }: PersonalStartRequest, independent=false) {
  if (openingDraft.value || sharedActive.value || sharedRouteLoading.value || props.loading || props.error) return
  if (assistant.canInterrupt || startingAgentWork.value) {
    personalIssue.value = '请等当前工作完成，再开始下一项。'
    return
  }
  personalIssue.value = files ? uploadSelectionError(files) : ''
  if (personalIssue.value) return
  openingDraft.value = true
  const fromHome = landing.value
  const session = assistant.sessionId
  const draft = assistant.input
  try {
    const project = props.project ?? await projectStore.ensurePersonalSpace()
    await nextTick()
    const left = () => disposed || sharedActive.value || sharedRouteLoading.value || props.project?.id !== project.id
    if (left()) return
    let text = goal ?? ''
    if (resource) {
      const fresh = await api.getProjectWorkspace(project.id)
      if (left()) return
      const retry = resource.status === 'FAILED'
      const available = availableMaterials(project.id, fresh.resources, internalResourceIds(fresh.internalResourceIds, works.value), retry)
      if (!available.some(file => file.id === resource.id && file.resourceType === resource.resourceType &&
          file.currentVersion === resource.currentVersion && file.name === resource.name && file.status === resource.status)) {
        void loadWorkspace()
        throw new Error('资料已变化，请从最新列表重新选择。')
      }
      if (retry) {
        await api.reparseFile(resource.id, resource.currentVersion)
        if (!left()) await loadWorkspace(project.id)
        return
      }
      text = materialPrompt(resource, draft)
      if (text.length > 60000) throw new Error('加入资料后超过了字数限制，请先精简草稿。')
    }

    const ready = () => !left() && !assistant.canInterrupt && assistant.sessionProjectId === project.id && !!assistant.sessionId
    const fresh = fromHome || independent
    if (!fresh) {
      await assistant.ensureSession(project.id)
      if (!ready() || (session && session !== assistant.sessionId)) throw new Error('对话已切换，请重新核对后再试。')
    }
    if (fresh || (text && !assistant.input && (assistant.history.length || assistant.currentRequest || related.value))) {
      const id = await assistant.createNewSession(project.id)
      if (!id || id !== assistant.sessionId || !ready()) throw new Error('新对话未能打开，请重试。')
    }
    if (text && (resource ? assistant.input !== draft : assistant.input)) throw new Error('草稿有变化，请核对后重试。')
    projectOpen.value = true
    activeTabId.value = 'home'
    selectedWorkId.value = assistant.sessionId
    if (text) {
      assistant.setWorkbenchContext('project-home', project.name)
      assistant.openWithSuggestion(text, resource
        ? { type: resource.resourceType, resourceId: resource.id, range: [resource.name] } : undefined)
    }
    if (!independent && !resource) firstGoal.value = ''
    projectManagerOpen.value = navigationOpen.value = focusMode.value = false
    if (files) {
      assistant.open = false
      await uploadFiles(files, true)
    } else {
      assistant.open = true
      await nextTick()
      if (!left()) window.dispatchEvent(new Event('finflow:focus-agent-input'))
    }
  } catch (e) {
    if (!disposed) personalIssue.value = e instanceof Error ? e.message : '准备失败，请重试。'
  } finally { openingDraft.value = false }
}
const folderFormOpen = ref(false), folderEditingId = ref(''), folderName = ref(''), folderRoot = ref<WorkspaceRootKind>('FILES'), folderParentId = ref<string | undefined>()
const movingResource = ref<WorkspaceResource | null>(null), targetFolderId = ref('')
const expandedRoots = ref<Record<UiRoot, boolean>>({ DATA: true, KNOWLEDGE: true, OUTPUT: true })
const expandedBuckets = ref<Record<string, boolean>>({ connections: true, urls: true, uploaded: false, extracts: false, knowledge: true, outputs: true })
const tabs = ref<Tab[]>([{ id: 'home', title: '我的工作', kind: 'home' }]), activeTabId = ref('home')
const uploadInput = ref<HTMLInputElement | null>(null)
const addPanelOpen = ref(false), addPanelMode = ref<'choose' | 'connection' | 'url' | 'paste'>('choose'), addTargetRoot = ref<UiRoot>('DATA'), addTargetFolderId = ref<string | undefined>(), addTargetBucket = ref('')
const uploadAccept = ref(''), savingContent = ref(false)
const uploadingFiles = ref(false)
const connectionForm = reactive({ name: '', sourceType: 'POSTGRESQL', connectionText: '', jdbcUrl: 'jdbc:postgresql://localhost:5432/database', host: 'localhost', port: '5432', database: 'database', parameters: '', username: '', password: '', format: 'json' })
const connectionRecognition = ref('')
const connectionError = ref('')
const connectionPasswordVisible = ref(false)
const urlForm = reactive({ name: '', url: 'https://' })
const pasteForm = reactive<{ name: string; sourceAgent: string; sourceQuestion: string; format: PasteFormat; content: string }>({ name: '', sourceAgent: '', sourceQuestion: '', format: 'AUTO', content: '' })
const pastePreview = ref<PasteImportPreview | null>(null), pasteError = ref('')
const groups = [
  { id: 'DATA', label: '数据', icon: Database },
  { id: 'KNOWLEDGE', label: '资料', icon: FileText },
  { id: 'OUTPUT', label: '输出件', icon: FileOutput },
] as const
const treeRoots: Array<{ id: UiRoot; label: string; icon: unknown; storageRoot: WorkspaceRootKind }> = [
  { id: 'DATA', label: '数据', icon: Database, storageRoot: 'FILES' },
  { id: 'KNOWLEDGE', label: '资料', icon: FileText, storageRoot: 'FILES' },
  { id: 'OUTPUT', label: '输出件', icon: FileOutput, storageRoot: 'OUTPUTS' },
]
const activeTab = computed(() => tabs.value.find(tab => tab.id === activeTabId.value) ?? tabs.value[0])

const openWebTabs = computed(() => tabs.value.filter(tab => tab.kind === 'resource' && tab.resource?.resourceType === 'WEB_URL'))
const filteredResources = computed(() => {
  const keyword = search.value.trim().toLocaleLowerCase()
  return (workspace.value?.resources ?? []).filter(item => !keyword || `${item.name} ${resourceLocator(item)} ${shortResourceId(item.id)}`.toLocaleLowerCase().includes(keyword))
})
const sourceFilters: Array<{ id: SourceFilter; label: string }> = [
  { id: 'ALL', label: '全部' },
  { id: 'FILE', label: '文件' },
  { id: 'DATABASE', label: '数据库' },
  { id: 'API', label: 'API' },
  { id: 'WEB', label: '网页' },
  { id: 'OUTPUT', label: '成果' },
]
const sourceResources = computed(() => filteredResources.value
  .filter(item => showInternalFiles.value || !internalFiles.value.has(item.id))
  .filter(item => sourceFilter.value === 'ALL'
    || (sourceFilter.value === 'FILE' && ['DATA_FILE', 'DATASET', 'OFFICE_FILE', 'KNOWLEDGE_FILE'].includes(item.resourceType))
    || (sourceFilter.value === 'DATABASE' && item.resourceType === 'DATABASE_CONNECTION')
    || (sourceFilter.value === 'API' && item.resourceType === 'API_CONNECTION')
    || (sourceFilter.value === 'WEB' && item.resourceType === 'WEB_URL')
    || (sourceFilter.value === 'OUTPUT' && (item.resourceType === 'DELIVERABLE' || works.value.some(w => w.stages.some(s => s.outputs.some(o => o.resourceId === item.id))))))
  .sort((left, right) => new Date(right.updatedAt).getTime() - new Date(left.updatedAt).getTime()))

function sidebarMaximum() {
  const assistantWidth = assistant.open && window.innerWidth > 980 ? (window.innerWidth > 1240 ? 430 : 400) : 0
  const contextWidth = !assistant.open && window.innerWidth > 1180 ? 230 : 0
  return Math.max(240, Math.min(440, window.innerWidth - assistantWidth - contextWidth - 500))
}
function clampSidebarWidth(value: number) { return Math.round(Math.min(sidebarMaximum(), Math.max(220, value))) }
function rememberSidebarWidth() {
  try { window.localStorage.setItem(SIDEBAR_WIDTH_KEY, String(sidebarWidth.value)) } catch { /* Browser storage may be unavailable. */ }
}
function resizeSidebar(value: number, remember = true) {
  sidebarWidth.value = clampSidebarWidth(value)
  if (remember) rememberSidebarWidth()
}
function startSidebarResize(event: PointerEvent) {
  if (window.innerWidth <= 780) return
  sidebarOrigin = (event.currentTarget as HTMLElement).parentElement?.getBoundingClientRect().left ?? 0
  resizingSidebar.value = true
  document.body.classList.add('resizing-workbench-sidebar')
  window.addEventListener('pointermove', moveSidebarResize)
  window.addEventListener('pointerup', stopSidebarResize, { once: true })
  event.preventDefault()
}
function moveSidebarResize(event: PointerEvent) { if (resizingSidebar.value) resizeSidebar(event.clientX - sidebarOrigin, false) }
function stopSidebarResize() {
  if (!resizingSidebar.value) return
  resizingSidebar.value = false
  document.body.classList.remove('resizing-workbench-sidebar')
  window.removeEventListener('pointermove', moveSidebarResize)
  rememberSidebarWidth()
}
function resetSidebarWidth() { resizeSidebar(288) }
function restoreSidebarWidth() {
  let saved = 288
  try { saved = Number(window.localStorage.getItem(SIDEBAR_WIDTH_KEY)) || 288 } catch { /* Use the default width. */ }
  resizeSidebar(saved, false)
}

let workspaceLoadSequence = 0
async function loadWorkspace(expectedProjectId = props.project?.id) {
  if (!expectedProjectId || props.project?.id !== expectedProjectId) return
  const projectId = expectedProjectId
  const sequence = ++workspaceLoadSequence
  loadingWorkspace.value = true
  try {
    const result = await api.getProjectWorkspace(projectId)
    const refreshedWorks = await api.listWorks(projectId)
    if (sequence !== workspaceLoadSequence || projectId !== props.project?.id
        || result.project.id !== projectId) return
    workspace.value = result
    works.value = refreshedWorks
    tabs.value.forEach(tab => {
      if (tab.resource) {
        tab.resource = workspace.value?.resources.find(item => item.id === tab.resource?.id) ?? tab.resource
        tab.title = resourceTabTitle(tab.resource)
      }
    })
  }
  catch (reason) {
    if (sequence === workspaceLoadSequence && projectId === props.project?.id) {
      notice.value = reason instanceof Error ? reason.message : '项目内容没有加载'
    }
  }
  finally { if (sequence === workspaceLoadSequence) loadingWorkspace.value = false }
}
function resources(group: string) { return filteredResources.value.filter(item => item.group === group) }
function rootResources(root: UiRoot) { return filteredResources.value.filter(item => item.group === root) }
function rootLooseResources(root: UiRoot) { return rootResources(root).filter(item => !item.folderId) }
function rootBuckets(root: UiRoot) {
  const loose = rootLooseResources(root)
  if (root === 'DATA') return [
    { id: 'connections', label: '数据库与数据服务', items: loose.filter(item => ['DATABASE_CONNECTION', 'API_CONNECTION'].includes(item.resourceType)) },
    { id: 'uploaded', label: '文件数据', items: loose.filter(item => item.resourceType === 'DATA_FILE') },
    { id: 'extracts', label: '数据采集结果', items: loose.filter(item => item.resourceType === 'DATASET') },
  ]
  if (root === 'KNOWLEDGE') return [
    { id: 'urls', label: '网站地址', items: loose.filter(item => item.resourceType === 'WEB_URL') },
    { id: 'knowledge', label: '文件资料', items: loose.filter(item => item.resourceType !== 'WEB_URL') },
  ]
  if (root === 'OUTPUT' && loose.length > 0) return [{ id: 'outputs', label: '全部成果', items: loose }]
  return []
}
function foldersForRoot(root: UiRoot) {
  const resources = rootResources(root)
  const folders = workspace.value?.folders ?? []
  const visible = new Set(resources.map(item => item.folderId).filter(Boolean))
  let changed = true
  while (changed) { changed = false; folders.forEach(folder => { if (visible.has(folder.id) && folder.parentId && !visible.has(folder.parentId)) { visible.add(folder.parentId); changed = true } }) }
  return folders.filter(folder => visible.has(folder.id) || (root === 'DATA' && folder.rootKind !== 'OUTPUTS' && !folder.parentId && !folders.some(child => child.parentId === folder.id) && !filteredResources.value.some(resource => resource.folderId === folder.id)) || (root === 'OUTPUT' && folder.rootKind === 'OUTPUTS'))
}
function rootFolders(root: UiRoot) { return foldersForRoot(root).filter(item => !item.parentId) }
function rootCount(root: UiRoot) { return rootResources(root).length }
function directRootResources(_root: UiRoot) { return [] }
function iconFor(item: WorkspaceResource) {
  if (item.resourceType === 'DATA_FILE' || item.resourceType === 'DATASET') return FileSpreadsheet
  if (item.resourceType === 'API_CONNECTION') return Braces
  if (item.resourceType === 'DATABASE_CONNECTION') return Database
  if (item.resourceType === 'WEB_URL') return Globe2
  if (item.resourceType === 'DELIVERABLE') return FileOutput
  return item.resourceType === 'OFFICE_FILE' ? File : FileText
}
function resourceStatus(item: WorkspaceResource) {
  if (item.resourceType === 'WEB_URL') return item.status === 'VERIFIED' ? '已验证并保存快照' : '尚未验证内容'
  const labels: Record<string, string> = { READY: '可用', COMPLETED: '已完成', SUCCEEDED: '已完成', VERIFIED: '已验证', FAILED: '处理失败', PROCESSING: '处理中', NOT_TESTED: '尚未检查', DRAFT: '待完善' }
  return labels[item.status] ?? item.status
}
function sourceTypeLabel(item: WorkspaceResource) {
  const labels: Record<WorkspaceResource['resourceType'], string> = {
    DATABASE_CONNECTION: '数据库', API_CONNECTION: 'API', WEB_URL: '网页', DATASET: '采集数据', DATA_FILE: '数据文件',
    OFFICE_FILE: '办公文件', KNOWLEDGE_FILE: '资料文件', DELIVERABLE: '成果',
  }
  return labels[item.resourceType]
}
function shortResourceId(id: string) { return id.replace(/[^a-zA-Z0-9]/g, '').slice(-6).toUpperCase() }
function duplicateResourceName(item: WorkspaceResource) { return (workspace.value?.resources ?? []).filter(resource => resource.name.trim().toLocaleLowerCase() === item.name.trim().toLocaleLowerCase()).length > 1 }
function resourceRootLabel(item: WorkspaceResource) { return item.group === 'DATA' ? '数据' : item.group === 'OUTPUT' ? '输出件' : '资料' }
function resourcePath(item: WorkspaceResource) {
  if (!item.folderId) return resourceRootLabel(item)
  const folder = workspace.value?.folders.find(candidate => candidate.id === item.folderId)
  return folder ? `${resourceRootLabel(item)} / ${folderPath(folder)}` : resourceRootLabel(item)
}
function resourceLocator(item: WorkspaceResource) {
  const updated = new Date(item.updatedAt).toLocaleString('zh-CN', { month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit' })
  return `${resourcePath(item)} · 第 ${item.currentVersion} 版 · ${updated}${duplicateResourceName(item) ? ` · 编号 ${shortResourceId(item.id)}` : ''}`
}
function resourceTabTitle(item: WorkspaceResource) { return duplicateResourceName(item) ? `${readableName(item.name)} · ${shortResourceId(item.id)}` : readableName(item.name) }
function openSourceAdd() { openAdd('DATA') }
function startSourceUpload() {
  uploadAccept.value = '.csv,.tsv,.xls,.xlsx,.xlsm,.parquet,.pdf,.doc,.docx,.ppt,.pptx,.txt,.md,.png,.jpg,.jpeg'
  void nextTick(() => uploadInput.value?.click())
}
function openTab(tab: Tab) {
  const existing = tabs.value.find(item => item.id === tab.id)
  if (!existing) tabs.value.push(tab)
  else { if(tab.resource) existing.resource = tab.resource; if(tab.entry) existing.entry=tab.entry; existing.title=tab.title }
  activeTabId.value = tab.id
}
function openResource(resource: WorkspaceResource) {
  openTab({ id: `resource-${resource.id}`, title: resourceTabTitle(resource), kind: 'resource', resource })
}
function openCitationSource(citation: CitationSource) {
  const resource = workspace.value?.resources.find(item => item.id === citation.resource_id)
  if (!resource) { notice.value = '来源文件已更新或不在当前项目中'; return }
  openResource(resource)
  const labels: Record<string, string> = { page: '页码', slide: '幻灯片', paragraph: '段落', table: '表格', sheet: '工作表', rows: '行', row: '行', column: '字段', url: '网址', start_seconds: '开始秒数' }
  const location = Object.entries(citation.location || {}).filter(([key, value]) => key !== 'type' && value !== null && value !== '').map(([key, value]) => `${labels[key] || key} ${value}`).join(' · ')
  notice.value = `已打开引用来源${location ? ` · ${location}` : ''}`
}
async function openGeneratedDeliverable(deliverableId: string) {
  let resource: WorkspaceResource | undefined
  for (let attempt = 0; attempt < 4 && !resource; attempt += 1) {
    await loadWorkspace()
    resource = workspace.value?.resources.find(item => item.id === deliverableId)
    if (!resource && attempt < 3) await new Promise(resolve => window.setTimeout(resolve, 250 * (attempt + 1)))
  }
  if (resource) {
    expandedRoots.value.OUTPUT = true
    expandedBuckets.value.outputs = true
    openResource(resource)
    notice.value = `已生成并打开“${resource.name}”`
  } else notice.value = '输出件已经生成，但项目目录暂时没有同步完成'
}
async function openWorkflowResource(resourceId: string) {
  await loadWorkspace()
  const resource = workspace.value?.resources.find(item => item.id === resourceId)
  if (resource) openResource(resource)
  else notice.value = '中间结果已保存，但项目目录暂时没有同步完成'
}
function openData() { openTab({ id: 'data', title: '数据采集', kind: 'data' }) }
function dragResource(event: DragEvent, resource: WorkspaceResource) { sourceDropActive.value = false; if (!event.dataTransfer) return; event.dataTransfer.effectAllowed = 'copy'; event.dataTransfer.setData('application/x-finflow-resource', JSON.stringify(resource)) }
function storageRoot(root: WorkspaceRootKind | UiRoot): WorkspaceRootKind { return root === 'DATA' || root === 'KNOWLEDGE' ? 'FILES' : root === 'OUTPUT' ? 'OUTPUTS' : root }
function startFolder(root: WorkspaceRootKind | UiRoot, parentId?: string) { folderEditingId.value = ''; folderName.value = ''; folderRoot.value = storageRoot(root); folderParentId.value = parentId; folderFormOpen.value = true }
function addSubfolder(parent: WorkspaceFolder) { startFolder(parent.rootKind, parent.id) }
function openAdd(root: UiRoot, folderId?: string, bucketId = '') {
  if (root === 'OUTPUT') { startFolder(root, folderId); return }
  addTargetRoot.value = root; addTargetFolderId.value = folderId; addTargetBucket.value = bucketId
  addPanelMode.value = 'choose'; addPanelOpen.value = true
}
function chooseAdd(kind: 'upload-data' | 'upload-knowledge' | 'database' | 'api' | 'url' | 'paste' | 'folder') {
  if (kind === 'folder') { addPanelOpen.value = false; startFolder(addTargetRoot.value, addTargetFolderId.value); return }
  if (kind.startsWith('upload')) {
    uploadAccept.value = kind === 'upload-data' ? '.csv,.tsv,.xls,.xlsx,.xlsm,.parquet' : '.pdf,.doc,.docx,.ppt,.pptx,.txt,.md,.png,.jpg,.jpeg'
    addPanelOpen.value = false
    void nextTick(() => uploadInput.value?.click())
    return
  }
  if (kind === 'url') { urlForm.name = ''; urlForm.url = 'https://'; addPanelMode.value = 'url'; return }
  if (kind === 'paste') {
    Object.assign(pasteForm, { name: '', sourceAgent: '', sourceQuestion: '', format: 'AUTO', content: '' })
    pastePreview.value = null; pasteError.value = ''; addPanelMode.value = 'paste'; return
  }
  connectionForm.name = ''; connectionForm.connectionText = ''; connectionForm.host = 'localhost'; connectionForm.port = '5432'; connectionForm.database = 'database'; connectionForm.parameters = ''; connectionForm.username = ''; connectionForm.password = ''; connectionForm.format = 'json'; connectionRecognition.value = ''; connectionError.value = ''; connectionPasswordVisible.value = false
  connectionForm.sourceType = kind === 'api' ? 'HTTP_API' : 'POSTGRESQL'
  connectionForm.jdbcUrl = kind === 'api' ? 'https://' : 'jdbc:postgresql://localhost:5432/database'
  addPanelMode.value = 'connection'
}
function pasteRequest(confirmed = false) {
  return { name: pasteForm.name.trim(), sourceAgent: pasteForm.sourceAgent.trim(), sourceQuestion: pasteForm.sourceQuestion.trim(), format: pasteForm.format, content: pasteForm.content, confirmed }
}
async function previewPastedContent() {
  if (!props.project) return
  pasteError.value = ''
  if (!pasteForm.name.trim() || !pasteForm.content.trim()) { pasteError.value = '请填写来源名称并粘贴内容'; return }
  savingContent.value = true
  try { pastePreview.value = await api.previewPasteImport(props.project.id, pasteRequest()) }
  catch (reason) { pastePreview.value = null; pasteError.value = reason instanceof Error ? reason.message : '内容没有识别成功' }
  finally { savingContent.value = false }
}
async function savePastedContent() {
  if (!props.project || !pastePreview.value) return
  const uploadProject = props.project.id, uploadFolder = addTargetFolderId.value
  savingContent.value = true; pasteError.value = ''
  try {
    const imported = await api.importPastedContent(props.project.id, pasteRequest(true))
    addPanelOpen.value = false; await loadWorkspace()
    if (uploadFolder) {
      const resource = workspace.value?.resources.find(item => item.id === imported.resource.id)
      if (resource) { await api.moveWorkspaceResource(uploadProject, resource, uploadFolder); await loadWorkspace() }
    }
    const resource = workspace.value?.resources.find(item => item.id === imported.resource.id)
    notice.value = pastePreview.value.structured ? '外部结果已核对并加入数据' : '外部结果已作为资料加入项目'
    if (resource) openResource(resource)
  } catch (reason) { pasteError.value = reason instanceof Error ? reason.message : '内容没有保存' }
  finally { savingContent.value = false }
}
function connectionTypeChanged() {
  if (connectionForm.sourceType === 'DUCKDB') { connectionForm.host = ''; connectionForm.port = ''; connectionForm.database = '/path/to/data.duckdb' }
  else { connectionForm.host ||= 'localhost'; connectionForm.port = defaultDatabasePort(connectionForm.sourceType as DatabaseSourceType); if (connectionForm.database.startsWith('/')) connectionForm.database = 'database' }
  connectionRecognition.value = ''
}
function recognizeConnectionAddress(raw = connectionForm.connectionText) {
  if (connectionForm.sourceType === 'HTTP_API') return false
  const parsed = parseDatabaseConnection(raw, connectionForm.sourceType as DatabaseSourceType)
  if (!parsed) { connectionRecognition.value = '没有识别出完整连接信息，请检查连接串或手动填写'; return false }
  connectionForm.sourceType = parsed.sourceType
  connectionForm.jdbcUrl = parsed.jdbcUrl
  connectionForm.host = parsed.host
  connectionForm.port = parsed.port
  connectionForm.database = parsed.database
  connectionForm.parameters = parsed.parameters
  if (parsed.username) connectionForm.username = parsed.username
  if (parsed.password) connectionForm.password = parsed.password
  if (!connectionForm.name.trim() && parsed.database) connectionForm.name = parsed.database
  connectionRecognition.value = `已识别 ${parsed.sourceType}，请确认下方各项信息`
  return true
}
function pasteConnectionAddress(event: ClipboardEvent) {
  const value = event.clipboardData?.getData('text') ?? ''
  if (!value) return
  connectionForm.connectionText = value
  recognizeConnectionAddress(value)
  event.preventDefault()
}
async function saveConnection() {
  const jdbcUrl = connectionForm.sourceType === 'HTTP_API' ? connectionForm.jdbcUrl.trim() : buildDatabaseJdbcUrl({ sourceType: connectionForm.sourceType as DatabaseSourceType, host: connectionForm.host, port: connectionForm.port, database: connectionForm.database, parameters: connectionForm.parameters })
  connectionError.value = ''
  if (!props.project) { connectionError.value = '当前项目尚未就绪，请重新选择项目'; return }
  if (!connectionForm.name.trim()) { connectionError.value = '请填写连接名称'; return }
  if (connectionForm.sourceType === 'HTTP_API' && !/^https?:\/\//i.test(jdbcUrl)) { connectionError.value = '请填写完整的 HTTP 或 HTTPS 接口地址'; return }
  if (connectionForm.sourceType !== 'HTTP_API' && connectionForm.sourceType !== 'DUCKDB' && !connectionForm.host.trim()) { connectionError.value = '请确认主机地址'; return }
  if (connectionForm.sourceType !== 'HTTP_API' && !connectionForm.database.trim()) { connectionError.value = connectionForm.sourceType === 'DUCKDB' ? '请填写 DuckDB 文件路径' : '请确认数据库名'; return }
  savingContent.value = true
  let createdId = ''
  try {
    const created = await api.createConnection({ projectId: props.project.id, name: connectionForm.name.trim(), sourceType: connectionForm.sourceType, jdbcUrl, username: connectionForm.sourceType === 'HTTP_API' ? '' : connectionForm.username.trim(), secretRef: connectionForm.password, options: connectionForm.sourceType === 'HTTP_API' ? { format: connectionForm.format, method: 'GET' } : {} })
    createdId = created.id
    const checked = await api.testConnection(created.id)
    if (!checked.success) throw new Error(checked.message || '无法连接到数据源')
    addPanelOpen.value = false; await loadWorkspace(); notice.value = `${connectionForm.sourceType === 'HTTP_API' ? '数据服务' : '数据库'}连接成功（${checked.latencyMs} ms）`
    const resource = workspace.value?.resources.find(item => item.id === created.id); if (resource) openResource(resource)
  } catch (reason) {
    if (createdId) { try { await api.deleteConnection(createdId) } catch { /* Keep the original connection error visible. */ } }
    connectionError.value = `连接失败：${reason instanceof Error ? reason.message : '请检查地址、账号和网络后重试'}`
  }
  finally { savingContent.value = false }
}
async function saveUrl() {
  if (!props.project || !urlForm.name.trim()) { notice.value = '请填写网站名称'; return }
  try { const parsed = new URL(urlForm.url); if (!['http:', 'https:'].includes(parsed.protocol)) throw new Error() } catch { notice.value = '请输入有效的 http 或 https 网站地址'; return }
  const uploadProject = props.project.id, uploadFolder = addTargetFolderId.value
  savingContent.value = true
  try {
    const workflow = await api.getProjectWorkflow(props.project.id)
    const id = `link_${crypto.randomUUID().slice(0, 12)}`
    const node: WorkflowNode = { id, type: 'LINK_INPUT', name: urlForm.name.trim(), x: 80 + (workflow.nodes.length % 3) * 260, y: 80 + Math.floor(workflow.nodes.length / 3) * 150, config: { title: urlForm.name.trim(), url: urlForm.url.trim() } }
    await api.saveProjectWorkflow(props.project.id, { name: workflow.name, description: workflow.description, nodes: [...workflow.nodes, node], edges: workflow.edges, executionMode: workflow.executionMode, schedule: workflow.schedule, expectedVersion: workflow.currentVersion })
    addPanelOpen.value = false; await loadWorkspace()
    const resource = workspace.value?.resources.find(item => item.id === id)
    if (resource && uploadFolder) { await api.moveWorkspaceResource(uploadProject, resource, uploadFolder); await loadWorkspace() }
    notice.value = '网站地址已加入资料'; if (resource) openResource(workspace.value?.resources.find(item => item.id === id) ?? resource)
  } catch (reason) { notice.value = reason instanceof Error ? reason.message : '网站地址没有保存' }
  finally { savingContent.value = false }
}
function renameFolder(folder: WorkspaceFolder) { folderEditingId.value = folder.id; folderName.value = folder.name; folderRoot.value = folder.rootKind; folderParentId.value = folder.parentId; folderFormOpen.value = true }
async function saveFolder() {
  if (!props.project || !folderName.value.trim()) { notice.value = '请填写目录名称'; return }
  try {
    const body = { name: folderName.value.trim(), rootKind: folderRoot.value, parentId: folderParentId.value }
    if (folderEditingId.value) await api.updateWorkspaceFolder(props.project.id, folderEditingId.value, body)
    else await api.createWorkspaceFolder(props.project.id, body)
    folderFormOpen.value = false; notice.value = folderEditingId.value ? '目录已更新' : '目录已创建'; await loadWorkspace()
  } catch (reason) { notice.value = reason instanceof Error ? reason.message : '目录没有保存' }
}
async function deleteFolder(folder: WorkspaceFolder) {
  if (!props.project || !await confirmAction(`删除目录“${folder.name}”？仅空目录可以删除。`)) return
  try { await api.deleteWorkspaceFolder(props.project.id, folder.id); notice.value = '目录已删除'; await loadWorkspace() }
  catch (reason) { notice.value = reason instanceof Error ? reason.message : '目录没有删除' }
}
function startMoveResource(resource: WorkspaceResource) { movingResource.value = resource; targetFolderId.value = resource.folderId ?? '' }
function folderPath(folder: WorkspaceFolder) {
  const names = [folder.name]; let parentId = folder.parentId
  while (parentId) { const parent = workspace.value?.folders.find(item => item.id === parentId); if (!parent) break; names.unshift(parent.name); parentId = parent.parentId }
  return names.join(' / ')
}
const moveFolderOptions = computed(() => (workspace.value?.folders ?? []).filter(item => item.rootKind === movingResource.value?.rootKind).map(item => ({ id: item.id, label: folderPath(item) })))
async function moveResource() {
  if (!props.project || !movingResource.value || movingBusy.value) return
  const projectId = props.project.id
  const selected = bulkMoving.value ? (workspace.value?.resources ?? []).filter(r => selectedResources.value.includes(r.id)) : [movingResource.value]
  movingBusy.value = true
  const failures: string[] = []
  try {
    for (const item of selected) {
      try { await api.moveWorkspaceResource(projectId, item, targetFolderId.value || undefined) }
      catch (reason) { failures.push(`${item.name}：${reason instanceof Error ? reason.message : '移动失败'}`) }
    }
    movingResource.value = null; bulkMoving.value = false
    notice.value = `已移动 ${selected.length - failures.length} 项${failures.length ? `；失败：${failures.join('；')}` : ''}`; await loadWorkspace()
  } finally { movingBusy.value = false }
}
async function openProjectManager() {
  if (projectStore.loading) return
  if (openingDraft.value || uploadingFiles.value) { notice.value = '正在准备工作，请稍后再打开项目'; return }
  projectManagerOpen.value = true
  if (landing.value) void projectStore.refresh().catch(() => { notice.value = '无法刷新项目列表，请稍后重试。' })
  try { sharedLinks.value = await workSharing.list() } catch { /* Keep existing project navigation available. */ }
}
function newProject() { editingProjectId.value = ''; projectName.value = ''; projectDescription.value = ''; projectFormOpen.value = true }
function editProject(project: Project) { editingProjectId.value = project.id; projectName.value = project.name; projectDescription.value = project.description; projectFormOpen.value = true }
async function deleteProject(project: Project) {
  if (!await confirmAction(`删除项目“${project.name}”？项目将从个人空间移除。`)) return
  const deletingCurrent = props.project?.id === project.id
  if (deletingCurrent && assistant.canInterrupt) { notice.value = '请先完成或中止当前任务，再删除项目'; return }
  try {
    await projectStore.delete(project.id)
    if (deletingCurrent && !sharedActive.value) returnHome()
    projectManagerOpen.value = false
  }
  catch (reason) { notice.value = reason instanceof Error ? reason.message : '项目没有删除' }
}
async function saveProject() {
  if (!projectName.value.trim()) { notice.value = '请填写项目名称'; return }
  if (!editingProjectId.value && activeAgentWork.value) { notice.value = '当前 Agent 正在执行，请先完成或停止后再新建项目'; return }
  savingProject.value = true
  try {
    if (editingProjectId.value) {
      await projectStore.update(editingProjectId.value, projectName.value, projectDescription.value)
      if (landing.value) projectStore.home()
    } else {
      const created = await projectStore.create(projectName.value, projectDescription.value)
      selectProject(created)
    }
    projectFormOpen.value = projectManagerOpen.value = false
  }
  catch (reason) { notice.value = reason instanceof Error ? reason.message : '项目没有保存' } finally { savingProject.value = false }
}
function selectProject(project: Project) {
  if (openingDraft.value || uploadingFiles.value) { notice.value = '资料正在准备中，请稍后再切换项目'; return }
  if (activeAgentWork.value && activeAgentWork.value.projectId !== project.id) {
    notice.value = '当前 Agent 正在执行其他项目的任务，请先完成或停止后再切换项目'
    return
  }
  if (sharedActive.value || sharedRouteLoading.value) leaveSharedWork()
  projectStore.select(project)
  projectOpen.value = true
  projectManagerOpen.value = navigationOpen.value = focusMode.value = false
  tabs.value = [{ id: 'home', title: '我的工作', kind: 'home' }]
  activeTabId.value = 'home'
  assistant.open = assistant.canInterrupt || window.innerWidth > 980
}
function returnHome() {
  if (assistant.canInterrupt) { notice.value = '请先完成或中止当前任务，再返回个人首页'; return }
  if (openingDraft.value || startingAgentWork.value || uploadingFiles.value) {
    notice.value = '正在准备工作，请稍后再返回个人首页'
    return
  }
  if (sharedActive.value || sharedRouteLoading.value) leaveSharedWork()
  assistantActionSequence++
  projectStore.home()
  projectOpen.value = assistant.open = navigationOpen.value = focusMode.value = projectManagerOpen.value = false
  activeTabId.value = 'home'
  notice.value = personalIssue.value = ''
  void nextTick(() => document.querySelector<HTMLTextAreaElement>('.day-home textarea')?.focus({ preventScroll: true }))
}
function openBrowserView(taskId: string) {
  if (sharedActive.value || !props.project || !taskId) return
  const id = 'browser-' + taskId
  if (!tabs.value.some(t => t.id === id)) tabs.value.push({ id, title: '实时浏览器', kind: 'browser', taskId })
  activeTabId.value = id
}
function browserViewEnded(taskId: string) {
  const tab = tabs.value.find(t => t.taskId === taskId)
  if (!tab) return
  const wasActive = activeTabId.value === tab.id
  closeTab(tab)
  if (wasActive) activeTabId.value = 'home'
}
function closeTab(tab: Tab) {
  if (tab.id === 'home') return
  const index = tabs.value.findIndex(item => item.id === tab.id)
  tabs.value.splice(index, 1)
  if (activeTabId.value === tab.id) activeTabId.value = tabs.value[Math.max(0, index - 1)]?.id ?? 'home'
}
async function uploadFiles(files: File[], fromStart = false) {
  if (!props.project || files.length === 0) return
  if (uploadingFiles.value) { notice.value = '上一批文件还在上传，请稍候'; return }
  const validationError = uploadSelectionError(files)
  if (validationError) { notice.value = validationError; if (uploadInput.value) uploadInput.value.value = ''; return }
  const uploadProject = props.project.id, uploadFolder = fromStart ? undefined : addTargetFolderId.value
  uploadingFiles.value = true
  const uploaded: Awaited<ReturnType<typeof api.uploadFile>>[] = []
  try {
    for (const [index, file] of files.entries()) {
      notice.value = `正在上传 ${index + 1}/${files.length}：${file.name}`
      uploaded.push(await api.uploadFile(uploadProject, file, undefined, percent => { notice.value = percent < 100 ? `正在上传 ${index + 1}/${files.length}：${file.name} · ${percent}%` : `文件已传输，正在保存和解析：${file.name}` }))
    }
    if (props.project?.id !== uploadProject) return
    await loadWorkspace()
    if (uploadFolder) {
      for (const file of uploaded) { const resource = workspace.value?.resources.find(item => item.id === file.id); if (resource) await api.moveWorkspaceResource(uploadProject, resource, uploadFolder) }
      await loadWorkspace()
    }
    notice.value = files.length === 1 ? '文件已加入项目' : `${files.length} 个文件已加入项目`
    if (!fromStart && uploaded.length === 1) {
      const resource = workspace.value?.resources.find(item => item.id === uploaded[0]?.id)
      if (resource) openResource(resource)
    }
  }
  catch (reason) {
    if (props.project?.id !== uploadProject) return
    await loadWorkspace()
    const detail = reason instanceof Error ? reason.message : '文件没有上传'
    notice.value = uploaded.length ? `已上传 ${uploaded.length}/${files.length} 个文件，后续上传停止：${detail}` : detail
  }
  finally { uploadingFiles.value = false; if (uploadInput.value) uploadInput.value.value = '' }
}
async function upload(event: Event) {
  await uploadFiles(Array.from((event.target as HTMLInputElement).files ?? []))
}
function updateSourceDropState(event: DragEvent) {
  sourceDropActive.value = sourceDropAccepts(Array.from(event.dataTransfer?.types ?? []))
}
function leaveSourceDropArea(event: DragEvent) {
  const container = event.currentTarget as Node | null
  const next = event.relatedTarget
  if (!container || !(next instanceof Node) || !container.contains(next)) sourceDropActive.value = false
}
function resetSourceDropState() { sourceDropActive.value = false }
async function dropSource(event: DragEvent) {
  resetSourceDropState()
  const files = Array.from(event.dataTransfer?.files ?? [])
  if (files.length) { await uploadFiles(files); return }
  const value = event.dataTransfer?.getData('text/plain')?.trim() ?? ''
  if (!/^https?:\/\//i.test(value)) return
  try { urlForm.name = new URL(value).hostname.replace(/^www\./, '') } catch { urlForm.name = '网站资料' }
  urlForm.url = value
  addTargetRoot.value = 'KNOWLEDGE'
  addTargetFolderId.value = undefined
  addTargetBucket.value = ''
  addPanelMode.value = 'url'
  addPanelOpen.value = true
}
async function useAsInput(resource: WorkspaceResource) {
  if (!props.project || props.project.id !== resource.projectId) return
  const work = canvasWorkId.value ? works.value.find(w => w.sessionId === canvasWorkId.value) : works.value[0]
  if (work) { await selectWork(work.sessionId); if (assistant.sessionId !== work.sessionId) return }
  else { if (assistant.canInterrupt) { notice.value = '请等待当前任务结束，再添加新工作输入'; return }; await assistant.createNewSession(props.project.id) }
  if (props.project?.id !== resource.projectId) return
  assistant.openWithSuggestion(`请将“${resource.name}”第 ${resource.currentVersion} 版加入${work ? `工作「${work.goal}」（${work.id}）` : '新工作'}的输入。先核对内容和版本，登记输入后再继续。`, {
    type: resource.resourceType, resourceId: resource.id, range: [resource.name],
  })
}
async function deleteResource(resource: WorkspaceResource) {
  const references = works.value.filter(w => w.stages.some(s => [...s.inputs, ...s.outputs].some(r => r.resourceId === resource.id)))
  if (!await confirmAction(`删除“${resource.name}”第 ${resource.currentVersion} 版及全部历史版本？不可撤销。\n受影响工作：${references.map(w => w.goal).join('、') || '未发现已登记引用'}`)) return
  try {
    await removeResource(resource)
    notice.value = '内容已删除'
    await loadWorkspace()
  } catch (reason) { notice.value = reason instanceof Error ? reason.message : '内容没有删除' }
}
async function removeResource(resource: WorkspaceResource) {
    if (resource.resourceType === 'WEB_URL') { const workflow = await api.getProjectWorkflow(resource.projectId); await api.saveProjectWorkflow(resource.projectId, { name: workflow.name, description: workflow.description, nodes: workflow.nodes.filter(node => node.id !== resource.id), edges: workflow.edges.filter(edge => edge.source !== resource.id && edge.target !== resource.id), executionMode: workflow.executionMode, schedule: workflow.schedule, expectedVersion: workflow.currentVersion }) }
    else if (resource.resourceType === 'DATABASE_CONNECTION' || resource.resourceType === 'API_CONNECTION') await api.deleteConnection(resource.id)
    else if (resource.resourceType === 'DATASET') await api.deleteExtract(resource.id)
    else if (resource.resourceType === 'DELIVERABLE') await api.deleteDeliverable(resource.id)
    else await api.deleteFile(resource.id)
    tabs.value = tabs.value.filter(tab => tab.resource?.id !== resource.id)
    if (!tabs.value.some(tab => tab.id === activeTabId.value)) activeTabId.value = 'home'
}
type AssistantWorkbenchAction = { type?: string; projectId?: string; resourceId?: string; workflowId?: string; workflowName?: string; goal?: string; refreshWorkspace?: boolean }
let assistantActionSequence = 0
async function applyAssistantAction(detail: AssistantWorkbenchAction) {
  if (!detail?.type) return
  const sequence = ++assistantActionSequence
  if (detail.type === 'REFRESH_WORKSPACE' && detail.projectId && detail.projectId !== props.project?.id) return
  if (detail.type === 'OPEN_PROJECT' && detail.projectId) {
    if (projectStore.current?.id !== detail.projectId) await projectStore.refresh(detail.projectId)
    await nextTick()
    if (sequence !== assistantActionSequence || props.project?.id !== detail.projectId) return
    projectOpen.value = true
    if (detail.refreshWorkspace) await loadWorkspace(detail.projectId)
    notice.value = 'Agent 已创建并打开新项目'
    return
  }
  if (detail.projectId && detail.projectId !== props.project?.id) {
    await projectStore.refresh(detail.projectId)
    await nextTick()
    if (sequence !== assistantActionSequence || props.project?.id !== detail.projectId) return
  }
  const targetProjectId = detail.projectId || props.project?.id
  if (!targetProjectId || targetProjectId !== props.project?.id) return
  if (detail.refreshWorkspace) await loadWorkspace(targetProjectId)
  if (sequence !== assistantActionSequence || workspace.value?.project.id !== targetProjectId) return
  if (detail.type === 'OPEN_WORKFLOW') {
    const namedWorkflow = workspace.value?.workflows?.find(item =>
      (!detail.workflowName ? false : item.name.includes(detail.workflowName)) ||
      (!detail.goal ? false : detail.goal.includes(item.name)))
    const workflowId = detail.workflowId || namedWorkflow?.id
    if (!workflowId || !workspace.value?.workflows.some(item => item.id === workflowId)) return
    notice.value = '历史执行记录已更新，可在工作的执行详情查看'
  }
  else if (detail.type === 'OPEN_DATA') openData()
  else if (detail.type === 'OPEN_HOME') activeTabId.value = 'home'
  else if (detail.type === 'OPEN_RESOURCE' && detail.resourceId) {
    const resource = workspace.value?.resources.find(item => item.id === detail.resourceId)
    if (resource) openResource(resource)
  }
}
function handleAssistantAction(event: Event) {
  void applyAssistantAction((event as CustomEvent<AssistantWorkbenchAction>).detail)
}
onMounted(() => {
  window.addEventListener('hashchange', syncSharedRoute)
  void workSharing.list().then(items => { sharedLinks.value = items }).catch(() => {})
  void syncSharedRoute()
  restoreSidebarWidth()
  assistant.open = assistant.canInterrupt || (!landing.value && window.innerWidth > 980)
  window.addEventListener('resize', restoreSidebarWidth)
  window.addEventListener('dragend', resetSourceDropState, true)
  window.addEventListener('drop', resetSourceDropState, true)
  window.addEventListener('finflow:assistant-action', handleAssistantAction)
})
onBeforeUnmount(() => {
  disposed = true
  window.removeEventListener('hashchange', syncSharedRoute)
  clearTimeout(sharedTimer)
  sharedRouteGeneration++
  stopSidebarResize()
  window.removeEventListener('resize', restoreSidebarWidth)
  window.removeEventListener('dragend', resetSourceDropState, true)
  window.removeEventListener('drop', resetSourceDropState, true)
  window.removeEventListener('finflow:assistant-action', handleAssistantAction)
})
watch(activeTab, tab => {
  if (!tab) return
  const page = tab.kind === 'data' ? 'data-collection' : tab.kind === 'resource' ? 'resource' : 'project-home'
  const selection = tab.resource ? { type: tab.resource.resourceType, resourceId: tab.resource.id, range: [tab.resource.name] } : undefined
  assistant.setWorkbenchContext(page, tab.title, selection)
}, { immediate: true })
watch(() => props.project?.id, (id, previousId) => {
  if (id !== previousId) {
    if (!openingDraft.value) {
      personalIssue.value = ''
      if (previousId !== undefined || !id) firstGoal.value = ''
    }
    workspaceLoadSequence += 1
    workspace.value = null
    works.value = []; selectedWorkId.value = ''
    loadingWorkspace.value = Boolean(id)
    tabs.value = [{ id: 'home', title: '我的工作', kind: 'home' }]
    activeTabId.value = 'home'
  }
  void loadWorkspace(id)
}, { immediate: true })
// Maintain the existing project/work isolation even when a conversation is restored,
// a new run starts before the work list refreshes, or a project selection races it.
watch(() => [activeAgentWork.value?.projectId, activeAgentWork.value?.sessionId, props.project?.id, sharedActive.value, assistant.synchronizingAgentProjectId] as const,
  ([projectId, sessionId, visibleProject, shared, synchronizing]) => {
    if (!projectId || !sessionId || shared) return
    if (projectId !== visibleProject) {
      if (synchronizing === projectId) return
      const target = projectStore.projects.find(p => p.id === projectId)
      if (target) projectStore.select(target)
      else void assistant.synchronizeAgentProject({ type: 'OPEN_PROJECT', projectId, refreshWorkspace: true })
      return
    }
    projectOpen.value = true
    selectedWorkId.value = sessionId
  }, { immediate: true })
</script>

<template>
  <OfficeCollaboration v-if="officeTarget" :target="officeTarget" @close="closeOffice"/>
  <PersonalInbox v-if="!sharedActive && !sharedRouteLoading" :key="account" ref="inbox" :account="account" :project-id="project?.id ?? ''"
    :landing="landing" :home="activeTabId==='home' && !projectManagerOpen"
    :outputs="personalOutputs" @result="daily?.openResult($event)" @closing="(text,purpose) => daily?.captureToday(text,purpose)" @count="updateInbox" @assist="suggestWork" @meeting="openTeam" @opened="loadWorkspace()"/>
  <el-dialog v-if="draftReview && !sharedActive && !sharedRouteLoading" :model-value="true" title="转到个人 Agent 处理"
    width="min(500px,94vw)" append-to-body :close-on-click-modal="false" :show-close="!openingDraft"
    :close-on-press-escape="!openingDraft" @close="draftReview = false; fromTeam = ''">
    <div class="personal-draft ux-surface">
      <p>仅带入你输入的问题。{{ project ? '在「' + project.name + '」准备草稿' : '将创建个人空间' }}，手动发送后才会执行。可在个人助手中选择 AI 成员或添加资料。</p>
      <textarea v-model="fromTeam" aria-label="来自团队工作台的问题" rows="5" class="team-input" maxlength="12000" :disabled="openingDraft"/>
      <p v-if="hasPersonalDraft && !openingDraft">将保留原对话的草稿，为这个问题单独打开新对话。</p>
      <p v-if="personalIssue || error" role="alert">{{ personalIssue || error }}</p>
      <button class="team-btn primary" type="button" :disabled="loading || openingDraft || !fromTeam.trim() || !!error"
        @click="openPersonalDraft">准备个人草稿</button>
    </div>
  </el-dialog>
  <el-dialog v-if="handoff" :model-value="true" title="交给个人 Agent" width="min(500px, 94vw)" append-to-body
    :close-on-click-modal="false" :close-on-press-escape="!startingAgentWork" :show-close="!startingAgentWork" @close="handoff = undefined">
    <div class="personal-draft ux-surface">
      <div v-if="handoff.previous" class="resume-work">
        <p>你在「{{projectStore.projects.find(p=>p.id===handoff?.previous?.projectId)?.name || '个人项目'}}」已有这项任务的对话。继续时保留上次内容，请核对最新要求。</p>
        <button type="button" class="team-btn primary" :disabled="startingAgentWork || assistant.canInterrupt || loading" @click="continueWork">继续上次工作</button>
      </div>
      <p v-else-if="handoff.looking" class="ux-caption" role="status">正在查找你上次的工作…</p>
      <p>{{ project ? '在「' + project.name + '」新建独立对话。' : '将创建个人项目「个人空间」。' }}会保存返回原任务的关联。仅复制下方文字，可先修改。草稿由你发送后才会交给已配置的模型。</p>
      <div v-if="handoff.plan || handoff.method" class="draft-sources">
        <button v-if="handoff.plan" class="team-link" :disabled="startingAgentWork" @click="addReference('plan')">
          {{ handoff.includePlan ? '移除' : '加入' }}阶段计划 · 已核验 {{ handoff.plan.verifiedProgress }}%
        </button>
        <button v-if="handoff.method" class="team-link" :disabled="startingAgentWork || handoff.includeMethod" @click="addReference('method')">
          {{ handoff.includeMethod ? '已添加方法' : '加入相似项目方法' }} · {{ handoff.method.content.title }}
        </button>
      </div>
      <p v-if="handoff.issue" class="ux-caption">{{ handoff.issue }}</p>
      <textarea v-model="handoff.prompt" class="team-input" aria-label="个人草稿内容" rows="10" maxlength="12000" :disabled="startingAgentWork"/>
      <p v-if="assistant.canInterrupt">当前 Agent 正在工作，完成后可创建新草稿。</p>
      <p v-if="handoffError" role="alert" class="team-alert">{{ handoffError }}</p>
    </div>
    <template #footer>
      <button type="button" class="team-btn" :disabled="startingAgentWork" @click="handoff = undefined">取消</button>
      <button type="button" class="team-btn primary" :disabled="!handoff.prompt.trim() || startingAgentWork || assistant.canInterrupt || loading"
        @click="prepareWork">{{handoff.previous ? '另建个人草稿' : '创建个人草稿'}}</button>
    </template>
  </el-dialog>
  <AccountSettings v-if="accountSettingsOpen" :username="account" :admin="admin" @close="accountSettingsOpen = false"/>
  <div class="project-shell" :class="{ 'is-landing': landing, 'assistant-open': !landing && assistant.open, 'sidebar-resizing': resizingSidebar, 'focus-mode': focusMode, 'navigation-open': navigationOpen, 'shared-selection': sharedActive }" :style="{ '--resource-sidebar-width': `${sidebarWidth}px` }">
    <aside v-if="!landing" class="resource-sidebar">
      <div class="workbench-brand"><span>N</span><div><strong>Nexus studio</strong><button class="text-button" title="账号与隐私" @click="accountSettingsOpen = true">{{ account }}</button></div><button class="workbench-logout" type="button" title="退出登录" @click="emit('logout')"><LogOut :size="16"/></button></div>
      <button class="project-switcher" type="button" @click="openProjectManager"><div><small>当前项目</small><strong>{{ currentProjectName ?? (loading ? '正在打开' : '选择项目') }}</strong><span v-if="sharedActive" class="shared-origin" :title="currentSharedLabel"><UsersRound :size="12"/><span>{{ currentSharedLabel }}</span></span></div><ChevronDown :size="15"/></button>
      <section class="work-navigator workflow-picker" aria-label="我的工作">
        <div class="picker-heading">
          <strong>我的工作</strong>
          <button v-if="!sharedActive" type="button" title="新建工作流" aria-label="新建工作流" :disabled="assistant.canInterrupt || startingAgentWork" @click="startAgentWork"><Plus :size="16"/></button>
        </div>
        <div v-if="workflowOptions.length" class="picker-row">
          <WorkflowIcon class="picker-icon" :size="17" aria-hidden="true"/>
          <div class="picker-copy">
            <span aria-hidden="true">{{ currentWorkflow?.title ?? pickerPlaceholder }}</span>
            <small v-if="currentWorkflow?.status" id="workflow-picker-status">{{ currentWorkflow.status }}</small>
          </div>
          <ChevronDown :size="15" aria-hidden="true"/>
          <select aria-label="选择工作流" :aria-describedby="currentWorkflow?.status ? 'workflow-picker-status' : undefined" :title="currentWorkflow?.title" :value="workflowKey" @change="chooseWorkflow">
            <option v-if="!currentWorkflow" value="" disabled>{{ pickerPlaceholder }}</option>
            <option v-for="option in workflowOptions" :key="option.key" :value="option.key">{{ option.title }}</option>
          </select>
        </div>
      </section>
      <section v-if="sharedActive" class="source-hub">
        <header class="source-hub-header"><div><Database :size="15"/><strong>来源</strong><span>{{ sharedResources.length }}</span></div></header>
        <div class="source-list">
          <button v-for="resource in sharedResources" :key="resource.id" type="button"
            :class="{ active: sharedSourceId === resource.id }" :aria-current="sharedSourceId === resource.id ? 'true' : undefined"
            :title="`${resource.name} · 第 ${resource.currentVersion} 版`" @click="showSharedSource(resource.id)">
            <span class="source-icon"><component :is="iconFor(resource)" :size="17"/></span>
            <span class="source-copy"><strong>{{ resource.name }}</strong><small>v{{ resource.currentVersion }}</small></span>
          </button>
        </div>
      </section>
      <ProjectLibrary v-else-if="project" ref="libraryRef" :project-id="project.id" :resources="workspace?.resources??[]" :works="works" :internal="internalFiles" :active-key="activeTab?.entry?.key" @open="openLibraryEntry" @updated="refreshOpenCatalogEntries" @resource="openResource" @add="openSourceAdd" @connections="openConnections" @manage="bulkMode=true; selectedResources=[]" @dragenter.prevent="updateSourceDropState" @dragover.prevent="updateSourceDropState" @dragleave="leaveSourceDropArea" @drop.prevent="dropSource"/>
      <button v-if="!sharedActive&&(sourceDropActive||uploadingFiles)" class="source-drop-zone" type="button" :disabled="uploadingFiles" @click="startSourceUpload"><Upload :size="16"/><span>{{uploadingFiles?'正在上传文件':'松开添加资料'}}</span></button>
      <Teleport to="body"><div v-if="bulkMode" class="library-file-manager-mask" @click.self="!deletingResources&&(bulkMode=false)"><section class="library-file-manager" role="dialog" aria-modal="true" aria-label="管理原始文件"><header><strong>管理原始文件</strong><button type="button" :disabled="deletingResources" @click="bulkMode=false"><X :size="18"/></button></header><p>这里包含全部文件。删除会影响引用它们的工序，请谨慎选择。</p><div><label v-for="r in workspace?.resources??[]" :key="r.id"><input v-model="selectedResources" type="checkbox" :value="r.id" :disabled="deletingResources"/><span>{{r.name}}<small>{{resourceLocator(r)}}</small></span></label></div><footer><span>已选 {{selectedResources.length}} 项</span><button :disabled="!selectedResources.length||deletingResources" @click="deleteSelectedResources">{{deletingResources?'删除中…':'删除所选文件'}}</button></footer></section></div></Teleport>
      <input ref="uploadInput" hidden multiple type="file" :accept="uploadAccept" @change="upload">
    </aside>
    <div v-if="!landing" class="resource-sidebar-resizer" role="separator" aria-orientation="vertical" aria-label="调整左侧来源区宽度" :aria-valuenow="sidebarWidth" aria-valuemin="220" aria-valuemax="440" tabindex="0" title="拖动调整宽度，双击恢复默认" @pointerdown="startSidebarResize" @dblclick="resetSidebarWidth" @keydown.left.prevent="resizeSidebar(sidebarWidth - 20)" @keydown.right.prevent="resizeSidebar(sidebarWidth + 20)" @keydown.home.prevent="resizeSidebar(220)" @keydown.end.prevent="resizeSidebar(440)"><span></span></div>

    <main class="project-main" :class="{ 'single-tab': !tabBar && !sharedActive, 'has-notice': !!notice, 'shared-work-mode': sharedActive }">
      <header class="project-topbar" :class="{ 'source-preview-topbar': sharedActive && sharedSource }">
        <button v-if="!landing" class="icon-button navigation-toggle" title="项目导航" aria-label="项目导航" @click="navigationOpen = !navigationOpen"><FolderOpen :size="18"/></button>
        <button v-if="!landing && !sharedSource" class="home-entry back-home" type="button" aria-label="返回个人首页" title="返回个人首页" @click="returnHome">
          <ArrowLeft :size="16"/><span>个人首页</span>
        </button>
        <button v-if="sharedActive && sharedSource" class="icon-button source-preview-back" type="button" title="返回工作" aria-label="返回工作" @click="sharedSourceId = ''"><ArrowLeft :size="18"/></button>
        <template v-if="landing">
          <div class="welcome-brand"><span aria-hidden="true">N</span><strong>个人工作台</strong></div>
          <button class="home-entry" type="button" aria-haspopup="dialog" :disabled="loading || openingDraft || uploadingFiles" @click="openProjectManager"><FolderOpen :size="16"/>我的项目</button>
          <button v-if="calendarAvailable" class="home-entry" type="button" aria-haspopup="dialog" @click="inbox?.agenda()"><CalendarDays :size="16"/>我的会议</button>
          <button v-if="inboxVisible" class="home-entry inbox-entry" type="button" :aria-label="inboxLabel"
            aria-haspopup="dialog" :title="inboxDescription" :aria-description="inboxDescription" @click="inbox?.show()">
            <ListChecks :size="16"/>{{ inboxLabel }}<b v-if="inboxCount">{{ inboxCount }}</b>
          </button>
        </template>
        <div v-else><strong :title="sharedSource?.name">{{ sharedActive && sharedSource ? sharedSource.name : sharedActive || activeTab?.kind === 'home' ? '我的工作' : activeTab?.title }}</strong><small v-if="loadingWorkspace && !sharedActive">正在同步项目内容</small><small v-else>{{ currentProjectName }}</small></div>
        <DailyDesk v-if="!sharedActive && !sharedRouteLoading" :key="account" ref="daily" :actor="account" :project="project" :current="activeTab?.resource"
          :materials="starterMaterials" :loading-project="loadingWorkspace" :loaded-project="workspace?.project.id" :ensure="dailyProject" @refresh="loadWorkspace()" @notice="notice=$event"/>
        <button v-if="!projectManagerOpen && !sharedActive && !sharedRouteLoading" class="desktop-entry" type="button"
          aria-label="桌面助手" title="桌面助手 · 安装、连接与授权" aria-haspopup="dialog" @click="openDesktop()">
          <DesktopUpdateBadge :actor="account"/><span>桌面助手</span>
        </button>
        <button class="team-entry" type="button" title="查看团队进展、项目和会议" @click="openTeam()"><UsersRound :size="16"/>团队工作台</button>
        <template v-if="landing">
          <button class="home-entry identity" type="button" aria-label="账号与隐私" title="账号与隐私" @click="accountSettingsOpen=true"><UserRound :size="16"/><span>{{ account }}</span></button>
          <button class="icon-button home-exit" type="button" aria-label="退出登录" title="退出登录" @click="emit('logout')"><LogOut :size="16"/></button>
        </template>
        <button v-else class="icon-button" title="专注阅读" aria-label="专注阅读" @click="focusMode = !focusMode; assistant.open = false"><Eye :size="19"/></button>
      </header>
      <nav v-if="tabBar" class="work-tabs" aria-label="我的工作与待办">
        <button type="button" v-if="calendarAvailable" class="agenda-entry"
          aria-label="我的会议" title="查看我的会议" aria-haspopup="dialog" @click="inbox?.agenda()">
          <CalendarDays :size="15"/>我的会议
        </button>
        <button v-if="inboxVisible" class="inbox-entry" :aria-label="inboxLabel"
          :title="inboxDescription" :aria-description="inboxDescription" @click="inbox?.show()">
          <ListChecks :size="15"/>{{ inboxLabel }}<b v-if="inboxCount">{{ inboxCount }}</b>
          <span v-if="inboxHint" class="inbox-hint">{{ inboxHint }}</span>
        </button>
        <button v-if="related" class="inbox-entry" @click="returnToTask">回到团队任务</button>
        <button v-for="tab in tabs.length>1 ? tabs : []" :key="tab.id" type="button" :class="{ active: tab.id === activeTabId }" @click="activeTabId = tab.id"><span>{{ tab.title }}</span><X v-if="tab.kind !== 'home'" :size="13" @click.stop="closeTab(tab)"/></button></nav>
      <p v-if="notice" class="project-notice">{{ notice }}<button type="button" @click="notice = ''"><X :size="14"/></button></p>
      <section class="project-stage">
        <template v-if="sharedState">
          <ResourceWorkbench v-if="sharedSource" :key="`${sharedSource.id}-${sharedSource.currentVersion}`" :resource="sharedSource" :share-id="sharedState.id" />
          <AgentWorkOverview v-else :key="sharedState.id" :project="sharedState.project" :resources="sharedState.resources" :shared="sharedState" :work-id="sharedState.work.sessionId" @open-resource="showSharedSource" @resources-changed="refreshSharedState" />
        </template>
        <div v-else-if="sharedRouteLoading || loading || (!landing && loadingWorkspace && !workspace)" class="resource-state">正在整理项目空间</div>
        <div v-else-if="error" class="resource-state error" role="alert">{{ error }}
          <button class="text-button" type="button" @click="projectStore.initialize(account)">重新加载</button>
        </div>
        <div v-else-if="landing" class="day-home ux-surface" data-testid="personal-home">
          <PersonalDay v-if="inbox" data-testid="personal-work" home :day="inbox.day"
            @queue="(key, page) => inbox?.workQueue(key, page)" @weekly="inbox?.myWeek()" @closing="inbox?.closeDay($event)"
            @choose="inbox?.choose($event)" @retry="inbox?.retryDay()" @team="openTeam('/team')" @toggle="inbox?.toggleDay()" @all="inbox?.show()"/>
          <PersonalStart data-testid="personal-focus" v-model="firstGoal" home first :actor="account" @daily="daily?.prepare($event)"
            :busy="openingDraft || uploadingFiles" :problem="personalIssue" @start="preparePersonal"/>
        </div>
        <AgentWorkOverview v-else-if="activeTab?.kind === 'home' && project" :project="project" :internal="internalFiles" :resources="workspace?.resources ?? []" :work-id="canvasWorkId" @works="works = $event" @started="selectedWorkId = $event" @open-resource="openWorkflowResource" @open-browser-view="openBrowserView" @add-input="openSourceAdd" @resources-changed="loadWorkspace" @open-source="openCitationSource" @manage-data="openData" @use-as-input="useAsInput" @delete-resource="deleteResource">
          <template #today="{compact}">
            <PersonalDay v-if="inbox && !projectManagerOpen" :compact="compact" :day="inbox.day" @closing="inbox?.closeDay()"
              @choose="inbox?.choose($event)" @retry="inbox?.retryDay()" @team="openTeam('/team')" @toggle="inbox?.toggleDay()" @all="inbox?.show()"/>
          </template>
          <template #start>
            <PersonalStart v-model="firstGoal" :first="(!assistant.open || !!firstGoal) && !hasPersonalDraft" :key="project.id" :actor="account" :seed="assistant.input" @daily="daily?.prepare($event)" :busy="openingDraft || uploadingFiles" :problem="personalIssue"
              :has-draft="hasPersonalDraft" :materials="starterMaterials" @start="preparePersonal" @refresh="loadWorkspace()"/>
          </template>
        </AgentWorkOverview>
        <LibraryEntryView v-else-if="activeTab?.kind === 'library' && activeTab.entry && project" :entry="activeTab.entry" :project-id="project.id" :works="works" @changed="refreshLibrary" @use-as-input="useAsInput" @delete-resource="deleteResource" @open-source="openCitationSource"/>
        <ConnectionWorkspace v-else-if="activeTab?.kind === 'connections' && project" :key="project.id" :project-id="project.id" :connections="(workspace?.resources??[]).filter(r=>['DATABASE_CONNECTION','API_CONNECTION'].includes(r.resourceType))" @open-resource="openResource" @add-data="addConnection" />
        <BrowserLiveView v-else-if="activeTab?.kind === 'browser' && activeTab.taskId" :key="activeTab.taskId" :task-id="activeTab.taskId" @ended="browserViewEnded" />
        <DataView v-else-if="activeTab?.kind === 'data'" :project="project" />
        <ResourceWorkbench v-else-if="activeTab?.resource && activeTab.resource.resourceType !== 'WEB_URL'" :key="`${activeTab.resource.id}-${activeTab.resource.currentVersion}`" :resource="activeTab.resource" :location="resourceLocator(activeTab.resource)" @use-as-input="useAsInput" @manage-data="openData" @delete-resource="deleteResource" @open-source="openCitationSource" @resources-changed="loadWorkspace" />
        <ResourceWorkbench v-for="tab in landing ? [] : openWebTabs" v-show="!loading && !loadingWorkspace && !error && activeTabId === tab.id" :key="tab.id" :resource="tab.resource!" :location="resourceLocator(tab.resource!)" @use-as-input="useAsInput" @manage-data="openData" @delete-resource="deleteResource" @open-source="openCitationSource" @resources-changed="loadWorkspace" />
      </section>
    </main>

    <aside v-if="activeTab?.resource" class="context-sidebar"><header><strong>当前内容</strong></header><template v-if="activeTab?.resource"><component :is="iconFor(activeTab.resource)" :size="26"/><h3>{{ activeTab.resource.name }}</h3><dl><dt>位置</dt><dd>{{ resourcePath(activeTab.resource) }}</dd><dt>状态</dt><dd>{{ resourceStatus(activeTab.resource) }}</dd><dt>版本</dt><dd>第 {{ activeTab.resource.currentVersion }} 版</dd><template v-if="duplicateResourceName(activeTab.resource)"><dt>文件编号</dt><dd>{{ shortResourceId(activeTab.resource.id) }}</dd></template></dl><button class="primary-button" type="button" @click="useAsInput(activeTab.resource)"><Plus :size="15"/>用于当前工作</button></template><template v-else><WorkflowIcon :size="26"/><h3>项目空间</h3><p>选中文件或数据后，这里会显示版本与状态。</p></template></aside>
    <AssistantPanel :account="account" v-if="!landing" :combined-inbox="weTaskInbox" :defer-session="openingDraft || startingAgentWork" :project="sharedActive || sharedRouteLoading ? null : project" :shared="sharedActive || sharedRouteLoading" :shared-title="sharedState?.work.title" :share-state="sharedState ?? undefined" @shared-updated="refreshSharedState" @open-shared-artifact="showSharedSource" @open-browser-view="openBrowserView" @browser-view-ended="browserViewEnded" @work-created="selectedWorkId = $event; activeTabId = 'home'" @work-selected="selectedWorkId = $event; activeTabId = 'home'">
      <template #team-actions>
        <div v-if="!projectManagerOpen && !sharedActive && !sharedRouteLoading" class="mobile-inbox">
          <button type="button" aria-label="桌面助手" title="桌面助手 · 安装、连接与授权" aria-haspopup="dialog" @click="openDesktop()">
            <DesktopUpdateBadge :actor="account"/>
          </button>
          <button type="button" v-if="calendarAvailable" aria-label="我的会议" title="查看我的会议"
            aria-haspopup="dialog" @click="inbox?.agenda()"><CalendarDays :size="16"/></button>
          <button v-if="inboxVisible" :aria-label="inboxLabel" :title="inboxDescription" :aria-description="inboxDescription" @click="inbox?.show()">
            <ListChecks :size="16"/><span v-if="inboxCount == null">重试</span><template v-else><span v-if="!related || !inboxCount">待办</span>{{ inboxCount > 99 ? '99+' : inboxCount || '' }}</template>
          </button>
          <button v-if="related" aria-label="回到团队任务" @click="returnToTask">回到任务</button>
        </div>
      </template>
    </AssistantPanel>
    <div v-if="addPanelOpen" class="project-form-backdrop" @click.self="addPanelOpen = false"><section class="project-form-panel add-content-panel" :class="{ 'paste-content-panel': addPanelMode === 'paste' }"><header><div><strong>{{ addPanelMode === 'choose' ? '添加来源' : addPanelMode === 'url' ? '添加网站地址' : addPanelMode === 'paste' ? '粘贴外部结果' : connectionForm.sourceType === 'HTTP_API' ? '接入数据服务' : '连接数据库' }}</strong><small v-if="addPanelMode === 'choose'">文件、数据库、API、网页和外部助手结果都可以作为来源</small><small v-else-if="addPanelMode === 'paste'">先识别结构并核对，再加入项目</small></div><button class="icon-button" type="button" title="关闭" @click="addPanelOpen = false"><X :size="17"/></button></header>
      <div v-if="addPanelMode === 'choose'" class="add-source-list"><p>新增资料将保存到项目。需要用于某项工作时，请选择文件并交给该工作的助手。</p>
        <button type="button" @click="chooseAdd('upload-data')"><FileSpreadsheet :size="19"/><span><strong>上传数据文件</strong><small>CSV、Excel、Parquet 等结构化数据</small></span><ChevronRight :size="15"/></button>
        <button type="button" @click="chooseAdd('upload-knowledge')"><Upload :size="19"/><span><strong>上传资料文件</strong><small>PDF、Word、PPT、图片或文本</small></span><ChevronRight :size="15"/></button>
        <button type="button" @click="chooseAdd('database')"><Database :size="19"/><span><strong>连接数据库</strong><small>连接后选择数据表或视图</small></span><ChevronRight :size="15"/></button>
        <button type="button" @click="chooseAdd('api')"><Braces :size="19"/><span><strong>接入 API</strong><small>通过 HTTP 服务读取业务数据</small></span><ChevronRight :size="15"/></button>
        <button type="button" @click="chooseAdd('paste')"><ClipboardPaste :size="19"/><span><strong>粘贴外部助手结果</strong><small>支持表格、CSV、JSON 或文字结论，核对后再使用</small></span><ChevronRight :size="15"/></button>
        <button type="button" @click="chooseAdd('url')"><Globe2 :size="19"/><span><strong>添加网页</strong><small>验证可访问后作为研究资料</small></span><ChevronRight :size="15"/></button>
      </div>
      <div v-else-if="addPanelMode === 'connection'" class="form-stack add-connection-form">
        <template v-if="connectionForm.sourceType === 'HTTP_API'">
          <label><span>名称</span><input v-model="connectionForm.name" autofocus placeholder="例如：经营数据服务"></label>
          <label><span>接口地址</span><input v-model="connectionForm.jdbcUrl" placeholder="https://"></label>
          <label><span>访问令牌或密钥（可选）</span><div class="password-input"><input v-model="connectionForm.password" :type="connectionPasswordVisible ? 'text' : 'password'" autocomplete="new-password" placeholder="在这里填写，保存后仅显示已配置"><button type="button" :title="connectionPasswordVisible ? '隐藏密码' : '显示密码'" :aria-label="connectionPasswordVisible ? '隐藏密码' : '显示密码'" @click="connectionPasswordVisible = !connectionPasswordVisible"><EyeOff v-if="connectionPasswordVisible" :size="16"/><Eye v-else :size="16"/></button></div></label>
          <label><span>返回格式</span><select v-model="connectionForm.format"><option value="json">JSON</option><option value="jsonl">JSON Lines</option><option value="csv">CSV</option></select></label>
        </template>
        <template v-else>
          <label class="connection-import-field"><span>粘贴连接串，自动识别</span><div class="connection-import-control"><ClipboardPaste :size="17"/><input v-model="connectionForm.connectionText" autofocus placeholder="粘贴 JDBC、postgresql:// 或 host=... 连接串" @paste="pasteConnectionAddress"><button type="button" @click="recognizeConnectionAddress()">识别</button></div><small v-if="connectionRecognition" class="field-help" :class="{ 'connection-recognized': connectionRecognition.startsWith('已识别') }">{{ connectionRecognition }}</small><small v-else class="field-help">识别后会填入下方各项，保存前可逐项确认和修改。</small></label>
          <div class="connection-confirm-grid">
            <label><span>连接名称</span><input v-model="connectionForm.name" placeholder="例如：经营数据仓库"></label>
            <label><span>数据库类型</span><select v-model="connectionForm.sourceType" @change="connectionTypeChanged"><option value="POSTGRESQL">PostgreSQL</option><option value="MYSQL">MySQL</option><option value="OPENGAUSS">openGauss</option><option value="GAUSS_DWS">GaussDB(DWS)</option><option value="DUCKDB">DuckDB</option></select></label>
            <template v-if="connectionForm.sourceType !== 'DUCKDB'"><label class="connection-host-field"><span>主机地址</span><input v-model="connectionForm.host" placeholder="db.example.com"></label><label class="connection-port-field"><span>端口</span><input v-model="connectionForm.port" inputmode="numeric" placeholder="5432"></label><label class="wide"><span>数据库名</span><input v-model="connectionForm.database" placeholder="database"></label><label><span>用户名</span><input v-model="connectionForm.username" autocomplete="username"></label><label><span>密码</span><div class="password-input"><input v-model="connectionForm.password" :type="connectionPasswordVisible ? 'text' : 'password'" autocomplete="new-password" placeholder="保存后仅显示已配置"><button type="button" :title="connectionPasswordVisible ? '隐藏密码' : '显示密码'" :aria-label="connectionPasswordVisible ? '隐藏密码' : '显示密码'" @click="connectionPasswordVisible = !connectionPasswordVisible"><EyeOff v-if="connectionPasswordVisible" :size="16"/><Eye v-else :size="16"/></button></div></label><label class="wide"><span>连接参数（可选）</span><input v-model="connectionForm.parameters" placeholder="sslmode=require"></label></template>
            <label v-else class="wide"><span>DuckDB 文件路径</span><input v-model="connectionForm.database" placeholder="/data/analytics.duckdb"></label>
          </div>
        </template>
      </div>
      <div v-else-if="addPanelMode === 'paste'" class="paste-import-layout">
        <div class="form-stack paste-import-form"><div class="paste-meta-grid"><label><span>来源名称</span><input v-model="pasteForm.name" autofocus maxlength="300" placeholder="例如：问数助手返回的未入账明细"></label><label><span>来自哪个助手</span><input v-model="pasteForm.sourceAgent" maxlength="200" placeholder="例如：经营问数助手"></label></div><label><span>当时问了什么（建议填写）</span><input v-model="pasteForm.sourceQuestion" maxlength="2000" placeholder="保留原问题，后续才能判断口径"></label><label><span>粘贴原始结果</span><textarea v-model="pasteForm.content" rows="11" maxlength="5000000" placeholder="可粘贴网页表格、Markdown 表格、CSV、JSON 或文字结论" @input="pastePreview = null"></textarea></label><p class="form-help">表格会转成可计算的数据；纯文字只作为资料。原文、来源、问题、时间和内容指纹都会保留。</p></div>
        <section class="paste-preview" :class="{ empty: !pastePreview }"><template v-if="pastePreview"><header><div><strong>{{ pastePreview.structured ? '识别为可计算数据' : '识别为参考资料' }}</strong><small>{{ pastePreview.detectedFormat }} · {{ pastePreview.structured ? `${pastePreview.rowCount} 行 / ${pastePreview.columns.length} 列` : '不参与自动计算' }}</small></div><span>待确认</span></header><div v-if="pastePreview.structured" class="paste-table-wrap"><table><thead><tr><th v-for="column in pastePreview.columns" :key="column">{{ column }}</th></tr></thead><tbody><tr v-for="(row, rowIndex) in pastePreview.rows" :key="rowIndex"><td v-for="(cell, cellIndex) in row" :key="cellIndex">{{ cell }}</td></tr></tbody></table></div><div v-else class="paste-evidence-note">这段内容没有稳定的行列结构。确认后会保留为原始资料，分析时可引用，但不会假装成数值数据参与汇总。</div><ul v-if="pastePreview.warnings.length" class="paste-warnings"><li v-for="warning in pastePreview.warnings" :key="warning">{{ warning }}</li></ul></template><template v-else><ClipboardPaste :size="24"/><strong>先预览，再加入项目</strong><span>系统会识别结构、展示样例并提示风险，不会直接把外部模型的回答当成事实。</span></template></section>
      </div>
      <div v-else class="form-stack"><label><span>网站名称</span><input v-model="urlForm.name" autofocus placeholder="例如：公司年度报告页面"></label><label><span>网站地址</span><input v-model="urlForm.url" placeholder="https://example.com/report"></label><p class="form-help">保存后可在工作区直接访问，也可以作为工作流的参考输入。</p></div>
      <p v-if="addPanelMode === 'connection' && connectionError" class="connection-save-error">{{ connectionError }}</p><p v-if="addPanelMode === 'paste' && pasteError" class="connection-save-error">{{ pasteError }}</p>
      <footer v-if="addPanelMode !== 'choose'"><button class="secondary-button" type="button" :disabled="savingContent" @click="addPanelMode = 'choose'">返回</button><template v-if="addPanelMode === 'paste'"><button v-if="!pastePreview" class="primary-button" type="button" :disabled="savingContent" @click="previewPastedContent">{{ savingContent ? '正在识别' : '预览并检查' }}</button><button v-else class="primary-button" type="button" :disabled="savingContent" @click="savePastedContent">{{ savingContent ? '正在加入' : '确认无误，加入项目' }}</button></template><button v-else class="primary-button" type="button" :disabled="savingContent" @click="addPanelMode === 'url' ? saveUrl() : saveConnection()">{{ savingContent ? (addPanelMode === 'connection' ? '正在验证连接' : '正在保存') : '保存' }}</button></footer>
    </section></div>
    <div v-if="projectManagerOpen" class="project-manager-backdrop" @click.self="!openingDraft && (projectManagerOpen = false)">
      <section class="project-manager-panel" role="dialog" aria-modal="true" aria-label="我的项目">
        <header>
          <div><LayoutGrid :size="20"/><div><strong>我的项目</strong><small>个人项目与共享给我的项目</small></div></div>
          <button class="icon-button" type="button" title="关闭" aria-label="关闭我的项目" :disabled="openingDraft" @click="projectManagerOpen = false"><X :size="18"/></button>
        </header>
        <div class="project-manager-toolbar">
          <span v-if="projectStore.projects.length + receivedProjects.length">{{ projectStore.projects.length + receivedProjects.length }} 个项目</span>
          <button class="primary-button" type="button" @click="newProject"><Plus :size="15"/>新建项目</button>
        </div>
        <div class="project-groups">
         <section aria-label="个人项目"><h3><UserRound :size="14"/>个人项目<span>{{projectStore.projects.length}}</span></h3>
         <p v-if="error" role="alert">{{ error }} <button type="button" class="text-button" @click="projectStore.initialize(account)">重试</button></p>
         <p v-else-if="!projectStore.projects.length" class="project-group-empty">还没有个人项目</p>
         <div v-else class="project-list">
          <article v-for="item in projectStore.projects" :key="item.id" :class="{ active: !landing && item.id === (sharedActive ? sharedState?.project.id : project?.id) }"><button class="project-card-main" type="button" @click="selectProject(item)"><span class="project-card-icon"><FolderOpen :size="20"/></span><span><strong>{{ item.name }}</strong><small>{{ item.personalSpace ? '首页起草与团队委派的个人空间' : item.description }}</small><i>{{ !landing && item.id === project?.id && !sharedActive ? '当前项目' : '打开项目' }}</i></span></button><div class="project-card-actions"><button class="icon-button" type="button" title="编辑项目" @click="editProject(item)"><Pencil :size="15"/></button><button class="icon-button danger" type="button" title="删除项目" @click="deleteProject(item)"><Trash2 :size="15"/></button></div></article>
         </div></section>
         <section v-if="receivedProjects.length" aria-label="共享给我"><h3><UsersRound :size="14"/>共享给我<span>{{receivedProjects.length}}</span></h3>
          <div class="project-list">
           <article v-for="item in receivedProjects" :key="item.projectId" class="shared-project-card" :class="{ active: sharedActive && sharedState?.project.id === item.projectId }"><button class="project-card-main" type="button" @click="openSharedFlow(item.id)"><span class="project-card-icon shared"><UsersRound :size="20"/></span><span><strong :title="item.projectName">{{ item.projectName }}</strong><span class="shared-origin" :title="sharedLabel(item)"><UsersRound :size="12"/><span>{{sharedLabel(item)}}</span></span><small>{{item.flowCount}} 个工作流</small></span></button></article>
          </div>
         </section>
        </div>
      </section>
    </div>
    <div v-if="projectFormOpen" class="project-form-backdrop" @click.self="projectFormOpen = false"><section class="project-form-panel"><header><strong>{{ editingProjectId ? '编辑项目' : '新建项目' }}</strong><button class="icon-button" type="button" title="关闭" @click="projectFormOpen = false"><X :size="17"/></button></header><div class="form-stack"><label><span>项目名称</span><input v-model="projectName" maxlength="200" autofocus placeholder="例如：年度预算分析"></label><label><span>项目说明</span><textarea v-model="projectDescription" rows="4" maxlength="2000" placeholder="这个项目准备完成什么工作"></textarea></label></div><footer><button class="secondary-button" type="button" @click="projectFormOpen = false">取消</button><button class="primary-button" type="button" :disabled="savingProject" @click="saveProject">{{ savingProject ? '正在保存' : '保存项目' }}</button></footer></section></div>
    <div v-if="folderFormOpen" class="project-form-backdrop" @click.self="folderFormOpen = false"><section class="project-form-panel compact-panel"><header><strong>{{ folderEditingId ? '重命名目录' : '新建目录' }}</strong><button class="icon-button" type="button" title="关闭" @click="folderFormOpen = false"><X :size="17"/></button></header><div class="form-stack"><label><span>目录名称</span><input v-model="folderName" maxlength="200" autofocus placeholder="例如：月度盘点资料" @keydown.enter="saveFolder"></label><label v-if="!folderEditingId"><span>所在分类</span><select v-model="folderRoot"><option v-for="root in treeRoots" :key="root.id" :value="root.id">{{ root.label }}</option></select></label></div><footer><button class="secondary-button" type="button" @click="folderFormOpen = false">取消</button><button class="primary-button" type="button" @click="saveFolder">保存</button></footer></section></div>
    <div v-if="movingResource" class="project-form-backdrop" @click.self="movingResource = null"><section class="project-form-panel compact-panel"><header><div><strong>移动内容</strong><small>{{ bulkMoving ? `已选择 ${selectedResources.length} 项` : movingResource.name }}</small></div><button class="icon-button" type="button" title="关闭" @click="movingResource = null"><X :size="17"/></button></header><div class="form-stack"><label><span>目标目录</span><select v-model="targetFolderId"><option value="">{{ treeRoots.find(item => storageRoot(item.id) === movingResource?.rootKind)?.label }}（根目录）</option><option v-for="folder in moveFolderOptions" :key="folder.id" :value="folder.id">{{ folder.label }}</option></select></label><p v-if="moveFolderOptions.length === 0" class="form-help">这个分类下还没有自定义目录，可以先在左侧点击 + 创建。</p></div><footer><button class="secondary-button" type="button" @click="movingResource = null">取消</button><button class="primary-button" type="button"  :disabled="movingBusy" @click="moveResource">{{ movingBusy ? '正在移动' : '移动' }}</button></footer></section></div>
  </div>
</template>

<style scoped>
.resource-sidebar .workflow-picker {
  margin: 2px 10px 8px;
  padding: 0;
  border: 0;
  max-height: none;
  overflow: visible;
}
.picker-heading {
  display: flex;
  align-items: center;
  justify-content: space-between;
  min-height: 32px;
  padding-inline: 6px 0;
  color: var(--text-body);
}
.picker-heading strong { font-size: var(--font-body); font-weight: 600; }
.picker-heading button {
  display: grid;
  place-items: center;
  width: 32px;
  height: 32px;
  padding: 0;
  border: 0;
  border-radius: 5px;
  background: transparent;
  color: inherit;
  cursor: pointer;
}
.picker-heading button:hover:not(:disabled) { background: var(--surface-hover); }
.picker-heading button:disabled { opacity: .45; cursor: default; }
.picker-row {
  position: relative;
  display: grid;
  grid-template-columns: auto minmax(0, 1fr) auto;
  align-items: center;
  column-gap: 8px;
  min-height: 40px;
  padding: 8px 10px;
  box-sizing: border-box;
  border-radius: 6px;
  background: var(--surface-subtle);
  color: var(--text-muted);
}
.picker-icon { color: var(--blue-700); }
.picker-copy { display: grid; gap: 2px; }
.picker-copy span {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: var(--text-strong);
  font-size: var(--font-control);
  font-weight: 500;
  line-height: 1.5;
}
.picker-copy small { font-size: var(--font-caption); line-height: 1.5; }
.picker-row:hover:has(select:enabled) { background: var(--surface-hover); }
.picker-row:has(select:focus-visible) { outline: 2px solid var(--blue-600); outline-offset: 1px; }
/* The native select owns the whole row, including touch and keyboard input. */
.picker-row select { position: absolute; inset: 0; width: 100%; height: 100%; margin: 0; opacity: 0; cursor: pointer; font: inherit; }
.picker-row select:disabled { cursor: default; }
@media (forced-colors: active) {
  .picker-row { border: 1px solid ButtonText; }
  .picker-row:has(select:focus-visible) { outline-color: Highlight; }
}
.project-manager-backdrop{z-index:1100;padding:12px}
.project-manager-panel { min-width: 0; max-width: 100%; max-height: min(720px, 94dvh); }
.resume-work{padding:12px;border-radius:8px;background:#f2f7ff;display:flex;align-items:center;gap:12px;flex-wrap:wrap}
.resume-work p{flex:1 1 180px;margin:0}
.project-form-backdrop{z-index:1110}

.project-groups{min-height:0;overflow:auto;padding:16px 18px 20px}.project-groups>section+section{margin-top:22px}.project-groups h3{display:flex;align-items:center;gap:7px;margin:0 0 10px;color:#5d7086;font-size:12px;font-weight:500}.project-groups h3>span{color:#8b9bad;font-size:11px}.project-groups .project-list{padding:0;overflow:visible}.project-group-empty{margin:0;padding:8px 0;color:#8b9bad;font-size:12px}.project-list .shared-project-card{grid-template-columns:minmax(0,1fr)}.project-card-icon.shared{background:#edf5f2;color:#408474}.shared-origin{display:flex;align-items:center;gap:5px;min-width:0;max-width:100%;font-size:11px;color:#548477}.shared-origin>svg,.shared-work-label>svg{flex-shrink:0}.shared-origin>span,.shared-work-label>span{overflow:hidden;text-overflow:ellipsis;white-space:nowrap}.project-switcher .shared-origin{margin-top:6px}.shared-work-label{display:flex;align-items:center;gap:4px;max-width:42%;min-width:0;color:#548477}.project-groups .project-card-main strong{white-space:normal;overflow-wrap:anywhere;line-height:1.5}@media(max-width:600px){.project-groups .project-list{grid-template-columns:minmax(0,1fr)}}

.library-file-manager-mask{position:fixed;inset:0;z-index:2900;background:#172b4d44;display:grid;place-items:center;padding:20px}.library-file-manager{background:white;border-radius:10px;padding:22px;width:680px;max-width:100%;box-sizing:border-box;color:#415974}.library-file-manager header,.library-file-manager footer{display:flex;align-items:center;justify-content:space-between;gap:15px}.library-file-manager p{font-size:12px;color:#7a8da5}.library-file-manager>div{max-height:55vh;overflow:auto;margin:14px 0}.library-file-manager label{display:flex;gap:10px;padding:10px 0;font-size:13px;overflow-wrap:anywhere}.library-file-manager small{display:block;color:#8b9bae;margin-top:5px}.library-file-manager button{border:1px solid #dce4ed;background:white;padding:6px 10px;border-radius:5px;cursor:pointer}.library-file-manager footer button{color:#ae4848}.library-file-manager button:disabled{opacity:.5}
</style>

<style scoped>
.team-entry {
  flex-shrink: 0;
  display: inline-flex;
  align-items: center;
  gap: 6px;
  margin: 0 10px 0 auto;
  padding: 7px 10px;
  background: #eef5ff;
  border: 0;
  border-radius: 6px;
  font-size: 13px;
  font-weight: 600;
  color: var(--blue-700);
}
.inbox-entry, .agenda-entry { flex: 0 0 auto; gap: 6px; color: #1f56a6; font-size: var(--font-control); white-space: nowrap; min-height: 36px; }
.work-tabs .inbox-entry { max-width: 220px; }
.inbox-entry:focus-visible, .agenda-entry:focus-visible, .mobile-inbox button:focus-visible { outline: 2px solid #215fc8; outline-offset: -2px; }
.inbox-entry b { font-size: var(--font-caption); border-radius: 10px; padding: 1px 6px; color: white; background: #255bba; }
.inbox-entry .inbox-hint { font-size: var(--font-caption); font-weight: 500; color: #385688; }
@media (max-width: 640px) {
  .work-tabs .inbox-hint { display: none; }
}
.personal-draft { display: grid; gap: 12px; line-height: 1.6; }
.personal-draft p { margin: 0; }
.draft-sources { display: flex; flex-wrap: wrap; gap: 4px 14px; min-width: 0; }
.draft-sources button { min-height: 36px; text-align: left; overflow-wrap: anywhere; line-height: 1.5; }
.personal-draft textarea { font-size: 14px; line-height: 1.6; }
.team-btn + .team-btn { margin-left: 8px; }
.mobile-inbox { display: none; }
@media (max-width: 980px) {
  .project-shell.assistant-open .work-tabs :is(.inbox-entry, .agenda-entry) { display: none; }
  .mobile-inbox { display: inline-flex; align-items: center; flex: none; gap: 4px; }
  .mobile-inbox button { display: inline-flex; align-items: center; gap: 4px; padding: 6px; min-height: 36px; border: 0; border-radius: 6px; color: #2052a3; background: #eef5ff; white-space: nowrap; font-size: var(--font-control); }
  .project-shell :deep(.assistant-control-row:has(.mobile-inbox)) { gap: 5px; }
}
@media (max-width: 420px) {
  .project-shell :deep(.assistant-control-row:has(.mobile-inbox) .agent-model-trigger) { width: 32px; justify-content: center; }
  .project-shell :deep(.assistant-control-row:has(.mobile-inbox) .agent-model-trigger span) { position: absolute; width: 1px; height: 1px; overflow: hidden; clip-path: inset(50%); }
  .project-shell :deep(.assistant-control-row:has(.mobile-inbox) .agent-model-trigger svg) { flex: none; width: 16px; height: 16px; }
  .project-shell :deep(.assistant-control-row:has(.mobile-inbox) .assistant-session-switcher) { grid-template-columns: minmax(0, 1fr) 32px; }
  .project-shell :deep(.assistant-control-row:has(.mobile-inbox) .assistant-session-switcher > svg) { display: none; }
}
.desktop-entry { display: inline-flex; flex: none; align-items: center; justify-content: center; min-height: 36px; min-width: 36px; gap: 6px; padding: 6px 9px; color: #234970; background: transparent; border: 0; border-radius: 7px; font-size: var(--font-control); cursor: pointer; }
.desktop-entry:hover { background: #eef5ff; }
.desktop-entry:focus-visible { outline: 2px solid #215fc8; outline-offset: -2px; }
.desktop-entry + .team-entry { margin-left: 0; }
.project-topbar { container-type: inline-size; column-gap: 4px; }
.project-topbar > div { margin-right: 6px; }
@media (max-width: 450px) {
  .project-manager-panel > header, .project-manager-toolbar { padding-inline: 12px; }
  .project-topbar { padding-inline: 8px; }
}
.project-topbar .desktop-entry { margin-inline: auto 4px; }
@container (max-width: 420px) {
  .desktop-entry span, .project-topbar :deep(.daily-button span) { display: none; }
}
@media (max-width: 980px) {
  .project-shell.assistant-open:has(.assistant-codex-panel) .project-topbar .desktop-entry { display: none; }
}
.team-entry:hover { background: #e1edfe; }
.project-topbar > div { min-width: 0; }
.project-topbar > div :is(strong, small) { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.project-manager-toolbar { gap: 6px; flex-wrap: wrap; }
.project-shell.is-landing { display:block; min-width:0; width:100%; height:100dvh; overflow:hidden; }
.project-shell.is-landing .project-main { height:100%; min-height:0; }
.project-main.single-tab { grid-template-rows:auto minmax(0,1fr); }
.project-main.single-tab.has-notice { grid-template-rows:auto auto minmax(0,1fr); }
.single-tab .project-topbar { min-height:52px; }
.is-landing .project-topbar {
  flex-wrap:wrap; justify-content:flex-start; gap:4px; height:auto; min-height:60px;
  padding:8px clamp(12px,3vw,52px);
}
.welcome-brand, .home-entry { display:inline-flex; align-items:center; gap:8px; }
.is-landing .welcome-brand { margin-right:16px; }
.welcome-brand > span { display:grid; place-items:center; width:32px; height:32px; color:white; background:#255db2; border-radius:9px; font-weight:600; }
.home-entry { min-height:36px; cursor:pointer; border:0; background:none; padding:6px 9px; border-radius:7px; color:#304e72; font-size:var(--font-control); }
.home-entry:hover { background:var(--surface-hover); }
.home-entry:focus-visible { outline:2px solid var(--el-color-primary,#215fc8); }
.back-home { flex:none; white-space:nowrap; }
@container (max-width: 680px) {
  .back-home { width:36px; justify-content:center; }
  .back-home span { display:none; }
}
.home-entry.identity span { max-width:12ch; overflow:hidden; white-space:nowrap; text-overflow:ellipsis; }
.is-landing .team-entry:not(:hover) { background:transparent; color:#304e72; font-weight:500; }
.is-landing .project-topbar .desktop-entry { margin-inline:0; }
.is-landing .project-topbar :deep(.daily-button) { margin-left:auto; }
.day-home {
  width:min(1264px,100%); padding:clamp(20px,4vh,48px) 24px 48px; margin-inline:auto;
  display:grid; align-items:start; gap:20px; grid-template-columns:minmax(0,1fr); box-sizing:border-box;
}
.day-home :deep(.personal-start), .day-home :deep(.personal-day) {
  width:100%; margin:0; min-width:0; padding:24px; border:1px solid #dde5f0; border-radius:16px;
  box-sizing:border-box; box-shadow:0 3px 14px #2b4e7b06;
}
.day-home :deep(.personal-start) { background:linear-gradient(150deg,#f1f6ff,white 42%); }
.day-home :deep(.personal-day) { padding-block:20px 12px; }
@media(min-width:1060px) {
  .day-home:has(.personal-day article, .personal-day.filtered) { grid-template-columns:minmax(0,1fr) minmax(0,1.08fr); }
  .day-home:has(.personal-start .personal-answer) { grid-template-columns:minmax(0,.72fr) minmax(0,1.28fr); }
  .day-home:not(:has(.personal-day article, .personal-day.filtered, .personal-answer)) { max-width:900px; }
}
@media(max-width:1059px) {
  .day-home { max-width:840px; gap:14px; }
  .day-home :deep(.personal-day) { padding:12px 16px; }
}
@media(max-width:1110px) {
  .is-landing .project-topbar { padding-inline:12px; }
  .is-landing .identity span, .is-landing .desktop-entry span { display:none; }
  .is-landing .identity { gap:0; }
}
@media(max-width:874px) {
  .is-landing .welcome-brand { order:-2; margin-right:auto; }
  .is-landing .team-entry,.is-landing .desktop-entry,.is-landing .identity,.home-exit { order:-1; }
  .is-landing .project-topbar:before { content:""; width:100%; }
  .is-landing .project-topbar :deep(.daily-button) { order:1; }
  .home-entry { gap:4px; padding-inline:6px; }
}
@media(max-width:520px) {
  .day-home { padding:10px 10px 32px; }
  .day-home :deep(.personal-start) { padding:14px; }
  .day-home :deep(.personal-day) { padding:10px 12px; }
  .is-landing .project-topbar { padding:4px 8px; gap:2px; }
  .is-landing .welcome-brand { gap:4px; }
  .is-landing .welcome-brand > span { width:25px; height:25px; border-radius:6px; }
  .is-landing .team-entry { margin-left:0; padding-inline:6px; }
  .home-entry { padding-inline:4px; }
}
</style>
