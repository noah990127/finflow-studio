<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import AgentPermissions from './AgentPermissions.vue'
import { Copy, Laptop, RefreshCw } from 'lucide-vue-next'
import { get, post, write } from './api'
import { message } from './formSupport'
import { dateTime } from './labels'
import type { Directory } from './types'
import DesktopAccounts from './DesktopAccounts.vue'
import DesktopBusinessTeam from './DesktopBusinessTeam.vue'
import { desktopSelection, personalDesktop, type DesktopScope } from './desktopScopes'
import {
  bindingCommand, desktopChoice, operationNames, packageLinks, pairingApproval, pairingRequest, pending, runtimeLabel,
  selectedDesktop, sourceLabel, stateNames, usableList, verifyPairing,
  type DesktopGrants, type AgentPackage, type DesktopDevice, type DesktopJob, type DesktopState, type MeetingSourceMode, type Pairing,
} from './welink'
import DesktopNotifications from './DesktopNotifications.vue'
import DevicePermissions from './DevicePermissions.vue'
import { useDesktopUpdates } from './desktopUpdateTracker'
import DesktopUpdateStatus from './DesktopUpdateStatus.vue'
import { updateView } from './desktopUpdate'
import WeLinkInstaller from './WeLinkInstaller.vue'
import WeLinkTasks from './WeLinkTasks.vue'
import { supportedDesktop } from './desktopDiscovery'
import './forms.css'

const props = defineProps<{ scope: DesktopScope; directory?: Directory; actor: string; projectId?: string; requested?: string }>()
const emit = defineEmits<{ close: []; meeting: [id: string, tenant: string] }>()
const tenant = props.scope.id
const origin = location.origin
const teamWork = ref(tenant === personalDesktop && !!props.requested && props.requested !== personalDesktop)
const business = shallowRef<DesktopScope>()
const workScope = computed(() => business.value ?? props.scope)
const workTenant = computed(() => workScope.value.id)
const teamState = shallowRef<DesktopState>()
const teamIssue = ref('')
const workState = computed(() => teamWork.value ? teamState.value : state.value)
const workDevice = computed(() => device.value && selectedDesktop(workState.value?.devices ?? [], selected.value))
const actionKey = computed(() => JSON.stringify([workTenant.value, selected.value, workDevice.value?.grants?.version]))
// Key the child and callbacks together. Losing membership or changing workspaces
// invalidates in-flight form interactions even if the same desktop is still online.
const actions = computed(() => {
  const current = actionKey.value
  return {
    queue: (id: string, command: object) => current === actionKey.value ? queue(id, command) : Promise.resolve(false),
    bind: (id: string, command: ReturnType<typeof bindingCommand>) =>
      current === actionKey.value ? bind(id, command) : Promise.resolve(false),
  }
})
function toggleTeam() {
  teamWork.value = !teamWork.value
  if (!teamWork.value) changeTeam()
}
function quickConnect() {
  if (closed) return
  emit('close')
  const detail = business.value ? { tenant, business: business.value.id } : tenant
  window.dispatchEvent(new CustomEvent('studio:connect-desktop', { detail }))
}
const packages = shallowRef<ReturnType<typeof packageLinks>>([])
const releaseIssue = ref('')
const readingPackages = ref(false)
const projects = shallowRef<Directory>()
const projectIssue = ref('')
const state = shallowRef<DesktopState>()
const active = computed(() => state.value?.devices.filter(device => device.state === 'ACTIVE') ?? [])
const waiting = computed(() => state.value?.devices.filter(device => device.state === 'PENDING') ?? [])
const revoked = computed(() => state.value?.devices.filter(device => device.state === 'REVOKED') ?? [])
let preferenceKey = ''
const selected = ref('')
const device = computed(() => selectedDesktop(active.value, selected.value))
const update = computed(() => device.value && updateView(device.value))
const updates = useDesktopUpdates()
const assisted = supportedDesktop()
const pendingLocal = computed(() => assisted ? waiting.value.filter(d => d.meetingSource === 'CLI' && d.grants) : [])
watch(device, item => { updates.panel.value = { actor: props.actor, device: item } }, { immediate: true })
onBeforeUnmount(() => { if (updates.panel.value?.actor === props.actor) updates.panel.value = undefined })
const source = ref<MeetingSourceMode>('CLI')
const mode = computed(() => device.value && runtimeLabel(device.value))
const owner = ref<HTMLElement>()
const pairing = shallowRef<Pairing>()
const copied = ref('')
const adding = ref(false)
const checked = shallowRef<DesktopDevice>()
const permissions = new Map<string, DesktopGrants>()
function savePermissions(item: DesktopDevice, grants: DesktopGrants) {
  return mutate(() => post(tenant, path(item.id) + '/permissions', { confirmed: true, fingerprint: item.fingerprint, grants }))
}
const removing = ref('')
const now = ref(Date.now())
let retryable = false
let failures = 0
const justApproved = shallowRef<{ id: string; until: number }>()
const connecting = computed(() => device.value && !device.value.online && !device.value.lastSeenAt
  && justApproved.value?.id === device.value.id && now.value < justApproved.value.until)
