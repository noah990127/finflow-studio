<script setup lang="ts">
import { computed, defineAsyncComponent, ref, watch } from 'vue'
import { CalendarClock, CheckCircle2, Circle, Flag, Link2, Kanban, List, Pencil, Plus, Target, X } from 'lucide-vue-next'
import ObjectivePanel from './ObjectivePanel.vue'
import DirectoryEditor from './DirectoryEditor.vue'
import { ElMessageBox } from 'element-plus'
import { useWeTaskWorkspace } from './useWeTaskWorkspace'
import { write } from './api'
import { dateTime, namesOf } from './labels'
import { acceptance, indexUnits, projectChoices } from './directory'
import { toInstant, toLocal } from './formSupport'
import { editablePlan } from './projectPlanning'
import { executionProgress, type Directory, type Group, type Project, type ProjectPlan, type TaskScope } from './types'

const ProjectConnections = defineAsyncComponent(() => import('./ProjectConnections.vue'))
const props = defineProps<{ directory: Directory, account: string, groups?: Group[] | null, projectId?: string, initialObjective?: string, revision?: number }>()
const emit = defineEmits<{ changed: [], clear: [], drill: [scope: TaskScope], create: [scope: TaskScope], meeting: [id: string], queued: [], task: [id: string] }>()
const statuses: Record<string,string> = {
  PLANNED: '筹备中', ACTIVE: '进行中', PAUSED: '已暂停', COMPLETED: '已完成', ARCHIVED: '已归档',
}
const modes = [{ name: '列表', icon: List }, { name: '看板', icon: Kanban }, { name: '时间线', icon: CalendarClock }]
const mode = ref('列表')
const search = ref('')
const status = ref('')
const limit = ref(24)
const index = computed(() => indexUnits(props.directory.units, props.directory.members))
const names = computed(() => namesOf(props.directory))
const managedUnits = computed(() => new Set(props.directory.managedUnits))
const managedProjects = computed(() => new Set(props.directory.managedProjects))
const units = computed(() => index.value.rows.filter(row => managedUnits.value.has(row.id)))
const stats = computed(() => new Map((props.groups || []).filter(g => g.dimension === 'project').map(g => [g.projectId, g])))
const focusId = ref(props.projectId || '')
watch(() => props.projectId, id => {
  focusId.value = id || ''
  if (id) {
    search.value = status.value = ''
    mode.value = '列表'
  }
})
function clearFocus() {
  focusId.value = ''
  emit('clear')
}
const matches = computed(() => {
  const q = search.value.trim().toLowerCase()
  return props.directory.projects.filter(p => {
    if (focusId.value && p.id !== focusId.value) return false
    if (status.value && status.value !== p.status) return false
    return !q || [p.name, p.goal, p.owner, p.plan?.projectType || '', p.plan?.priority || '', p.plan?.description || '',
      ...(p.plan?.unitIds || []).map(names.value.unit), names.value.person(p.owner), index.value.labels.get(p.unitId) || '']
      .some(s => s.toLowerCase().includes(q))
  }).map(project => {
    const group = stats.value.get(project.id)
    return {
      project, group, accepted: acceptance(group), progress: executionProgress(group),
      milestones: [...project.milestones].sort((a,b) => Date.parse(a.dueAt) - Date.parse(b.dueAt)),
    }
  })
})
const columns = computed(() => {
  if (mode.value !== '看板') return [{ label: '', rows: matches.value }]
  return Object.entries(statuses).map(([key, label]) => ({
    label, rows: matches.value.filter(row => row.project.status === key),
  })).filter(column => column.rows.length)
})
const timeline = computed(() => matches.value.flatMap(({project, milestones}) => {
  const events = milestones.map(m => ({ ...m, project }))
  if (project.startAt) events.push({ project, name: '计划启动', dueAt: project.startAt, completed: false })
  if (project.dueAt) events.push({ project, name: '计划结束', dueAt: project.dueAt, completed: false })
  return events
}).sort((a,b) => Date.parse(a.dueAt) - Date.parse(b.dueAt)))
watch([mode, status, search], () => { limit.value = 24 })

