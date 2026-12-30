<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { ArrowLeft, Building2, Check, ChevronDown, LogOut, Plus, UserRound, UsersRound } from 'lucide-vue-next'
import { ElMessageBox } from 'element-plus'
import AccountSettings from '../components/AccountSettings.vue'
import { clearWrites, get, write } from './api'
import { landingTenant } from './teamShortcuts'
import { roleLabels } from './labels'
import type { Tenant } from './types'
import { useDailyResults } from '../stores/dailyResults'
import TeamSpace from './TeamSpace.vue'
import './team.css'

const props = defineProps<{ account: string; admin?: boolean }>()
defineEmits<{ logout: [] }>()
const draftResults=useDailyResults()
const link = new URLSearchParams(location.hash.split('?')[1])
const space = ref<InstanceType<typeof TeamSpace>>()
const activeId = ref(link.get('tenant') || '')
const tenants = ref<Tenant[]>([])
const current = computed(() => tenants.value.find(t => t.id === activeId.value))
const loading = ref(true)
const issue = ref('')
const accounts = ref(false)
const creating = ref(false)
const name = ref('')
const saving = ref(false)
const failure = ref('')
let mounted = true
let version = 0
let checking = false
let timer: ReturnType<typeof setTimeout>

defineExpose({
  openDesktop() {
    if (!space.value?.ready) return false
    void space.value.openDesktop()
    return true
  },
})

function selectOrganizationAction(command: string | { action: 'organization' }) {
  if (typeof command !== 'string') space.value?.openOrganization()
  else if (command) select(command)
  else creating.value = true
}

async function load() {
  const attempt = ++version
  loading.value = true
  issue.value = ''
  try {
    const visible = await get<Tenant[]>('', '/tenants')
    if (!mounted || version !== attempt) return
    tenants.value = visible
    // A task link can open a different team without changing the user's normal landing page.
    const key = 'teamops:last-team:' + props.account
    let previous = ''
    try { previous = sessionStorage.getItem(key) || '' } catch { /* Storage is optional. */ }
    const id = landingTenant(visible, activeId.value, previous)
    if (!id && activeId.value) issue.value = '无法访问这个组织。请确认登录账号或联系组织管理员。'
    else if (id) {
      activeId.value = id
      if (![...link.keys()].some(name => name !== 'tenant')) {
        try { sessionStorage.setItem(key, id) } catch { /* Storage is optional. */ }
      }
    }
  } catch (e) {
    issue.value = (e as Error).message
  } finally {
    loading.value = false
  }
}

function select(id: string) {
  location.hash = '/team?tenant=' + encodeURIComponent(id)
}
async function create() {
  const tenantName = name.value.trim()
  if (!tenantName || saving.value) return
  saving.value = true
  failure.value = ''
  try {
    const ok = await ElMessageBox.confirm(
      '创建组织「' + tenantName + '」后，你将成为它的组织管理员。现有个人项目和资料仍保留在个人工作台。', '确认创建组织',
      { confirmButtonText: '确认创建', cancelButtonText: '取消' },
    ).catch(() => false)
    if (!ok || !mounted) return
    const tenant = await write<Tenant>('', '/tenants', { name: tenantName, confirmed: true })
    if (mounted) select(tenant.id)
  } catch (e) {
    failure.value = (e as Error).message
  } finally {
    saving.value = false
  }
}
// Pick up invitations without tearing down the active workspace or changing a deep link's scope.
async function membership() {
  if (document.hidden || loading.value || checking || !mounted) return
  const attempt = version
  checking = true
  try {
    const visible = await get<Tenant[]>('', '/tenants')
    if (!mounted || version !== attempt) return
    const previous = current.value
    tenants.value = visible
    if (previous && !current.value) {
      clearWrites()
      issue.value = '当前组织的访问权限已变更。请切换到其他组织或联系管理员。'
    } else if (!activeId.value && visible.length) {
      activeId.value = visible[0].id
      issue.value = ''
    } else if (current.value && !previous) issue.value = ''
  } catch {
    // The active space independently revalidates authorization on every read.
  } finally { checking = false }
}
function schedule() {
  timer = setTimeout(() => { void membership(); schedule() }, 25000 + Math.random()*10000)
}
onMounted(() => {
  void load()
  schedule()
  document.addEventListener('visibilitychange',membership)
  window.addEventListener('focus',membership)
})
onBeforeUnmount(() => {
  mounted = false
  clearTimeout(timer)
  document.removeEventListener('visibilitychange',membership)
  window.removeEventListener('focus',membership)
  clearWrites()
})
</script>