const busy = ref(false)
defineExpose({ busy })
const loading = ref(false)
const readError = ref('')
const failure = ref('')
const tasks = ref<InstanceType<typeof WeLinkTasks>>()
const more = ref(false)
const history = computed(() => workState.value?.jobs.filter(job => !props.projectId || job.kind === 'LIST'
  || (job.kind === 'IMPORT' && job.projectId === props.projectId)) ?? [])
const jobs = computed(() => history.value.slice(0, more.value ? undefined : 4))
let timer: ReturnType<typeof setTimeout>
let generation = 0
let closed = false

function remember(item: DesktopDevice) {
  selected.value = desktopChoice(item)
  if (!preferenceKey || !selected.value) return
  try { localStorage.setItem(preferenceKey, selected.value) } catch { /* This drawer still retains the choice. */ }
}

function storageChanged(event: StorageEvent) {
  if (!preferenceKey || (event.key !== null && event.key !== preferenceKey) || event.newValue === selected.value) return
  // Never move a pending message, import or permission draft to another computer.
  selected.value = removing.value = ''
}
function choose(event: Event) {
  const id = (event.target as HTMLSelectElement).value
  const item = active.value.find(d => d.id === id)
  if (!item || busy.value || pairing.value) return
  adding.value = false
  removing.value = ''
  remember(item)
}