const edit = ref<Project & { plan: ProjectPlan }>()
const participation = computed(() => units.value.filter(u => u.id !== edit.value?.unitId)
  .map(u => ({ value: u.id, label: u.path })))
const objectiveId = ref(props.initialObjective || '')
watch(() => props.directory.projects, projects => {
  if (objectiveId.value && !projects.some(p => p.id === objectiveId.value)) objectiveId.value = ''
})
const connectionId = ref('')
const connected = computed(() => props.directory.projects.find(p => p.id === connectionId.value && managedProjects.value.has(p.id)))
const canAssign = computed(() => !!edit.value && managedUnits.value.has(edit.value.unitId))
const choices = computed(() => projectChoices(props.directory, index.value, edit.value?.unitId || '', edit.value?.id || ''))
const people = computed(() => choices.value.people.filter(m => m.value !== edit.value?.owner))
const teamToAdd = computed(() => {
  const draft = edit.value
  if (!draft?.unitId || !canAssign.value) return []
  const selected = new Set([...draft.memberIds, draft.owner])
  return props.directory.members
    .filter(m => m.enabled && m.unitId === draft.unitId && !selected.has(m.username))
    .map(m => m.username)
})
const suggestedLead = computed(() => {
  if (edit.value?.id || !edit.value?.unitId || !canAssign.value) return
  const managers = props.directory.members.filter(m => m.enabled && m.unitId === edit.value?.unitId && m.role === 'MANAGER')
  if (managers.length === 1 && managers[0].username !== edit.value.owner) return managers[0]
})

const compact = ref(false)
const connectAfterCreate = ref(false)
const created = ref('')
const { board, busy, issue, notice, reload, stage, detach, refreshSources, waiting, selected, lookup, resetRead, read, importing, options, lookupMessage }
  = useWeTaskWorkspace(() => props.directory.tenant.id, id => {
    if (connectAfterCreate.value) created.value = id
    emit('changed')
  })