<template>
  <div class="team-workbench">
    <header class="mast">
      <div class="identity">
        <a href="#/" class="personal" title="返回个人工作台"><ArrowLeft :size="16"/>个人工作台<sup v-if="draftResults.count" aria-hidden="true" title="有起草结果待查看">●</sup></a>
      </div>
      <div id="team-navigation"/>
      <div class="tools">
        <el-dropdown v-if="tenants.length" trigger="click" @command="selectOrganizationAction">
          <button class="tenant-picker" type="button" aria-label="切换组织" title="切换组织或查看成员">
            <Building2 :size="16"/><span>{{ current?.name ?? '切换组织' }}</span><ChevronDown :size="14"/>
          </button>
          <template #dropdown>
            <el-dropdown-menu>
              <el-dropdown-item v-for="tenant in tenants" :key="tenant.id" :command="tenant.id" :disabled="tenant.id === activeId">
                <Check v-if="tenant.id === activeId" :size="14"/><span class="org-name">{{ tenant.name }} · {{ roleLabels[tenant.role] }}</span>
              </el-dropdown-item>
              <el-dropdown-item v-if="current && !issue" divided :disabled="!space?.ready" :command="{ action: 'organization' }">
                <UsersRound :size="15"/>组织与成员
              </el-dropdown-item>
              <el-dropdown-item v-if="admin" command=""><Plus :size="15"/>新建组织</el-dropdown-item>
            </el-dropdown-menu>
          </template>
        </el-dropdown>
        <button class="account" type="button" :title="account + ' · 账号与隐私'" aria-label="账号与隐私" @click="accounts = true">
          <UserRound :size="16"/><span>{{ account }}</span>
        </button>
        <button class="team-icon" title="退出登录" aria-label="退出登录" @click="$emit('logout')"><LogOut :size="16"/></button>
      </div>
    </header>
    <main v-if="loading" class="team-empty" role="status">正在读取组织信息…</main>
    <TeamSpace ref="space" v-else-if="current && !issue" :key="current.id" :tenant="current" :account="account" :admin="!!admin"
      :entry="link.get('entry') || ''" :initial-decision="link.get('decision') || ''" :decision-task="link.get('decisionTask') || ''" :capture-task="link.get('capture') || ''"
      :initial-project="link.get('project') || ''" :initial-objective="link.get('objectiveProject') || ''" :initial-task="link.get('task') || ''" :initial-meeting="link.get('meeting') || ''"
      @accounts="accounts = true" @reload="load"/>
    <main v-else class="welcome team-box ux-surface">
      <Building2 :size="30" color="#215fc8"/>
      <template v-if="issue">
        <h1>无法打开团队工作台</h1>
        <p role="alert">{{ issue }}</p>
        <button class="team-btn" @click="load">重新加载</button>
      </template>
      <template v-else-if="admin">
        <h1>创建第一个组织</h1>
        <p>先起一个团队名称，再添加同事或粘贴成员名单。部门和项目可以稍后再建。</p>
        <p class="ux-caption">你的个人项目和资料继续保留在个人工作台。</p>
        <button class="team-btn primary" @click="creating = true"><Plus :size="16"/>新建组织</button>
      </template>
      <template v-else>
        <h1>尚未加入组织</h1>
        <p>请让组织管理员按你的企业工号或账号 <strong>{{ account }}</strong> 添加成员。加入团队后，分给你的工作会出现在个人工作台的「团队待办」里。</p>
        <button class="team-btn" @click="load">刷新成员资格</button>
      </template>
    </main>
    <el-dialog v-model="creating" title="新建组织" width="min(440px, 94vw)" :close-on-click-modal="false"
      :show-close="!saving" :close-on-press-escape="!saving" @closed="name = ''; failure = ''">
      <form @submit.prevent="create">
        <label>组织名称
          <input v-model="name" class="team-input" autofocus required maxlength="100" :disabled="saving" placeholder="输入企业或组织的名称">
        </label>
        <p v-if="failure" class="team-alert" role="alert">{{ failure }}</p>
        <footer><button type="button" class="team-btn" :disabled="saving" @click="creating = false">取消</button>
          <button class="team-btn primary" :disabled="!name.trim() || saving">创建组织</button></footer>
      </form>
    </el-dialog>
    <AccountSettings v-if="accounts" :username="account" :admin="admin" @close="accounts = false"/>
  </div>
</template>

<style scoped>
.team-workbench { min-height: 100dvh; background: #f5f7fa; }
.mast { display:grid; grid-template-columns:auto minmax(0,1fr) auto; align-items:center; gap:0 clamp(10px,1.6vw,24px); padding:0 clamp(16px,3vw,40px); min-height:56px; background:#fff; border-bottom:1px solid #e2e8ef; }
.identity, .tools, .personal, .tenant-picker, .account { display:flex; align-items:center; }
.identity, .tools { min-height:50px }
#team-navigation { min-width:0; container: team-navigation / inline-size; }
.personal, .tenant-picker, .account { gap: 7px; border: 0; background: none; color: #56677e; font-size: var(--font-body, 14px); min-height: 36px; }
.personal { text-decoration: none; padding-right: 18px; border-right: 1px solid var(--line); white-space: nowrap; }
.tools { gap: 5px; }
.tenant-picker, .account { padding: 8px; border-radius: 7px; }
.tenant-picker > span, .account > span { max-width: min(220px,20vw); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.personal:hover, .account:hover, .tenant-picker:hover { color: #215fc8; }
.org-name { max-width: min(320px, 75vw); white-space: normal; overflow-wrap: anywhere; }
.welcome { margin: clamp(36px, 14vh, 144px) auto; width: min(calc(100% - 36px), 480px); padding: clamp(24px, 5vw, 44px); }
.welcome h1 { margin: 16px 0 0; font-size: 24px; color: var(--text-strong); }
.welcome p { line-height: 1.8; color: #607188; margin: 10px 0 24px; overflow-wrap: anywhere; }
.team-input { margin-top: 7px; }
footer { display: flex; justify-content: flex-end; gap: 10px; margin-top: 22px; }
@media (max-width: 1220px) {
  .account span { display:none; }
}
@media (max-width: 900px) {
  .mast { grid-template-columns: 1fr auto; min-height:50px; }
  #team-navigation { grid-area: 2 / 1 / 3 / -1; }
  #team-navigation:not(:empty) { border-top:1px solid var(--line); }
  .tools { grid-area: 1 / 2 }
}
@media (max-width: 750px) {
  .personal { padding: 0; border: 0; }
  .mast { gap: 0 4px; padding: 0 10px 0 14px; }
  .tools { gap: 0; }
  .tenant-picker > span { max-width: calc(100vw - 264px); }
}
</style>