async function load() {
  clearTimeout(timer)
  if (closed || document.hidden) return
  const marker = ++generation
  loading.value = true
  try {
    const team = business.value
    const [result, work] = await Promise.all([
      get<DesktopState>(tenant, '/devices'),
      team ? get<DesktopState>(team.id, '/devices').catch(() => undefined) : undefined,
    ])
    if (marker !== generation) return
    const preference = !state.value && await desktopSelection(props.actor, result.devices)
    if (marker !== generation) return
    now.value = Date.now()
    if (pairing.value && (Date.parse(pairing.value.expiresAt) <= now.value ||
      result.devices.some(d => d.state === 'PENDING' && !waiting.value.some(w => w.id === d.id)))) {
      pairing.value = undefined
      adding.value = false
    }
    if (preference && assisted && updates.ready.value && !props.projectId &&
        !result.devices.some(d => d.state !== 'REVOKED')) {
      quickConnect()
      return
    }
    if (preference) {
      preferenceKey = preference.key
      selected.value = preference.choice
    }
    teamState.value = work
    teamIssue.value = team && !work ? '无法读取该组织的操作，请检查成员权限后刷新。' : ''
    if (teamIssue.value) {
      projects.value = undefined
      managing.value = false
    }
    state.value = result
    if (justApproved.value && device.value?.id === justApproved.value.id && device.value.online) justApproved.value = undefined
    retryable = false
    failures = 0
    // Retain the stale hint until explicitly changed. Removing it would let
    // an older organization preference silently select a different computer.
    if (selected.value && !device.value) selected.value = ''
    if (!waiting.value.some(d => d.id === checked.value?.id && desktopChoice(d) === desktopChoice(checked.value))) {
      checked.value = undefined
    }
    readError.value = ''
  } catch (e) {
    if (marker !== generation) return
    readError.value = message(e)
    const status = (e as {status?:number}).status
    retryable = !status || status === 408 || status === 429 || status >= 500
    if (retryable) failures = Math.min(failures + 1, 5)
    if ([401, 403, 404].includes((e as { status: number }).status)) {
      state.value = teamState.value = projects.value = pairing.value = checked.value = undefined
      managing.value = false
    }
  } finally {
    if (marker === generation) {
      loading.value = false
      const watching = update.value?.updating || device.value?.updateControl === 'COOLDOWN' || pairing.value || waiting.value.length || workState.value?.jobs.some(pending) || device.value?.online === false
      if (!closed && !document.hidden && retryable) timer = setTimeout(load, Math.min(30000, 1500 * 2 ** failures))
      else if (!closed && !document.hidden && !readError.value) timer = setTimeout(load, update.value?.updating ? 2000 : watching ? 3000 : 10000)
    }
  }
}
function visibility() {
  if (!busy.value) void load()
}
const installing = computed(() => !!state.value && ((!active.value.length && !waiting.value.length) || adding.value || !!pairing.value))
watch(installing, needed => {
  if (needed && !assisted) void releases()
  else releaseIssue.value = ''
})
async function releases() {
  if (assisted || !installing.value || readingPackages.value || closed) return
  readingPackages.value = true
  releaseIssue.value = ''
  try {
    const result = await get<{ items: AgentPackage[] }>(tenant, '/devices/packages')
    if (!closed) packages.value = packageLinks(tenant, result.items)
  } catch {
    packages.value = []
    releaseIssue.value = '暂时无法获取安装包。请检查网络或联系管理员。'
  } finally { readingPackages.value = false }
}

// Installing and pairing never needs a directory of the organization's employees.
// Read projects only for an explicit team operation with meeting-list access.
const needsProjects = computed(() => !props.directory && !!business.value && !!workDevice.value?.capabilities.includes('LIST'))
let projectRequest = 0
async function readProjects() {
  const token = ++projectRequest
  if (!needsProjects.value) return
  projectIssue.value = ''
  try {
    const result = await get<Directory>(workTenant.value, '/directory')
    if (closed || !needsProjects.value || token !== projectRequest) return
    if (result.tenant.id !== workTenant.value) throw new Error()
    projects.value = result
  } catch {
    if (!closed && needsProjects.value && token === projectRequest) projectIssue.value = '暂时无法核对会议项目，仍可管理电脑。'
  }
}
function changeTeam(team?: DesktopScope) {
  if (closed || business.value?.id === team?.id) return
  generation++
  projectRequest++
  projects.value = teamState.value = undefined
  teamIssue.value = permissionNotice.value = projectIssue.value = ''
  more.value = managing.value = false
  business.value = team
  if (!busy.value) void load()
}
watch([needsProjects, workTenant], () => {
  projects.value = undefined
  projectIssue.value = ''
  void readProjects()
})
onMounted(() => {
  document.addEventListener('visibilitychange', visibility)
  window.addEventListener('online', visibility)
  window.addEventListener('storage', storageChanged)
  void load()
})
onBeforeUnmount(() => {
  closed = true
  generation++
  clearTimeout(timer)
  document.removeEventListener('visibilitychange', visibility)
  window.removeEventListener('online', visibility)
  window.removeEventListener('storage', storageChanged)
})

// Prevent an earlier poll from overwriting a newer authorization or queue change.
async function mutate(action: () => Promise<unknown>) {
  if (busy.value || readError.value || closed) return false
  generation++
  clearTimeout(timer)
  loading.value = false
  busy.value = true
  failure.value = ''
  try {
    await action()
    return true
  } catch (e) {
    failure.value = message(e)
    owner.value?.scrollIntoView({ block: 'start' })
    return false
  } finally {
    await load()
    busy.value = false
  }
}

