<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import {
  Building2, ChevronDown, ChevronLeft, ChevronRight, Network, Pencil, Plus, UserPlus, Users,
} from 'lucide-vue-next'
import { api } from '../api/client'
import { write } from './api'
import type { Directory, Member, TaskScope, Unit } from './types'
import { namesOf, roleLabels } from './labels'
import { indexUnits, memberOptions, parseRoster, splitSkills } from './directory'
import StaffingPanel from './StaffingPanel.vue'
import TeamGovernance from './TeamGovernance.vue'
import OrgHistory from './OrgHistory.vue'
import DirectoryEditor from './DirectoryEditor.vue'
import AccountInvitations from './AccountInvitations.vue'

const props = defineProps<{ directory: Directory, account: string, admin?: boolean, startAdding?: boolean }>()
const emit = defineEmits<{ changed: [], drill: [scope: TaskScope], accounts: [] }>()
const tenant = computed(() => props.directory.tenant)
const canManage = computed(() => tenant.value.role === 'ADMIN')
const index = computed(() => indexUnits(props.directory.units, props.directory.members))
const names = computed(() => namesOf(props.directory))
const selected = ref('')
const inviting = ref(false)
const activeUnit = computed(() => props.directory.units.find(u => u.id === selected.value))
const collapsed = ref(new Set<string>())
const treeSearch = ref('')
const tree = computed(() => {
  const keyword = treeSearch.value.trim().toLowerCase()
  return index.value.rows.filter(row => keyword
    ? row.path.toLowerCase().includes(keyword)
    : !row.ancestors.some(id => collapsed.value.has(id)))
})
function toggle(id: string) {
  if (collapsed.value.has(id)) collapsed.value.delete(id)
  else collapsed.value.add(id)
}

const search = ref('')
const role = ref('')
const page = ref(1)
const pageSize = 30
const matches = computed(() => {
  const keyword = search.value.trim().toLowerCase()
  const roster = index.value.roster.get(selected.value)
  return props.directory.members.filter(m => {
    if (!roster?.has(m.username) || (role.value && role.value !== m.role)) return false
    return !keyword || [m.displayName, m.username, m.position, ...m.skills].some(v => v.toLowerCase().includes(keyword))
  })
})
const maxPage = computed(() => Math.max(1, Math.ceil(matches.value.length / pageSize)))
const shown = computed(() => matches.value.slice((page.value - 1) * pageSize, page.value * pageSize))
watch([selected, role, search], () => { page.value = 1 })
watch(maxPage, last => { page.value = Math.min(last, page.value) })

type Editor = 'unit' | 'add' | 'edit' | 'batch' | 'profile'
const mode = ref<Editor>()
const employee = ref<Member>()
const skills = ref('')
const sheet = ref('')
const draftUnit = ref<Unit>()
const accounts = ref<{ label: string, value: string }[]>()
const titles = { unit: '新增部门或团队', edit: '编辑成员', add: '添加成员', batch: '批量添加成员', profile: '编辑个人资料' }
const title = computed(() => mode.value === 'unit' && draftUnit.value?.id ? '编辑部门或团队' : titles[mode.value!])
const preview = computed(() => parseRoster(sheet.value, index.value, employee.value?.unitId || ''))
let reviewedBatch = ''
const allowedParents = computed(() => index.value.rows.filter(row =>
  row.id !== draftUnit.value?.id && !row.ancestors.includes(draftUnit.value?.id || '')))
const managers = computed(() => memberOptions(props.directory.members.filter(m => m.username !== employee.value?.username && m.enabled)))
const moreUnits = computed(() => index.value.rows.filter(row => row.id !== employee.value?.unitId)
  .map(row => ({ label: row.path, value: row.id })))