watch(() => props.directory.projects, () => void refreshSources())
watch(selected, key => {
  const project = read.value?.items.find(p => p.key === key)
  if (project && edit.value) edit.value.name = project.name
})
function bringIn(project?: Project) {
  open(project)
  compact.value = true
  void lookup()
}
async function disconnect(project:Project) {
  const tenant=props.directory.tenant.id
  const actor=props.account
  try {
    await ElMessageBox.prompt('只归档工作台中的项目，保留历史记录。WeTask 项目及工单不变。需先完成任务、暂停会议自动化。以后只可重新接入原项目。请输入完整项目名「'+project.name+'」。',
      '仅解除工作台关联', {confirmButtonText:'确认解除关联',cancelButtonText:'取消',type:'warning',
        inputValidator:text=>text===project.name || '名称不一致'})
  } catch { return }
  if (tenant===props.directory.tenant.id && actor===props.account) await detach(project)
}
async function remoteAction(project: Project, operation: 'REFRESH' | 'DELETE') {
  const tenant = props.directory.tenant.id
  let deleteName = ''
  if (operation === 'DELETE') {
    try {
      const result = await ElMessageBox.prompt('将删除 WeTask 中的项目，团队保留历史记录。请输入完整项目名「' + project.name + '」。',
        '删除 WeTask 项目', { confirmButtonText: '删除 WeTask 项目', cancelButtonText: '取消',
          inputValidator: text => text === project.name || '名称不一致', type: 'warning' })
      deleteName = result.value
    } catch { return }
  }
  if (tenant !== props.directory.tenant.id || busy.value) return
  try { await stage(operation, { ...project, confirmed: true, plan: null }, deleteName) }
  catch { /* visible in status area */ }
}
defineExpose({
  create(andConnect: boolean) {
    if (!managedUnits.value.size) return
    open()
    compact.value = true
    connectAfterCreate.value = andConnect
  },
  connect(id: string) {
    if (managedProjects.value.has(id)) connectionId.value = id
  },
})
watch(() => props.directory, directory => {
  if (!created.value || !directory.projects.some(p => p.id === created.value)) return
  if (connectAfterCreate.value && directory.managedProjects.includes(created.value)) connectionId.value = created.value
  created.value = ''
})
function open(project?: Project) {
  resetRead()
  compact.value = !!board.value?.enabled && !project
  connectAfterCreate.value = false
  created.value = ''
  if (project) {
    edit.value = {
      ...project, plan: editablePlan(project.plan), memberIds: project.memberIds.filter(id => id !== project.owner),
      startAt: toLocal(project.startAt), dueAt: toLocal(project.dueAt),
      milestones: project.milestones.map(m => ({ ...m, dueAt: toLocal(m.dueAt) })),
    }
    return
  }
  const current = props.directory.members.find(m => m.username === props.account)
  edit.value = {
    id: '', version: 0, name: '', unitId: current?.unitId || '', owner: props.account, goal: '', status: 'ACTIVE',
    memberIds: [], milestones: [], plannedProgress: 0, startAt: '', dueAt: '', plan: editablePlan(),
  }
}
watch(managedProjects, projects => {
  if (!projects.has(connectionId.value)) connectionId.value = ''
  if (edit.value?.id && !projects.has(edit.value.id)) edit.value = undefined
  if (edit.value && !edit.value.id && !managedUnits.value.size) edit.value = undefined
})
watch([() => props.directory.tenant.id, () => props.account], () => {
  objectiveId.value = ''
  edit.value = undefined
  connectionId.value = ''
  search.value = status.value = ''
})
function changeOwner(username: string) {
  if (!edit.value) return
  edit.value.memberIds = edit.value.memberIds.filter(id => id !== username)
}
function changeUnit() {
  const draft = edit.value!
  draft.plan.unitIds = draft.plan.unitIds.filter(id => id !== draft.unitId)
  if (!choices.value.owners.some(option => option.value === draft.owner)) draft.owner = ''
}
function review() {
  const preview = reviewChanges()
  if (!board.value?.enabled) return preview
  if (importing.value && !selected.value) throw new Error('请选择本人 WeTask 项目')
  return (importing.value ? '将从 WeTask 读取项目名称、目标和状态。'
    : '将' + (edit.value?.id ? '修改' : '新建') + ' WeTask 项目「' + edit.value!.name + '」。') + preview
}
function reviewChanges() {
  const draft = edit.value!
  if (!draft.owner) throw new Error('请选择项目负责人')
  if (draft.startAt && draft.dueAt && draft.startAt > draft.dueAt) throw new Error('计划结束时间应晚于启动时间')
  if (canAssign.value) {
    const available = new Set(people.value.map(person => person.value))
    if (draft.memberIds.some(name => !available.has(name))) throw new Error('成员超出当前部门范围，请调整成员或归属部门')
  }
  const original = props.directory.projects.find(p => p.id === draft.id)
  const previous = new Set(original?.memberIds)
  const next = new Set([...draft.memberIds, draft.owner])
  const added = [...next].filter(id => !previous.has(id))
  const removed = [...previous].filter(id => !next.has(id))
  if (!original || added.length || removed.length || original.owner !== draft.owner) {
    const describe = (ids: string[]) => ids.slice(0, 4).join('、') + (ids.length > 4 ? ' 等 ' + ids.length + ' 人' : '')
    const changes = [added.length && '加入 ' + describe(added), removed.length && '移出 ' + describe(removed)].filter(Boolean).join('，')
    return '“' + draft.name + '”由 ' + names.value.person(draft.owner) + '（' + draft.owner + '）负责，成员共 ' + next.size +
      ' 人。' + (changes ? changes + '。' : '') + '成员可查看目标和计划，任务按授权展示。'
  }
  if (original.status !== draft.status) return '将“' + draft.name + '”的状态改为“' + statuses[draft.status] + '”。任务仍需单独验收。'
  return ''
}
async function save() {
  const { id, version, startAt, dueAt, milestones, ...fields } = edit.value!
  if (!board.value) throw new Error('项目来源未确认，请重试')
  const body = {
    ...fields, ...(id ? { id, version } : {}), confirmed: true,
    startAt: toInstant(startAt || ''), dueAt: toInstant(dueAt || ''),
    memberIds: [...new Set([...fields.memberIds, fields.owner])],
    milestones: milestones.map(m => ({ ...m, dueAt: toInstant(m.dueAt) })),
  }
  if (board.value.enabled) {
    await stage(importing.value ? 'CONNECT' : id ? 'UPDATE' : 'CREATE', body)
    return
  }
  const result = await write<{ id: string }>(props.directory.tenant.id, '/projects', body)
  if (!id && connectAfterCreate.value) {
    if (managedProjects.value.has(result.id)) connectionId.value = result.id
    else created.value = result.id
  }
}
function saved() {
  if (!edit.value?.id) {
    if (focusId.value) clearFocus()
    search.value = status.value = ''
    mode.value = '列表'
  }
  edit.value = undefined
  resetRead()
  emit('changed')
}
</script>