function changeSource() {
  pairing.value = undefined
  copied.value = failure.value = ''
}
function pair() {
  const requested = source.value
  return mutate(async () => {
    copied.value = ''
    const result = await post<Pairing>(tenant, '/devices/pairing', pairingRequest(requested))
    pairing.value = verifyPairing(result, requested)
  })
}
async function copyCode() {
  if (!pairing.value) return
  try {
    await navigator.clipboard.writeText(pairing.value.code)
    copied.value = '已复制'
  } catch { copied.value = '请选中配对码手动复制' }
}
const path = (id: string) => '/devices/' + encodeURIComponent(id)
function approve(item: DesktopDevice) {
  if (!checked.value || desktopChoice(checked.value) !== desktopChoice(item)) return
  const fingerprint = checked.value.fingerprint
  return mutate(async () => {
    const approval = pairingApproval(item, fingerprint)
    await post(tenant, path(item.id) + '/approve', item.grants
      ? { ...approval, grants: permissions.get(item.id) ?? item.grants } : approval)
    permissions.delete(item.id)
    if (closed) return
    remember(item)
    justApproved.value = { id: item.id, until: Date.now() + 15000 }
    checked.value = undefined
    adding.value = false
  })
}
function revoke(id: string) {
  return mutate(async () => {
    await post(tenant, path(id) + '/revoke', { confirmed: true })
    removing.value = ''
    checked.value = undefined
  })
}
async function queue(id: string, command: object) {
  if (id !== workDevice.value?.id || teamIssue.value) return false
  return mutate(() => write(workTenant.value, path(id) + '/jobs', command))
}
async function bind(id: string, command: ReturnType<typeof bindingCommand>) {
  const directory = props.directory ?? projects.value
  const context = workTenant.value
  if (!directory || context === personalDesktop || directory.tenant.id !== context || teamIssue.value ||
      id !== workDevice.value?.id || (props.projectId && command.projectId !== props.projectId)) return false
  // Recheck the exact list and project at dispatch. A form from a previous
  // organization must never submit its reviewed binding under a new context.
  const current = workDevice.value
  return mutate(() => {
    const checked = bindingCommand(current, workState.value?.jobs ?? [], directory, command.listJobId,
      command.meetingId, command.projectId, command.scope, workState.value?.bindings ?? [])
    if (command.unitId !== checked.unitId) throw new Error('项目归属已变化，请重新核对。')
    return write(context, path(id) + '/bindings', checked)
  })
}
function cancel(id: string) {
  if (!history.value.some(job => job.id === id)) return
  return mutate(() => post(workTenant.value, '/devices/jobs/' + encodeURIComponent(id) + '/cancel', { confirmed: true }))
}
function viewList(job: DesktopJob) {
  if (job.deviceId !== workDevice.value?.id) return
  tasks.value?.viewList(job.date)
  owner.value?.scrollIntoView({ block: 'start' })
}
async function addDevice() {
  if (assisted) return quickConnect()
  source.value = 'CLI'
  adding.value = true
  await nextTick()
  owner.value?.scrollIntoView({ block: 'start' })
}
const managing = ref(false)
const permissionNotice = ref('')
function permissionsChanged(remembered: boolean) {
  managing.value = false
  permissionNotice.value = remembered ? '本组织授权已保存' : '已撤销本组织的 Agent 授权'
}
</script>

