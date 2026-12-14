<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { ArrowLeft, Building2, Check, ChevronDown, LogOut, Plus, UserRound, UsersRound } from 'lucide-vue-next'
import { ElMessageBox } from 'element-plus'
import AccountSettings from '../components/AccountSettings.vue'
import { clearWrites, get, write } from './api'
import { roleLabels } from './labels'
import type { Tenant } from './types'
import TeamSpace from './TeamSpace.vue'
import './team.css'

defineProps<{ account: string; admin?: boolean }>()
defineEmits<{ logout: [] }>()
const link = new URLSearchParams(location.hash.split('?')[1])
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

async function load() {
  loading.value = true
  issue.value = ''
  try {
    tenants.value = await get<Tenant[]>('', '/tenants')
    if (!current.value) {
      if (activeId.value) issue.value = '无法访问这个组织。请确认登录账号或联系组织管理员。'
      else activeId.value = tenants.value[0]?.id ?? ''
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
onMounted(load)
onBeforeUnmount(() => { mounted = false; clearWrites() })
</script>

<template>
  <div class="team-workbench">
    <header class="mast">
      <div class="identity">
        <a href="#/" class="personal" title="返回个人工作台"><ArrowLeft :size="16"/>个人工作台</a>
        <div class="team-brand"><span><UsersRound :size="17"/></span>团队工作台</div>
      </div>
      <div class="tools">
        <el-dropdown v-if="tenants.length" trigger="click" @command="(command: string) => command ? select(command) : creating = true">
          <button class="tenant-picker" type="button" aria-label="切换组织">
            <Building2 :size="16"/><span>{{ current?.name ?? '切换组织' }}</span><ChevronDown :size="14"/>
          </button>
          <template #dropdown>
            <el-dropdown-menu>
              <el-dropdown-item v-for="tenant in tenants" :key="tenant.id" :command="tenant.id" :disabled="tenant.id === activeId">
                <Check v-if="tenant.id === activeId" :size="14"/><span class="org-name">{{ tenant.name }} · {{ roleLabels[tenant.role] }}</span>
              </el-dropdown-item>
              <el-dropdown-item v-if="admin" divided command=""><Plus :size="15"/>新建组织</el-dropdown-item>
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
    <TeamSpace v-else-if="current && !issue" :key="current.id" :tenant="current" :account="account" :admin="!!admin"
      :initial-decision="link.get('decision') || ''" :decision-task="link.get('decisionTask') || ''" :capture-task="link.get('capture') || ''"
      :initial-objective="link.get('objectiveProject') || ''" :initial-task="link.get('task') || ''" :initial-meeting="link.get('meeting') || ''"
      @accounts="accounts = true" @reload="load"/>
    <main v-else class="welcome team-box">
      <Building2 :size="30" color="#215fc8"/>
      <template v-if="issue">
        <h1>无法打开团队工作台</h1>
        <p role="alert">{{ issue }}</p>
        <button class="team-btn" @click="load">重新加载</button>
      </template>
      <template v-else-if="admin">
        <h1>创建第一个组织</h1>
        <p>按部门和团队分配工作，跟进会议决议与任务验收。个人项目与资料仅保留在个人工作台。</p>
        <button class="team-btn primary" @click="creating = true"><Plus :size="16"/>新建组织</button>
      </template>
      <template v-else>
        <h1>尚未加入组织</h1>
        <p>请联系组织管理员，将账号 <strong>{{ account }}</strong> 加入团队。加入后即可查看分派给你的任务、提交进展与交付物。</p>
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
.mast, .identity, .tools, .team-brand, .personal, .tenant-picker, .account { display: flex; align-items: center; }
.mast { justify-content: space-between; gap: 12px; padding: 0 clamp(16px, 3vw, 40px); height: 60px; background: #fff; border-bottom: 1px solid #e2e8ef; }
.identity { gap: 18px; }
.team-brand { gap: 9px; font-size: 16px; color: #172941; font-weight: 680; white-space: nowrap; }
.team-brand > span { display: grid; place-items: center; width: 30px; height: 30px; border-radius: 9px; background: #215fc8; color: #fff; }
.personal, .tenant-picker, .account { gap: 7px; border: 0; background: none; color: #56677e; font-size: 13px; }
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
@media (max-width: 750px) {
  .team-brand, .account span { display: none; }
  .personal { padding: 0; border: 0; }
  .mast { gap: 4px; height: 52px; padding: 0 10px 0 14px; }
  .tools { gap: 0; }
  .tenant-picker > span { max-width: calc(100vw - 245px); }
}
</style>