<template>
  <section class="projects ux-surface">
    <header>
      <div class="modes" aria-label="项目视图">
        <button v-for="option in modes" :key="option.name" :aria-pressed="mode === option.name" @click="mode = option.name">
          <component :is="option.icon" :size="15" />{{ option.name }}
        </button>
      </div>
      <button v-if="focusId" class="team-link" @click="clearFocus"><X :size="14" />显示全部项目</button>
      <div v-else-if="directory.projects.length" class="filters">
        <input v-model="search" type="search" class="team-input" aria-label="查找项目" placeholder="查找项目、部门或负责人" />
        <select v-model="status" class="team-input" aria-label="项目状态">
          <option value="">全部状态</option>
          <option v-for="(label, key) in statuses" :key="key" :value="key">{{ label }}</option>
        </select>
      </div>
      <template v-if="managedUnits.size && board">
        <button v-if="board.enabled" class="team-btn primary" :disabled="busy || waiting" @click="bringIn()"><Link2 :size="16" />从 WeTask 接入</button>
        <button class="team-btn" :class="{ primary: !board.enabled }" :disabled="busy || waiting" @click="open()"><Plus :size="16" />{{ board.enabled ? '新建 WeTask 项目' : '新建项目' }}</button>
      </template>
    </header>
    <p v-if="issue" class="ux-caption" role="alert">{{ issue }} <button class="team-link" :disabled="busy" @click="reload()">刷新</button></p>
    <p v-else-if="notice" role="status" class="ux-caption">{{ notice }}</p>

    <div v-if="!matches.length" class="team-box empty">
      <Flag :size="22" />
      <strong>{{ focusId ? '项目已不可见' : directory.projects.length ? '没有符合条件的项目' : '暂无可见项目' }}</strong>
      <span v-if="focusId">你的项目权限可能已变更。</span>
      <span v-else-if="directory.projects.length">试试其他搜索词或状态</span>
      <span v-else-if="board?.enabled && managedUnits.size">已有 WeTask 项目可直接接入，无需重新创建。</span>
      <span v-else-if="managedUnits.size">新建项目，明确目标、负责人和关键里程碑。</span>
      <span v-else>加入项目后即可在这里跟踪目标和里程碑。</span>
    </div>
    <section v-else-if="mode === '时间线'" class="team-box timeline">
      <p v-if="!timeline.length" class="team-muted">所选项目暂无计划时间或里程碑</p>
      <div v-for="(event,i) in timeline.slice(0, limit)" :key="i" class="event">
        <time :datetime="event.dueAt">{{ dateTime(event.dueAt) }}</time>
        <component :is="event.completed ? CheckCircle2 : Circle" :size="15" :class="{ done: event.completed }" />
        <div>
          <strong>{{ event.name }}{{ event.completed ? ' · 已完成' : '' }}</strong>
          <div class="event-project">
            <button class="team-link" @click="emit('drill', { projectId: event.project.id })">{{ event.project.name }}</button>
            <button class="team-icon" :aria-label="'量化目标 · ' + event.project.name" title="量化目标"
              @click="objectiveId = event.project.id"><Target :size="16" /></button>
            <button v-if="managedProjects.has(event.project.id)" class="team-icon" :aria-label="'项目连接 · ' + event.project.name"
              title="项目连接" @click="connectionId = event.project.id"><Link2 :size="16" /></button>
          </div>
        </div>
      </div>
      <button v-if="timeline.length > limit" class="team-link more" @click="limit += 24">更多时间节点</button>
    </section>
    <div v-else :class="{ board: mode === '看板' }">
      <section v-for="column in columns" :key="column.label" class="column">
        <h3 v-if="column.label">{{ column.label }} <small>{{ column.rows.length }}</small></h3>
        <article v-for="{project:p, group, accepted, progress, milestones} in column.rows.slice(0, limit)" :key="p.id" class="team-box">
          <div class="top">
            <div class="summary">
              <div class="heading">
                <button class="project-name" @click="emit('drill', { projectId: p.id })">{{ p.name }}</button>
                <small v-if="p.plan && ['P0','P1'].includes(p.plan.priority)" class="risk">{{ p.plan.priority }}</small>
                <small v-if="!column.label" class="status" :class="p.status">{{ statuses[p.status] }}</small>
                <button class="team-link objective-link" :aria-label="'量化目标 · ' + p.name" @click="objectiveId = p.id">
                  <Target :size="15" />量化目标
                </button>
              </div>
              <span>{{ names.unit(p.unitId) }} · {{ names.person(p.owner) }}负责 · {{ p.memberIds.length }} 人</span>
              <p v-if="p.goal">{{ p.goal }}</p>
            </div>
            <div v-if="groups" class="progress">
              <div>
                <b>执行进展 {{ progress == null ? '—' : progress + '%' }}</b>
                <small>计划 {{ p.plannedProgress }}%</small>
                <small v-if="group?.risk" class="risk">{{ group.risk }} 项风险</small>
              </div>
              <div class="meter" title="可见正式任务的平均进展。待验收与已验收按 100% 计算，竖线表示计划进度。">
                <span :style="{ width: (progress ?? 0) + '%' }" />
                <i :style="{ left: p.plannedProgress + '%' }" />
              </div>
              <small>已验收 {{ group?.accepted || 0 }} / {{ group?.formal || 0 }} · 验收率 {{ accepted == null ? '—' : accepted + '%' }}</small>
            </div>
            <small v-else>计划 {{ p.plannedProgress }}% · 任务统计待同步</small>
          </div>
          <footer>
            <details>
              <summary>项目详情 · {{ milestones.filter(m => m.completed).length }} / {{ milestones.length }} 里程碑</summary>
              <p>计划 {{ dateTime(p.startAt) }} 至 {{ dateTime(p.dueAt) }}</p>
              <template v-if="p.plan">
                <p>{{ p.plan.priority }}<template v-if="p.plan.projectType"> · {{ p.plan.projectType }}</template></p>
                <p v-if="p.plan.description">{{ p.plan.description }}</p>
                <p v-if="p.plan.unitIds.length">可见参与部门 · {{ p.plan.unitIds.map(names.unit).join('、') }}</p>
                <p v-if="p.plan.acceptance">项目验收 · {{ p.plan.acceptance }}</p>
                <p v-if="p.plan.riskNotes" class="risk">风险与应对 · {{ p.plan.riskNotes }}</p>
              </template>
              <p>成员 {{ p.memberIds.map(names.person).join('、') }}</p>
              <button v-if="board?.detachable?.includes(p.id)" class="team-link" :disabled="busy" @click="disconnect(p)">仅解除工作台关联</button>
              <div v-for="(m,i) in milestones" :key="i" class="milestone">
                <component :is="m.completed ? CheckCircle2 : Circle" :size="15" :class="{ done: m.completed }" />
                <span>{{ m.name }}{{ m.completed ? ' · 已完成' : '' }}</span>
                <small>{{ dateTime(m.dueAt) }}</small>
              </div>
            </details>
            <div class="actions">
              <button class="team-link" @click="emit('drill', { projectId: p.id })">查看任务</button>
              <span v-if="board?.sources[p.id] === 'REMOVED'" class="ux-caption">WeTask 已删除 · 历史记录</span>
              <template v-else-if="board?.sources[p.id] === 'DETACHED'">
                <span class="ux-caption">已解除关联 · 仅保留工作台历史</span>
                <button v-if="directory.tenant.role === 'ADMIN'" class="team-link" :disabled="busy" @click="bringIn(p)">重新接入原项目</button>
              </template>
              <template v-else-if="managedProjects.has(p.id) && board">
                <button v-if="!['ARCHIVED','COMPLETED'].includes(p.status)" class="team-link" @click="emit('create', { projectId:p.id, unitId:p.unitId })">安排任务</button>
                <button class="team-link connection-link" :title="'项目连接 · ' + p.name" @click="connectionId = p.id"><Link2 :size="15"/>项目连接</button>
                <button v-if="!board.enabled || board.sources[p.id] === 'MANAGED'" class="team-link" :disabled="busy" :title="'编辑项目 ' + p.name" @click="open(p)"><Pencil :size="14" />编辑</button>
                <button v-if="board.enabled && !board.sources[p.id]" class="team-link" :disabled="busy" @click="bringIn(p)">从 WeTask 接入</button>
                <button v-else-if="board.enabled" class="team-link" :disabled="busy" @click="remoteAction(p, 'REFRESH')">刷新 WeTask</button>
                <button v-if="board.sources[p.id] === 'MANAGED' && directory.tenant.role === 'ADMIN' && p.status === 'ARCHIVED'"
                  class="team-link" :disabled="busy" @click="remoteAction(p, 'DELETE')">删除 WeTask 项目</button>
              </template>
            </div>
          </footer>
        </article>
        <button v-if="column.rows.length > limit" class="team-link more" @click="limit += 24">更多项目</button>
      </section>
    </div>

    <ObjectivePanel v-if="objectiveId" :key="objectiveId" :directory="directory" :actor="account"
      :revision="revision ?? 0" :project-id="objectiveId" @close="objectiveId = ''" @changed="emit('changed')" />
    <ProjectConnections v-if="connected" :key="connected.id" :directory="directory" :actor="account" :project="connected"
      :revision="revision ?? 0" @close="connectionId = ''" @meeting="emit('meeting', $event)" @queued="emit('queued')"
      @task="connectionId = ''; emit('task', $event)" @tasks="emit('drill', { projectId: connectionId })" @changed="emit('changed')" />
    <DirectoryEditor v-if="edit" :title="importing ? '从 WeTask 接入' : edit.id ? '编辑项目' : '新建项目'"
      :submit-label="importing ? '接入项目' : edit.id ? '保存' : '创建项目'" :disabled="!board || busy || (importing && !selected)"
      :success-label="board?.enabled ? '已提交，等待 WeTask 确认' : ''"
      :review="review" :save="save" @close="edit = undefined; resetRead()" @saved="saved">
      <p v-if="board?.enabled" class="full ux-caption">名称、目标和状态以 WeTask 为准。负责人和成员决定工作台内的分工与可见范围。</p>
      <p v-else-if="connectAfterCreate" class="full ux-caption">先创建一个项目。保存后将打开「项目连接」，可绑定会议、群和 WeTask。</p>
      <template v-if="importing">
        <label class="full">我的 WeTask 项目
          <el-select-v2 v-model="selected" :options="options" aria-label="我的 WeTask 项目" filterable placeholder="搜索项目名称或编号" />
        </label>
        <div class="full" role="status">{{ lookupMessage }}
          <button type="button" class="team-link" @click="resetRead(); lookup()">重新读取</button>
        </div>
      </template>
      <label v-else class="full">项目名称<input v-model.trim="edit.name" class="team-input" maxlength="150" required autofocus /></label>
      <label>归属部门
        <select v-model="edit.unitId" class="team-input" :disabled="!!edit.id" @change="changeUnit">
          <option v-if="managedUnits.has('') || !edit.unitId" value="">{{ directory.tenant.name }}</option>
          <option v-for="unit in edit.id ? index.rows : units" :key="unit.id" :value="unit.id">{{ unit.path }}</option>
        </select>
      </label>
      <label>项目负责人
        <el-select-v2 v-model="edit.owner" :options="choices.owners" :disabled="!canAssign" aria-label="项目负责人" filterable
          placeholder="选择负责人" no-match-text="未找到成员" no-data-text="暂无可选成员" @change="changeOwner" />
      </label>
      <div v-if="canAssign" class="full">
        <label>项目成员
          <el-select-v2 v-model="edit.memberIds" :options="people" aria-label="项目成员" multiple filterable collapse-tags collapse-tags-tooltip :max-collapse-tags="4"
            placeholder="搜索姓名或账号，负责人自动加入" no-data-text="暂无其他成员，请先在组织中添加" no-match-text="未找到成员" />
        </label>
        <div v-if="suggestedLead || teamToAdd.length" class="suggestions">
          <button v-if="suggestedLead" type="button" class="team-link" @click="edit.owner = suggestedLead.username; changeOwner(edit.owner)">
            由部门负责人 {{ suggestedLead.displayName }} 负责
          </button>
          <button v-if="teamToAdd.length" type="button" class="team-link" @click="edit.memberIds.push(...teamToAdd)">
            选入本部门其余 {{ teamToAdd.length }} 人
          </button>
        </div>
      </div>
      <label v-if="!importing" class="full">项目目标<textarea v-model.trim="edit.goal" rows="2" class="team-input" maxlength="2000" placeholder="要解决什么问题，如何衡量结果？" /></label>
      <button v-if="compact" type="button" class="team-link full" @click="compact = false">设置计划、里程碑和验收说明（可选）</button>
      <template v-else>
      <details class="full project-plan">
        <summary>项目类型、参与部门与验收说明（可选）</summary>
        <div class="plan-fields">
          <label>项目类型<input v-model.trim="edit.plan.projectType" class="team-input" maxlength="60" placeholder="例如，客户交付" /></label>
          <label>优先级<select v-model="edit.plan.priority" class="team-input">
            <option value="P0">P0 · 紧急</option><option value="P1">P1 · 高</option>
            <option value="P2">P2 · 常规</option><option value="P3">P3 · 低</option>
          </select></label>
          <label v-if="canAssign && participation.length" class="full">参与部门
            <el-select-v2 v-model="edit.plan.unitIds" aria-label="参与部门" :options="participation" filterable multiple
              :multiple-limit="100" collapse-tags collapse-tags-tooltip :max-collapse-tags="4" placeholder="选择归属部门以外的协同部门" no-match-text="未找到部门" />
            <small>仅显示可管理的部门。登记协作范围不会授予成员权限。</small>
          </label>
          <label class="full">项目描述<textarea v-model.trim="edit.plan.description" class="team-input" rows="2" maxlength="4000" /></label>
          <label class="full">项目验收说明<textarea v-model.trim="edit.plan.acceptance" class="team-input" rows="2" maxlength="2000" placeholder="交付物、达标要求和核验方式" /></label>
          <label class="full">风险与应对<textarea v-model.trim="edit.plan.riskNotes" class="team-input" rows="2" maxlength="2000" /></label>
        </div>
      </details>
      <label v-if="!importing">项目状态<select v-model="edit.status" class="team-input">
        <option v-for="(label,key) in statuses" :key="key" :value="key">{{ label }}</option>
      </select></label>
      <label>计划进度（%）<input v-model.number="edit.plannedProgress" type="number" min="0" max="100" required class="team-input" /></label>
      <label>计划启动<input v-model="edit.startAt" type="datetime-local" class="team-input" /></label>
      <label>计划结束<input v-model="edit.dueAt" type="datetime-local" class="team-input" :min="edit.startAt" /></label>
      <div v-for="(m,i) in edit.milestones" :key="i" class="full milestone-row">
        <label>里程碑 {{ i+1 }}<input v-model.trim="m.name" class="team-input" maxlength="120" required /></label>
        <label>截止时间<input v-model="m.dueAt" class="team-input" type="datetime-local" :min="edit.startAt" :max="edit.dueAt" required /></label>
        <label class="check"><input v-model="m.completed" type="checkbox" />完成</label>
        <button type="button" class="team-link" :title="'移除里程碑 ' + (i+1)" @click="edit.milestones.splice(i, 1)"><X :size="16" /></button>
      </div>
      <div v-if="edit.milestones.length < 60" class="full">
        <button type="button" class="team-link" @click="edit.milestones.push({name:'', dueAt:edit.dueAt || '', completed:false})">
          <Plus :size="15" />添加里程碑
        </button>
      </div>
      </template>
    </DirectoryEditor>
  </section>