<template>

    <div class="ux-surface tf-form tf-stack welink-assistant">
      <div ref="owner" class="tf-row tf-between identity">
        <div>当前账号 · <strong>{{ actor }}</strong><p class="ux-caption">{{ scope.name }} · 这台电脑仅供本人使用，配对一次即可在个人和团队工作台使用。</p></div>
        <button class="team-icon" title="刷新助手状态" aria-label="刷新助手状态" :disabled="busy || loading" @click="load(); releases()">
          <RefreshCw :size="16"/>
        </button>
      </div>
      <p v-if="readError" class="tf-error" role="alert">
        {{ readError }} <button class="tf-link" :disabled="loading" @click="load">重新读取</button>
      </p>
      <p v-else-if="!state" role="status">正在读取助手状态…</p>
      <p v-if="failure" class="tf-error" role="alert">{{ failure }} <button class="tf-link" @click="failure = ''; load()">刷新状态</button></p>
      <p v-if="installing && !assisted && releaseIssue" role="alert" class="tf-error">{{ releaseIssue }}
        <button type="button" class="tf-link" @click="releases">重新获取安装包</button>
      </p>
      <div v-if="state" class="tf-stack" :inert="busy || !!readError">
        <section v-if="installing" class="tf-stack">
          <h3 class="ux-section-title">连接你的电脑</h3>
          <template v-if="assisted">
            <p>个人和团队共用本机。已有工作账号会自动核对，无需分别配对。</p>
            <button class="tf-btn primary" @click="quickConnect">自动检测并连接本机</button>
          </template>
          <template v-else>
          <fieldset class="source-options tf-row">
            <legend>会议来源</legend>
            <label class="tf-check"><input v-model="source" type="radio" value="CLI" @change="changeSource"/>本机 WeLink CLI</label>
            <label class="tf-check"><input v-model="source" type="radio" value="EXPORT" @change="changeSource"/>转写文件夹</label>
          </fieldset>
          <p v-if="source === 'CLI'">已配置 WeLink CLI 时，请先在本机登录。未配置且只使用浏览器时，选择「转写文件夹」，配对时只勾选网页操作。</p>
          <p v-else>桌面助手从本人电脑的专用文件夹读取已导出的会议转写。请确认助手显示的是转写文件夹模式。</p>
          <div class="tf-stack tf-card">
            <p v-if="readingPackages && !packages.length" role="status">正在核对安装包…</p>
            <WeLinkInstaller v-else-if="!releaseIssue" :packages="packages"/>
            <p>在助手中核对工作台地址，粘贴一次性配对码。请勿转发。按本机提示确认连接和启动方式。</p>
            <strong v-if="origin.startsWith('https://')" class="address">{{ origin }}</strong>
            <p v-else class="tf-alert">桌面助手需要 HTTPS 地址。请向管理员获取本工作台的安全访问地址。</p>
            <template v-if="pairing">
              <div class="tf-row">
                <strong class="pairing-code">{{ pairing.code }}</strong>
                <button class="tf-btn" @click="copyCode"><Copy :size="15"/>复制配对码</button>
                <span role="status">{{ copied }}</span>
              </div>
              <p role="status">仅用于「{{ sourceLabel(pairing.meetingSource) }}」，{{ dateTime(pairing.expiresAt) }} 失效。助手显示的来源不同时，请先核对本机配置。</p>
            </template>
            <div v-else class="tf-row">
              <button class="tf-btn primary" @click="pair">生成配对码</button>
              <button v-if="active.length" class="tf-btn" @click="adding = false">取消</button>
            </div>
          </div>
          </template>
        </section>
        <button v-if="assisted && !installing && waiting.length" class="tf-btn primary" @click="quickConnect">继续连接本机</button>
        <DesktopAccounts v-if="!device && !projectId && actor !== 'default'" :actor="actor" :quiet="false" embedded task-only/>
        <details v-if="pendingLocal.length">
          <summary>未完成的本机连接 · {{ pendingLocal.length }}</summary>
          <p>未确认的连接五分钟后自动失效。若已在别处确认，撤销会同时解除那台电脑的授权。</p>
          <div v-for="item in pendingLocal" :key="item.id" class="tf-stack tf-card">
            <span>{{ item.name }} · {{ dateTime(item.createdAt) }}</span>
            <code class="fingerprint">{{ item.fingerprint }}</code>
            <button class="tf-btn" @click="revoke(item.id)">撤销这次连接</button>
          </div>
        </details>
        <section v-for="item in waiting.filter(w => !assisted || w.meetingSource !== 'CLI' || !w.grants)" :key="item.id" class="tf-card tf-stack">
          <h3 class="ux-section-title">核对设备 · {{ item.name }}</h3>
          <p>会议来源 · <strong>{{ sourceLabel(item.meetingSource) }}</strong></p>
          <DevicePermissions v-if="item.grants" :key="item.id" :device="item" :grants="item.grants"
            @change="permissions.set(item.id, $event)"/>
          <p v-else>允许{{ item.capabilities.map(kind => operationNames[kind]).join('、') }}。配对后授权有效期为 90 天，可随时撤销。</p>
          <p v-if="!item.grants && item.targets.length">接收对象 · {{ item.targets.join('、') }}</p>
          <p v-if="!item.meetingSource || item.meetingSource === 'UNKNOWN'" role="alert" class="tf-alert">无法核对会议来源，请拒绝配对并更新桌面助手。</p>
          <p v-else>请核对这台电脑的助手显示的账号、来源、设备指纹和权限。如有差异，请拒绝配对。</p>
          <code class="fingerprint">{{ item.fingerprint }}</code>
          <template v-if="item.meetingSource === 'CLI' || item.meetingSource === 'EXPORT'">
          <p v-if="assisted">请在本机核对工号和指纹后确认。</p>
          <template v-else>
          <p>核对无误后，在助手中输入 <strong>YES</strong> 授权并开启登录自启，再在此确认配对。助手提示已在后台运行后即可关闭窗口。</p>
          <p>也可输入 <strong>ONCE</strong>，仅本次在前台运行，使用期间请保持助手窗口打开。</p>
          </template>
          <label class="tf-check">
            <input type="checkbox" :checked="checked?.id === item.id" @change="checked = checked?.id === item.id ? undefined : item"/>
            我已核对设备指纹
          </label>
          </template>
          <div class="tf-buttons">
            <button class="tf-btn" @click="revoke(item.id)">拒绝配对</button>
            <button v-if="item.meetingSource === 'CLI' || item.meetingSource === 'EXPORT'" class="tf-btn primary"
              :disabled="!checked || desktopChoice(checked) !== desktopChoice(item)" @click="approve(item)">确认配对</button>
          </div>
        </section>
        <template v-if="active.length > 1 || (active.length && !device)">
          <label class="tf-field"><span>执行电脑</span>
            <select :value="device?.id ?? ''" aria-label="执行电脑" @change="choose">
              <option disabled value="">请核对设备名、指纹和会议来源</option>
              <option v-for="item in active" :key="item.id" :value="item.id">{{ item.name }} · {{ item.fingerprint }} · {{ sourceLabel(item.meetingSource) }} · {{ item.online ? '在线' : '离线' }}</option>
            </select>
          </label>
          <div v-if="!device && !adding && !pairing" class="tf-row">
            <p>选择你已配对的电脑，本浏览器会记住选择。操作只交给选定的电脑。</p>
            <button class="tf-btn" @click="addDevice">连接本机</button>
          </div>
        </template>
        <template v-if="device">
          <section class="tf-stack">
            <div class="tf-row" role="status">
              <strong class="device-name"><Laptop :size="18"/>{{ device.name }}</strong>
              <span class="tf-chip" :class="device.online ? 'done' : 'warn'">{{ update?.switching ? '重启中' : device.online ? '在线' : '离线' }}</span>
              <span v-if="mode" class="ux-caption">{{ mode }}</span>
              <span v-if="device.lastSeenAt" class="ux-caption">最近连接 {{ dateTime(device.lastSeenAt) }}</span>
            </div>
            <DesktopUpdateStatus v-if="device.grants" :key="device.id" :tenant="tenant" :device="device" @refresh="load"/>
            <DesktopAccounts v-if="!projectId && actor !== 'default'" :key="'accounts-' + device.id + ':' + device.online + ':' + device.grants?.version"
              :device="device" :actor="actor" :quiet="false" embedded
              :task-only="!device.online || !device.grants?.meetings || device.meetingSource !== 'CLI' || !supportedDesktop()"/>
            <DesktopNotifications v-if="device.grants" :key="'notifications-' + device.id" :tenant="tenant" :device="device"/>
            <DevicePermissions v-if="device.grants" :key="device.id + device.grants.version" :device="device" :grants="device.grants"
              @save="savePermissions(device, $event)"/>
            <p v-if="device.grants && !device.grants.meetings" class="ux-caption">本机会议读取未开启。</p>
            <p v-else-if="device.meetingSource === 'CLI'">会议由「{{ device.name }}」上的 WeLink CLI 读取。服务器不会启动 CLI。</p>
            <p v-else-if="device.meetingSource === 'EXPORT'">会议来源 · 「{{ device.name }}」的转写文件夹</p>
            <p v-else class="tf-alert">{{ sourceLabel(device.meetingSource) }}。请到这台电脑的助手设置核对，更新助手并重新配对后可显示来源。</p>
            <p v-if="connecting" class="tf-hint" role="status">配对已确认，正在等待助手连接。若已选择登录自启，请等助手提示已在后台运行后再关闭窗口。</p>
            <p v-else-if="!device.online && !update?.switching" class="tf-hint">请确认这台电脑已登录并联网。若已暂停，请按「设备管理」中的说明恢复。离线请求会排队等待。只有这台电脑上线后才能处理未过期的请求。</p>
            <details v-if="!update?.switching && !connecting && !adding && !pairing && (!device.online || device.runtimeMode !== 'LOGIN')" :key="'setup-' + device.id">
              <summary>如何开启登录自启？</summary>
              <div class="tf-stack">
                <p>在这台电脑上启动一次新版助手。若助手正在前台运行，请先退出。授权有效期内无需重新配对。</p>
                <p>核对账号、设备指纹和权限后，在助手中确认登录自启。设置完成后即可关闭窗口，以后登录电脑时助手会自动在后台运行。</p>
              </div>
            </details>
            <details :key="device.id">
              <summary>设备管理</summary>
              <div class="tf-stack">
                <p>在电脑上打开助手设置，可查看转写文件夹、暂停或恢复助手、关闭登录自启。Windows 安装版从开始菜单打开「Databuddy 助手设置」，ZIP 版双击 <code>Settings.cmd</code>，macOS 和 Linux 在解压目录运行 <code>./local-agent settings</code>。</p>
                <p v-if="!device.grants">已授权 · {{ device.capabilities.map(kind => operationNames[kind]).join('、') }}</p>
                <p class="ux-caption">授权有效期至 {{ dateTime(device.expiresAt) }}</p>
                <code class="fingerprint">{{ device.fingerprint }}</code>
                <template v-if="removing === device.id">
                  <p>撤销「{{ device.name }}」的授权将断开本人所有工作台与这台电脑的连接，取消各组织排队中的操作。已开始发送的消息可能无法撤回，重新连接需再次配对。</p>
                  <div class="tf-row">
                    <button class="tf-btn" @click="removing = ''">取消</button>
                    <button class="tf-btn danger" @click="revoke(device.id)">确认撤销</button>
                  </div>
                </template>
                <div v-else class="tf-row">
                  <button class="tf-link danger" @click="removing = device.id">撤销授权</button>
                </div>
              </div>
            </details>
          </section>
        </template>
        <template v-if="tenant === personalDesktop">
          <button type="button" class="tf-link" :aria-expanded="teamWork"
            @click="toggleTeam">{{ teamWork ? '返回个人操作' : '团队工作 · 导入会议与管理 Agent 授权' }}</button>
          <DesktopBusinessTeam v-if="teamWork" :actor="actor" :requested="requested" :disabled="busy" @change="changeTeam"/>
          <p v-if="teamIssue" role="alert" class="tf-error">{{ teamIssue }}</p>
        </template>
        <div v-if="!projectId && workTenant !== personalDesktop && !teamIssue && !readError">
          <div class="tf-row">
            <button type="button" class="tf-link" :aria-expanded="managing" @click="managing = !managing; permissionNotice = ''">
              {{ managing ? '收起授权' : '管理 Agent 授权' }}
            </button>
            <span v-if="permissionNotice" role="status">{{ permissionNotice }}</span>
          </div>
          <AgentPermissions v-if="managing" :actor="actor" :key="workTenant" :tenant="workTenant"
            :organization="workScope.name" @changed="permissionsChanged"/>
        </div>
        <template v-if="workDevice && workState">
          <p v-if="projectIssue" class="tf-error" role="alert">{{ projectIssue }}
            <button type="button" class="tf-link" @click="readProjects">重新读取项目</button>
          </p>
          <WeLinkTasks v-if="workDevice.capabilities.length" ref="tasks" :key="actionKey" :directory="directory ?? projects"
            :jobs="workState.jobs" :device="workDevice" :now="now" :queue="actions.queue"
            :project-id="projectId" :bindings="workState.bindings ?? []" :bind="actions.bind"
            @refresh="visibility" @meeting="emit('meeting', $event, workTenant)"/>
        </template>
        <section v-if="jobs.length" class="tf-stack tf-section">
          <h3 class="ux-section-title">最近操作</h3>
          <article v-for="job in jobs" :key="job.id">
            <div class="tf-row tf-between">
              <strong>{{ operationNames[job.kind] }}<template v-if="job.title || job.date || job.target"> · {{ job.title || job.date || job.target }}</template></strong>
              <span role="status" class="tf-chip" :class="{ done: job.state === 'SUCCEEDED', warn: ['FAILED','UNCERTAIN','EXPIRED'].includes(job.state) }">
                {{ stateNames[job.state] }}
              </span>
            </div>
            <p class="ux-caption">
              {{ state.devices.find(d => d.id === job.deviceId)?.name || '历史设备' }} · {{ dateTime(job.createdAt) }}
              <template v-if="job.state === 'QUEUED'"> · {{ dateTime(job.expiresAt) }} 到期</template>
            </p>
            <p v-if="job.state === 'UNCERTAIN'" class="tf-alert">请先在 WeLink 核对执行结果，避免重复提交。</p>
            <p v-else-if="job.state === 'FAILED'" class="tf-error">请在电脑上检查助手配置和 WeLink 数据源。</p>
            <p v-if="job.receipt">{{ job.receipt }}</p>
            <button v-if="job.state === 'QUEUED'" class="tf-link" @click="cancel(job.id)">取消排队</button>
            <button v-else-if="job.kind === 'IMPORT' && job.state === 'SUCCEEDED' && job.meetingId" class="tf-link"
              @click="emit('meeting', job.meetingId, workTenant)">打开草稿</button>
            <button v-else-if="workDevice && usableList(job, workDevice, now)" class="tf-link" @click="viewList(job)">查看列表</button>
          </article>
          <button v-if="history.length > 4" class="tf-link" @click="more = !more">{{ more ? '收起' : '查看更多操作' }}</button>
        </section>
        <details v-if="revoked.length" class="tf-section">
          <summary>已撤销的设备 · {{ revoked.length }}</summary>
          <p v-for="item in revoked" :key="item.id">{{ item.name }} · {{ dateTime(item.createdAt) }} 配对</p>
        </details>
      </div>
    </div>

</template>

<style scoped>
.welink-assistant .tf-row > * { min-width: 0; }
.source-options { margin: 0; padding: 0; border: 0; column-gap: 16px; }
.source-options legend { padding: 0; font-weight: 580; }
.source-options label { min-height: 36px; cursor: pointer; }
.welink-assistant :is(.tf-check, .tf-field, .tf-alert, .tf-hint, .tf-error) { font-size: var(--font-body); }
.source-options input:focus-visible { outline: 2px solid #215fc8; outline-offset: 2px; }
.identity > div { flex: 1; }
.device-name { display: flex; gap: 8px; align-items: center; }
.welink-assistant .team-icon { display: inline-grid; place-items: center; flex: none; width: 36px; height: 36px; border: 0; background: transparent; color: var(--text-muted); border-radius: 8px; }
.welink-assistant .team-icon:hover { background: var(--surface-subtle); }
.address, .pairing-code, .fingerprint { user-select: all; }
.pairing-code { font-size: var(--font-section); letter-spacing: .08em; }
.fingerprint { padding: 8px; border-radius: 6px; background: var(--surface-subtle); }
article { display: grid; grid-template-columns: minmax(0, 1fr); justify-items: start; gap: 6px; }
article > .tf-row { width: 100%; }
</style>