function openUnit(unit?: Unit) {
  draftUnit.value = unit ? { ...unit } : {
    id: '', version: 0, parentId: selected.value, kind: 'DEPARTMENT', name: '',
  }
  mode.value = 'unit'
}
async function openMember(member?: Member, batch = false) {
  mode.value = member ? (canManage.value ? 'edit' : 'profile') : (batch ? 'batch' : 'add')
  employee.value = member
    ? { ...member, skills: [...member.skills], teamIds: [...member.teamIds] }
    : {
      username: '', version: 0, displayName: '', role: 'MEMBER', unitId: selected.value, manager: '',
      skills: [], position: '', enabled: true, teamIds: [],
    }
  sheet.value = ''
  skills.value = member?.skills.join('、') || ''
  accounts.value = undefined
  if (mode.value === 'add' && props.admin) {
    const org = tenant.value.id
    try {
      const users = await api.accounts()
      if (org !== tenant.value.id || mode.value !== 'add') return
      const existing = index.value.roster.get('')
      accounts.value = users.filter(u => u.enabled && !existing?.has(u.username))
        .map(u => ({ value: u.username, label: u.username }))
    } catch {
      // Account lookup is optional. The server still validates the exact username on submit.
    }
  }
}
onMounted(() => {
  if (props.startAdding && canManage.value) void openMember()
})
function close() {
  mode.value = undefined
  employee.value = undefined
  draftUnit.value = undefined
  sheet.value = reviewedBatch = ''
  accounts.value = undefined
}
watch(() => props.directory, directory => {
  if (!canManage.value) inviting.value = false
  if (mode.value && mode.value !== 'profile' && !canManage.value) close()
  if (selected.value && !directory.units.some(unit => unit.id === selected.value)) selected.value = ''
})
watch(() => tenant.value.id, () => {
  inviting.value = false
  close()
  selected.value = search.value = treeSearch.value = role.value = ''
  collapsed.value.clear()
})
function review() {
  if (mode.value === 'unit') {
    const u = draftUnit.value!
    return '将“' + u.name + '”设为“' + (index.value.labels.get(u.parentId) || tenant.value.name) + '”下的'
      + (u.kind === 'TEAM' ? '团队' : '部门') + '。上级负责人可管理其下属范围。'
  }
  if (mode.value === 'batch') {
    reviewedBatch = JSON.stringify(preview.value.inputs)
    return '向“' + tenant.value.name + '”添加 ' + preview.value.inputs.length + ' 名成员，按预览中的部门生效。'
  }
  if (mode.value === 'profile') return ''
  const m = employee.value!
  if (!m.enabled) return '停用“' + m.username + '”后，该账号将无法访问此组织。'
  const access = { ADMIN: '可调整组织和成员权限，并管理全组织工作', LEADER: '可查看和管理全组织工作',
    MANAGER: '可管理主部门及其全部下级工作', MEMBER: '可访问获授权的项目及任务' }
  return m.username + ' 将加入“' + (index.value.labels.get(m.unitId) || tenant.value.name) + '”，角色为' + roleLabels[m.role] + '。' + access[m.role] + '。'
}
async function save() {
  const org = tenant.value.id
  if (mode.value === 'unit') {
    const { id, version, ...unit } = draftUnit.value!
    const result = await write<Unit>(org, '/units', { ...(id ? { id, version } : {}), ...unit, confirmed: true })
    selected.value = result.id
    collapsed.value.clear()
    treeSearch.value = ''
  } else if (mode.value === 'batch') {
    // Polling may have changed a path or membership while the administrator reviewed it.
    if (preview.value.errors.length || JSON.stringify(preview.value.inputs) !== reviewedBatch) {
      throw new Error('组织成员或部门已变更，请重新核对导入名单。')
    }
    await write(org, '/members/batch', { members: preview.value.inputs, confirmed: true })
  } else {
    const { version, username, displayName, role, unitId, enabled, teamIds, position, manager } = employee.value!
    const profile = { displayName, skills: splitSkills(skills.value), confirmed: true }
    if (mode.value === 'profile') {
      await write(org, '/profile', { ...profile, version })
    } else {
      await write(org, '/members', {
        ...profile, username, role, unitId, enabled, teamIds: teamIds.filter(id => id !== unitId), position, manager,
        ...(mode.value === 'edit' ? { version } : {}),
      })
    }
  }
}
</script>