</template>

<style scoped>
.projects { min-width: 0; overflow-wrap: anywhere; }
header, .filters, .modes, .modes button, .top, .heading, .progress > div, footer, .actions, .milestone { display: flex; align-items: center; gap: 12px; }
header, .heading, .actions, footer { flex-wrap: wrap; }
header { margin-bottom: 18px; }
.modes { background: #e8edf4; border-radius: 8px; padding: 3px; gap: 2px; margin-right: auto; }
.modes button { color: #53677f; border: 0; border-radius: 6px; background: transparent; padding: 7px 12px; gap: 6px; font-size: 13px; }
.modes button[aria-pressed=true] { background: white; color: #215fc8; box-shadow: 0 1px 3px #193f6820; }
.filters input { width: min(34vw, 250px); }
.filters select { width: auto; }
.column { min-width: 0; display: grid; align-content: start; gap: 12px; }
.column h3 { font-size: 15px; margin: 0; }
.board { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 280px), 1fr)); gap: 18px; }
.board .top { display: grid; gap: 20px; }
.board .progress { width: 100%; }
article { padding: 20px; font-size: 13px; }
.top { justify-content: space-between; align-items: start; gap: 28px; }
.summary { min-width: 0; }
.project-name { font-size: 17px; font-weight: 600; background: none; color: var(--text-strong); border: 0; padding: 0; text-align: left; overflow-wrap: anywhere; }
.project-name:hover { color: #215fc8; }
.summary > span { display: block; color: var(--text-muted); margin-top: 5px; }
p { margin: 8px 0 0; white-space: pre-wrap; }
small { font-size: 12px; color: var(--text-muted); }
.status { padding: 2px 7px; border-radius: 6px; background: #f0f3f7; color: #53647b; }
.status.ACTIVE { background: #ebf2ff; color: #2458b4; }
.status.COMPLETED, .done { color: #087958; }
.status.PAUSED, .risk { color: #a85a16; }
.progress { width: clamp(220px, 28%, 310px); flex: none; }
.progress > div { justify-content: space-between; flex-wrap: wrap; gap: 5px 10px; font-variant-numeric: tabular-nums; }
.progress b { color: #184d9e; }
.meter { position: relative; height: 6px; background: #e8eef8; border-radius: 4px; margin: 12px 0 8px; }
.meter span { height: 100%; background: #3674d4; border-radius: inherit; }
.meter i { position: absolute; height: 12px; width: 2px; background: #536985; transform: translateX(-1px); }
footer { margin-top: 14px; padding-top: 14px; border-top: 1px solid #edf1f6; }
details[open] { width: 100%; }
summary { color: #52677f; cursor: pointer; }
.plan-fields { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(210px, 100%), 1fr)); gap: 12px; margin-top: 14px; }
.project-plan { font-size: 13px; }
.milestone { margin-top: 10px; }
.milestone svg { flex: none; }
.milestone small, .actions { margin-left: auto; }
.suggestions { display: flex; flex-wrap: wrap; gap: 10px; margin-top: 6px; }
.actions .team-link, .suggestions .team-link { font-size: var(--font-control); min-height: 36px; }
.timeline { padding: 16px 24px; }
.event { display: grid; align-items: center; grid-template-columns: 136px 16px minmax(0,1fr); gap: 16px; padding: 13px 0; }
.event + .event { border-top: 1px solid #edf1f6; }
time { color: var(--text-muted); font-size: 13px; }
.event-project { display: flex; align-items: center; gap: 8px; }
.event-project .team-icon { flex: none; }
.event-project .team-link, .objective-link { min-height: 36px; text-align: left; overflow-wrap: anywhere; }
.more { margin: 14px auto 0; display: block; }
.empty { padding: 64px 20px; text-align: center; display: grid; justify-items: center; gap: 10px; color: var(--text-muted); }
.empty strong { color: var(--text-strong); font-size: 16px; }
.milestone-row { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 1fr) auto 20px; gap: 10px; align-items: center; }
@media (max-width: 680px) {
  .filters { flex: 1 1 100%; order: 3; }
  .filters input { flex: 1; }
  .top { display: grid; gap: 14px; }
  .progress { width: 100%; }
  article { padding: 16px; }
  .event { grid-template-columns: 16px minmax(0, 1fr); gap: 8px; }
  .event time { grid-column: 1 / -1; }
  .milestone-row { grid-template-columns: minmax(0, 1fr) auto; }
  .milestone-row label:first-child, .milestone-row label:nth-child(2) { grid-column: 1 / -1; }
}
</style>