<template>
  <StaffingPanel :directory="directory" :account="account" @changed="emit('changed')" />
  <TeamGovernance v-if="canManage" :key="tenant.id" :tenant="tenant.id" />
  <div class="org">
    <aside class="team-box tree">
      <header>
        <strong>组织架构</strong>
        <button v-if="canManage" class="team-link" title="在当前范围下新增部门或团队" @click="openUnit()">
          <Plus :size="15" />新增部门
        </button>
      </header>
      <input v-if="directory.units.length > 10" v-model="treeSearch" type="search" class="team-input" placeholder="查找部门或团队" aria-label="查找部门或团队" />
      <div class="tree-body">
        <button class="tree-node" :aria-pressed="!selected" @click="selected = ''">
          <Building2 :size="16" /><span>{{ tenant.name }}</span><small>{{ directory.members.length }}</small>
        </button>
        <div v-for="row in tree" :key="row.id" class="tree-row" :style="{ paddingLeft: Math.min(5, row.ancestors.length) * 12 + 'px' }">
          <button v-if="row.branch && !treeSearch" class="icon" :aria-expanded="!collapsed.has(row.id)"
            :title="(collapsed.has(row.id) ? '展开' : '收起') + row.name" @click="toggle(row.id)">
            <component :is="collapsed.has(row.id) ? ChevronRight : ChevronDown" :size="15" />
          </button>
          <button :title="row.path" class="tree-node" :aria-pressed="selected === row.id" @click="selected = row.id">
            <component :is="row.kind === 'TEAM' ? Users : Network" :size="15" />
            <span>{{ row.name }}</span><small>{{ index.roster.get(row.id)?.size || 0 }}</small>
          </button>
        </div>
        <p v-if="!tree.length && canManage && !treeSearch" class="team-muted">先建部门，再添加团队和负责人。也可以直接在组织下添加成员。</p>
        <p v-if="treeSearch && !tree.length" class="team-muted">未找到相应部门或团队</p>
      </div>
    </aside>

    <section class="team-box people">
      <header>
        <strong>{{ index.labels.get(selected) || '全部成员' }} <small>{{ matches.length }}</small></strong>
        <button v-if="canManage && activeUnit" class="icon" title="编辑部门或团队" @click="openUnit(activeUnit)"><Pencil :size="15" /></button>
        <button v-if="activeUnit" class="team-link" @click="emit('drill', { unitId: selected })">查看任务</button>
        <div v-if="canManage" class="actions">
          <OrgHistory :directory="directory" />
          <button v-if="admin" class="team-link" @click="inviting = true">邀请账号</button>
          <button class="team-btn" @click="openMember(undefined, true)">批量添加</button>
          <button class="team-btn primary" @click="openMember()"><UserPlus :size="15" />添加成员</button>
        </div>
      </header>
      <div class="filters">
        <input v-model="search" type="search" class="team-input" placeholder="查找姓名、账号、岗位或技能" aria-label="查找成员" />
        <select v-model="role" class="team-input" aria-label="筛选角色">
          <option value="">全部角色</option>
          <option v-for="(label,key) in roleLabels" :key="key" :value="key">{{ label }}</option>
        </select>
      </div>
      <p v-if="!matches.length" class="team-muted empty">{{ search || role ? '没有符合条件的成员' : '此范围内暂无可见成员' }}</p>
      <article v-for="member in shown" :key="member.username" :class="{ inactive: !member.enabled }">
        <div class="identity">
          <span class="avatar" aria-hidden="true">{{ Array.from(member.displayName || member.username)[0] }}</span>
          <div>
            <b>{{ member.displayName || member.username }}</b>
            <small v-if="member.displayName !== member.username">{{ member.username }}</small>
            <small v-if="!member.enabled" class="warning">{{ member.accountEnabled === false ? '系统账号已停用' : '已停用' }}</small>
          </div>
        </div>
        <div>
          <span>{{ roleLabels[member.role] }}</span>
          <small>{{ names.unit(member.unitId) }}{{ member.position ? ' · ' + member.position : '' }}</small>
          <small v-if="member.teamIds.length">兼任 {{ member.teamIds.map(names.unit).join('、') }}</small>
        </div>
        <div class="details">
          <span v-if="member.manager">汇报给 {{ names.person(member.manager) }}</span>
          <small v-if="member.skills.length">{{ member.skills.join('、') }}</small>
        </div>
        <div class="actions">
          <button class="team-link" :aria-label="member.username + ' 的任务'" @click="emit('drill', { owner: member.username })">任务</button>
          <button v-if="canManage || member.username === account" class="icon" :disabled="member.accountEnabled === false" :title="'编辑 ' + member.username" @click="openMember(member)">
            <Pencil :size="15" />
          </button>
        </div>
      </article>
      <footer v-if="maxPage > 1">
        <button class="team-btn" :disabled="page === 1" title="上一页" @click="page--"><ChevronLeft :size="16" /></button>
        <span>{{ page }} / {{ maxPage }}</span>
        <button class="team-btn" :disabled="page === maxPage" title="下一页" @click="page++"><ChevronRight :size="16" /></button>
      </footer>
    </section>

    <AccountInvitations v-if="admin && canManage && inviting" @close="inviting = false" @accounts="emit('accounts')" />
    <DirectoryEditor v-if="mode" :title="title" :review="review" :save="save"
      :submit-label="mode === 'batch' ? '添加 ' + preview.inputs.length + ' 人' : mode === 'add' ? '添加' : '保存'"
      :disabled="mode === 'batch' ? !preview.inputs.length || !!preview.errors.length : mode === 'add' && !employee?.username"
      @close="close" @saved="close(); emit('changed')">
      <template v-if="draftUnit">
        <label class="full">名称<input v-model.trim="draftUnit.name" class="team-input" required maxlength="100" autofocus /></label>
        <label>类型<select v-model="draftUnit.kind" class="team-input"><option value="DEPARTMENT">部门</option><option value="TEAM">团队</option></select></label>
        <label>上级<select v-model="draftUnit.parentId" class="team-input">
          <option value="">{{ tenant.name }}</option><option v-for="unit in allowedParents" :key="unit.id" :value="unit.id">{{ unit.path }}</option>
        </select></label>
      </template>
      <template v-else-if="employee && mode === 'batch'">
        <label class="full">默认部门
          <select v-model="employee.unitId" class="team-input">
            <option value="">{{ tenant.name }}</option><option v-for="unit in index.rows" :key="unit.id" :value="unit.id">{{ unit.path }}</option>
          </select>
        </label>
        <label class="full">粘贴已开通的账号，每行一人
          <textarea v-model="sheet" class="team-input" rows="5" maxlength="100000" placeholder="也可从表格复制六列：账号、姓名、岗位、部门、技能、上级账号" />
          <small>限 100 人。仅账号必填，列间用制表符分隔，部门可填完整路径，技能用顿号分隔。全部按成员角色加入。</small>
        </label>
        <div v-if="preview.errors.length" role="alert" class="full warning">
          <div v-for="err in preview.errors" :key="err">{{ err }}</div>
          <small>请修正全部错误后再提交。</small>
        </div>
        <div v-if="preview.inputs.length" class="full">
          <b>核对成员 · {{ preview.inputs.length }}</b>
          <div v-for="row in preview.inputs" :key="row.username" class="preview">
            <span>{{ row.displayName }} <small>{{ row.username }}</small></span>
            <span>{{ index.labels.get(row.unitId) || tenant.name }} {{ row.position }}{{ row.manager ? ' · 汇报给 ' + row.manager : '' }}</span>
          </div>
        </div>
      </template>
      <template v-else-if="employee">
        <label>系统账号
          <el-select-v2 v-if="mode === 'add' && accounts?.length" v-model="employee.username" :options="accounts" filterable
            placeholder="查找已开通的账号" aria-label="系统账号" no-match-text="未找到账号" />
          <input v-else v-model.trim="employee.username" class="team-input" required :disabled="mode !== 'add'" maxlength="64" placeholder="已开通的账号" />
          <small v-if="mode === 'add' && accounts?.length === 0">暂无可选账号，请先邀请对方完成注册。</small>
        </label>
        <label>姓名<input v-model.trim="employee.displayName" class="team-input" maxlength="80" placeholder="默认显示账号" :required="mode === 'profile'" /></label>
        <template v-if="mode !== 'profile'">
          <label>主部门<select v-model="employee.unitId" class="team-input" :required="employee.role === 'MANAGER'">
            <option value="">{{ tenant.name }}</option><option v-for="unit in index.rows" :key="unit.id" :value="unit.id">{{ unit.path }}</option>
          </select></label>
          <label>角色<select v-model="employee.role" class="team-input" :disabled="employee.username === account">
            <option v-for="(label,key) in roleLabels" :key="key" :value="key">{{ label }}</option>
          </select></label>
          <label>岗位<input v-model.trim="employee.position" class="team-input" maxlength="100" /></label>
          <label>汇报给
            <el-select-v2 v-model="employee.manager" :options="managers" filterable clearable aria-label="汇报给" placeholder="未设置"
              no-data-text="暂无可选成员" no-match-text="未找到成员" @clear="employee.manager = ''" />
          </label>
          <label v-if="moreUnits.length" class="full">兼任部门与团队
            <el-select-v2 v-model="employee.teamIds" :options="moreUnits" multiple filterable :multiple-limit="30" aria-label="兼任部门与团队"
              no-match-text="未找到部门或团队" placeholder="可搜索多个部门或团队" />
          </label>
        </template>
        <label class="full">技能<input v-model="skills" class="team-input" maxlength="1240" placeholder="用顿号或逗号分隔，供任务分派参考" /></label>
        <label v-if="mode === 'edit' && employee.username !== account" class="full check">
          <input v-model="employee.enabled" type="checkbox" :disabled="employee.accountEnabled === false" />
          {{ employee.accountEnabled === false ? '系统账号已停用' : '允许访问此组织' }}
        </label>
      </template>
    </DirectoryEditor>
  </div>
</template>

<style scoped>
.org { display: grid; grid-template-columns: minmax(200px, 23%) minmax(0, 1fr); align-items: start; gap: 18px; overflow-wrap: anywhere; }
.org header, .actions, .filters, .identity, footer, .tree-row { display: flex; align-items: center; gap: 10px; }
.org header, .actions { flex-wrap: wrap; }
.org header { padding: 18px 20px; }
.org strong { color: var(--text-strong); font-size: 16px; }
.org small { color: var(--text-muted); font-size: 12px; }
.tree header { padding: 16px 14px; justify-content: space-between; }
.tree .team-input { margin: 0 10px 10px; width: calc(100% - 20px); }
.tree-body { padding: 0 8px 12px; max-height: 67dvh; overflow: auto; }
.tree-row { gap: 0; margin-top: 3px; }
.tree-row .tree-node:only-child { margin-left: 24px; }
.tree-node, .icon { display: flex; align-items: center; padding: 9px; border: 0; border-radius: 7px; background: transparent; color: #516579; cursor: pointer; }
.tree-node { width: 100%; min-width: 0; gap: 9px; text-align: left; }
.tree-node :deep(svg) { flex: none; }
.tree-node span { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.tree-node small { margin-left: auto; }
.tree-node:hover, .icon:hover { background: var(--surface-subtle); color: #215fc8; }
.tree-node[aria-pressed="true"] { background: #edf4ff; color: #215fc8; font-weight: 600; }
.icon { padding: 6px; }
.tree-body p { margin: 16px 10px; line-height: 1.7; }
.filters { padding: 0 20px 14px; }
.filters input { flex: 1; min-width: 0; }
.filters select { width: auto; max-width: 42%; }
article { display: grid; grid-template-columns: minmax(140px, 1.3fr) minmax(110px, 1fr) minmax(100px, 1fr) auto; gap: 16px; align-items: center; border-top: 1px solid #edf1f6; padding: 14px 20px; font-size: 13px; }
article b { font-size: 14px; color: var(--text-strong); }
article small { display: block; margin-top: 3px; }
article.inactive { color: var(--text-muted); }
.avatar { flex: none; width: 34px; height: 34px; display: grid; place-items: center; border-radius: 50%; color: #27569d; background: #edf4ff; font-weight: 600; }
.actions { margin-left: auto; }
.preview { display: flex; justify-content: space-between; gap: 10px; padding: 9px 0; border-bottom: 1px solid var(--line); }
.empty { margin: 20px; }
.warning, article .warning { color: #ae352b; }
footer { justify-content: flex-end; padding: 14px 20px; border-top: 1px solid #edf1f6; }
@media (max-width: 960px) {
  .org { grid-template-columns: minmax(0,1fr); }
  .tree-body { max-height: 28dvh; }
}
@media (max-width: 650px) {
  .org header { padding: 14px; }
  .filters { padding: 0 14px 12px; }
  article { grid-template-columns: minmax(0, 1fr) auto; gap: 8px; padding: 14px; }
  article .actions { grid-column: 2; grid-row: 1; }
  article .details { grid-column: 1 / -1; }
  article .details:empty { display: none; }
}
</style>
