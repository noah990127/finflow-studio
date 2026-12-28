<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, shallowRef } from 'vue'
import { Check, Download, Laptop, LoaderCircle, X } from 'lucide-vue-next'
import { get, post } from './api'
import { landingTenant } from './teamShortcuts'
import { connectLocal, detectionBlocked, matchDesktop, probe, supportedDesktop, type LocalDesktop } from './desktopDiscovery'
import { desktopChoice, desktopPreferenceKey, packageLinks, pairingApproval, selectedDesktop,
  type AgentPackage, type DesktopDevice, type DesktopGrants } from './welink'
import type { Tenant } from './types'
import { updateView } from './desktopUpdate'
import DesktopUpdateNotice from './DesktopUpdateNotice.vue'
import DesktopUpdateStatus from './DesktopUpdateStatus.vue'
import DesktopAccounts from './DesktopAccounts.vue'
import DevicePermissions from './DevicePermissions.vue'
import './forms.css'

const props = defineProps<{ actor: string }>()
const teams = ref<Tenant[]>([])
const tenant = ref('')
const team = computed(() => teams.value.find(t => t.id === tenant.value))
const installer = shallowRef<ReturnType<typeof packageLinks>[number]>()
const title = {
  hidden: '', install: '连接桌面助手', offline: '还没连上这台电脑', ready: '已找到桌面助手',
  waiting: '正在等待助手启动', pairing: '正在连接这台电脑', confirm: '核对设备和权限',
  starting: '已授权，等待助手上线', switch: '使用这台电脑？', other: '请核对配对账号',
  done: '桌面助手已连接', blocked: '浏览器未允许本机检测', error: '暂时无法连接',
}
const phase = ref<keyof typeof title>('hidden')
const quietAccounts = ref(false)
const busy = ref(false)
const error = ref('')
const pending = computed(() => ['waiting', 'pairing', 'starting'].includes(phase.value))
const device = shallowRef<DesktopDevice>()
const updateNotice = ref<InstanceType<typeof DesktopUpdateNotice>>()
const tracked = shallowRef<{tenant:string; item:DesktopDevice}>()
const grants = ref<DesktopGrants>()
const manual = computed(() => '#/team?' + new URLSearchParams({ tenant: tenant.value, entry: 'device', from: 'setup' }))
const offer = shallowRef<LocalDesktop>()
let key = ''
let revision = 0
let timer: ReturnType<typeof setTimeout>
let closed = false
const inventory = (id: string) => get<DesktopDevice[]>(id, '/devices/summary')
function read(k: string) { try { return k && localStorage.getItem(k) || '' } catch { return '' } }
function save(k: string, value: string) { try { if (k) localStorage.setItem(k, value) } catch { /* Optional browser preference. */ } }
function cancel() { clearTimeout(timer); busy.value = false; return ++revision }
function stale(n: number) { return closed || n !== revision }
function hide() { cancel(); phase.value = 'hidden' }
function dismiss() {
  if (key && phase.value === 'done') save(key + ':accounts', String(Date.now() + 86400000))
  if (key && ['install', 'offline', 'other', 'ready', 'blocked', 'switch'].includes(phase.value)) save(key + ':later', String(Date.now() + 7 * 86400000))
  hide()
}
function fail(reason?: unknown) {
  error.value = reason instanceof Error && !(reason instanceof TypeError) ? reason.message : '请确认助手正在运行，允许浏览器访问本地网络后重试。'
  phase.value = 'error'
  busy.value = false
}
function useDevice(item: DesktopDevice, quiet: boolean) {
  if (item.state !== 'ACTIVE' || !item.online) return
  const chosen = desktopChoice(item)
  if (!chosen || !key) return fail()
  save(key, chosen)
  if (read(key) !== chosen) return fail(new Error('浏览器禁止保存本机选择，请在桌面助手中手动选择。'))
  tracked.value = { tenant: tenant.value, item }
  if (quiet && Number(read(key + ':accounts')) > Date.now()) return hide()
  device.value = item
  quietAccounts.value = quiet
  phase.value = 'done'
}
function showPending(item: DesktopDevice) {
  device.value = item
  if (!item.grants) return fail()
  grants.value = { ...item.grants }
  phase.value = 'confirm'
}

async function detect(explicit = false, requested = '') {
  if (phase.value === 'done') hide()
  tracked.value = undefined
  const n = cancel()
  busy.value = true
  try {
    const list = await get<Tenant[]>('', '/tenants')
    if (stale(n) || !list.length) return
    const route = new URLSearchParams(location.hash.split('?')[1])
    let previous = ''
    try { previous = sessionStorage.getItem('teamops:last-team:' + props.actor) ?? '' } catch { /* optional */ }
    const id = landingTenant(list, requested || route.get('tenant') || '', previous)
    if (!id) return
    const [items, released, preference] = await Promise.all([
      inventory(id), get<{items: AgentPackage[]}>(id, '/devices/packages'), desktopPreferenceKey(id, props.actor),
    ])
    if (stale(n)) return
    key = preference
    teams.value = list
    tenant.value = id
    installer.value = packageLinks(id, released.items).find(item => 'installer' in item)
    const remembered = selectedDesktop(items, read(key))
    const local = await probe()
    const blocked = !local && await detectionBlocked()
    if (stale(n)) return
    offer.value = local
    error.value = ''
    const snoozed = !explicit && key && Number(read(key + ':later')) > Date.now()
    if (local?.state === 'paired') {
      // An employee can belong to multiple organizations. Only select a
      // matching authorized device in its original organization.
      let found = await matchDesktop(local, items)
      if (!found && !requested) {
        for (const other of list.filter(t => t.id !== id)) {
          if (stale(n)) return
          found = await matchDesktop(local, await inventory(other.id))
          if (found) {
            const scoped = await desktopPreferenceKey(other.id, props.actor)
            if (stale(n)) return
            tenant.value = other.id
            key = scoped
            break
          }
        }
      }
      if (stale(n)) return
      if (!found) { phase.value = snoozed ? 'hidden' : 'other'; return }
      if (found.state === 'PENDING') return showPending(found)
      device.value = found
      if (!found.online && updateView(found).switching) {
        tracked.value = { tenant: tenant.value, item: found }
        return hide()
      }
      if (!found.online) { phase.value = snoozed ? 'hidden' : 'offline'; return }
      if (read(key) && read(key) !== desktopChoice(found)) { phase.value = snoozed ? 'hidden' : 'switch'; return }
      return useDevice(found, !explicit)
    }
    if (snoozed || (!explicit && !local && remembered && updateView(remembered).switching)) return hide()
    if (local) phase.value = 'ready'
    else if (!explicit && remembered?.online) hide()
    else if (blocked) phase.value = 'blocked'
    else if (remembered || items.some(item => item.state !== 'REVOKED')) phase.value = 'offline'
    else if (explicit || installer.value) phase.value = 'install'
  } catch (e) { if (!stale(n) && explicit) fail(e) }
  finally { if (!stale(n)) busy.value = false }
}

async function begin(local: LocalDesktop) {
  if (local.state !== 'ready' || closed) return
  const n = cancel()
  phase.value = 'pairing'
  const id = tenant.value
  try {
    await post(id, '/devices/quick-pair', { confirmed: true, challenge: local.challenge, accountCheck: local.accountCheck })
    if (stale(n)) return
    await connectLocal(local)
    if (!stale(n)) watchFor(local, n, Date.now() + 60000)
  } catch (e) { if (!stale(n)) fail(e) }
}

function watchFor(local: LocalDesktop, n: number, deadline: number) {
  timer = setTimeout(async () => {
    if (stale(n)) return
    if (Date.now() > deadline) return fail(new Error('连接超时。请核对本机 WeLink 登录状态，再重新检测。'))
    try {
      const item = await matchDesktop(local, await inventory(tenant.value))
      if (stale(n)) return
      if (item?.state === 'PENDING' && phase.value === 'pairing') return showPending(item)
      if (item?.state === 'ACTIVE' && item.online) return useDevice(item, false)
      watchFor(local, n, deadline)
    } catch (e) { if (!stale(n)) fail(e) }
  }, 1500)
}

function waitForInstall() {
  const n = cancel()
  phase.value = 'waiting'
  const until = Date.now() + 10 * 60000
  async function check() {
    if (stale(n)) return
    if (Date.now() > until) return fail(new Error('没有检测到助手。请在安装完成后点击重新检测。'))
    const local = document.hidden ? undefined : await probe()
    if (stale(n)) return
    if (!local) {
      const blocked = await detectionBlocked()
      if (stale(n)) return
      if (blocked) { phase.value = 'blocked'; return }
      timer = setTimeout(check, 2400)
      return
    }
    offer.value = local
    if (local.state === 'ready') return begin(local)
    await detect(true)
  }
  timer = setTimeout(check, 2000)
}

async function approve() {
  const item = device.value
  const local = offer.value
  if (!item || !grants.value || !local || busy.value) return
  const n = cancel()
  busy.value = true
  try {
    const current = await probe()
    const matched = current?.state === 'paired' && await matchDesktop(current, [item])
    if (stale(n)) return
    if (!matched && await detectionBlocked()) { if (!stale(n)) phase.value = 'blocked'; return }
    if (stale(n)) return
    if (!matched) throw new Error('请先在本机助手中同意连接，再重新检测。若已取消，请重新打开助手。')
    await post(tenant.value, '/devices/' + encodeURIComponent(item.id) + '/approve',
      { ...pairingApproval(item, item.fingerprint), grants: grants.value })
    if (stale(n)) return
    phase.value = 'starting'
    watchFor(current, n, Date.now() + 60000)
  } catch (e) { if (!stale(n)) fail(e) }
  finally { if (!stale(n)) busy.value = false }
}

function launch(event: Event) {
  const id = (event as CustomEvent<string>).detail
  if (typeof id === 'string') void detect(true, id)
}
onMounted(() => {
  if (!supportedDesktop()) return
  window.addEventListener('studio:connect-desktop', launch)
  if (new URLSearchParams(location.hash.split('?')[1]).get('entry') !== 'device') void detect()
})
onBeforeUnmount(() => {
  closed = true
  cancel()
  window.removeEventListener('studio:connect-desktop', launch)
})
</script>

<template>
  <DesktopUpdateNotice ref="updateNotice" v-if="tracked" :key="tracked.tenant + tracked.item.id" :tenant="tracked.tenant"
    :matched="tracked.item" :visible="phase === 'hidden'" @refreshed="item => { if (phase === 'done') device = item }"/>
  <aside v-if="phase !== 'hidden'" v-show="phase !== 'done' || !quietAccounts" class="welcome ux-surface tf-form" aria-label="连接本机桌面助手">
    <header>
      <span class="badge"><Check v-if="phase === 'done'" :size="20"/><LoaderCircle v-else-if="pending" class="spin" :size="20"/><Laptop v-else :size="20"/></span>
      <h2 class="ux-section-title" aria-live="polite">{{ title[phase] }}</h2>
      <button aria-label="关闭连接提示" title="关闭连接提示" @click="dismiss"><X :size="17"/></button>
    </header>
    <DesktopUpdateStatus v-if="phase === 'done' && device" :key="device.id" :tenant="tenant" :device="device"
      @refresh="updateNotice?.refresh()"/>
    <DesktopAccounts v-if="phase === 'done' && device" :key="device.id" :tenant="tenant" :device="device"
      :quiet="quietAccounts" @reveal="quietAccounts = false" @finish="hide"/>
    <template v-else>
      <label v-if="teams.length > 1 && ['install','ready','offline'].includes(phase)" class="tf-field">配对组织
        <select :value="tenant" :disabled="busy" @change="detect(true, ($event.target as HTMLSelectElement).value)">
          <option v-for="t in teams" :key="t.id" :value="t.id">{{ t.name }}</option>
        </select>
      </label>
      <p v-else class="ux-caption">{{ team?.name }} · {{ actor }}</p>
      <template v-if="phase === 'install' || phase === 'offline'">
        <p v-if="phase === 'install'">用本机 WeLink 查会议，或让 AI 在这台电脑上操作网页。只处理团队任务可以跳过。</p>
        <p v-else>助手可能已暂停，或浏览器未允许访问本地网络。已安装时直接打开即可。</p>
        <div class="actions">
          <a v-if="phase === 'offline' || !installer" class="primary" href="databuddy-assistant://open/" @click="waitForInstall">打开本机助手</a>
          <a v-else class="primary" :href="installer.href" download @click="waitForInstall"><Download :size="16"/>下载并连接</a>
          <button @click="dismiss">稍后再说</button>
        </div>
        <div class="actions">
          <a v-if="phase === 'install' && installer" href="databuddy-assistant://open/" @click="waitForInstall">已安装，打开助手</a>
          <details>
            <summary>更多方式</summary>
            <div class="actions">
              <a v-if="phase === 'offline' && installer" :href="installer.href" download @click="waitForInstall">下载 {{ installer.label }}</a>
              <button :disabled="busy" @click="detect(true, tenant)">重新检测</button>
              <a :href="manual" @click="hide">手动连接</a>
            </div>
          </details>
        </div>
        <p v-if="phase === 'install' && installer" class="ux-caption">Windows x64 安装包内置 Python 和独立浏览器。</p>
      </template>
      <template v-else-if="phase === 'ready' && offer">
        <p>助手已启动，点击连接后自动配对，无需复制配对码。</p>
        <button class="primary" :disabled="busy" @click="begin(offer)">连接这台电脑</button>
      </template>
      <p v-else-if="phase === 'blocked'">请在浏览器地址栏左侧的「网站设置」中允许访问本机或本地网络，再点重新检测。也可使用配对码手动连接，无需重装。</p>
      <p v-else-if="phase === 'waiting'">请打开安装包，完成后勾选「启动助手」。若本机提示登录 WeLink，请用本人账号扫码。浏览器提示访问本地网络时，请核对工作台网址并允许，此页会自动继续。</p>
      <p v-else-if="phase === 'pairing'">正在核对本机 WeLink 账号，请留意助手确认窗口。</p>
      <template v-else-if="phase === 'confirm' && device?.grants">
        <p>请在电脑弹窗中核对指纹并同意连接，再选择允许的操作。</p>
        <strong class="fingerprint">{{ device.fingerprint }}</strong>
        <DevicePermissions :key="device.id" :device="device" :grants="device.grants" @change="grants = $event"/>
        <button class="primary" :disabled="busy || !(grants?.meetings || grants?.browser || grants?.send)" @click="approve">指纹一致，确认授权</button>
      </template>
      <p v-else-if="phase === 'starting'">授权已保存，正在等待本机助手上线。</p>
      <template v-else-if="phase === 'switch' && device">
        <p>你之前选择了其他设备。是否改用本机的「{{ device.name }}」？</p>
        <button class="primary" @click="useDevice(device, false)">改用这台电脑</button>
      </template>
      <p v-else-if="phase === 'other'">这台电脑的配对与当前账号或组织不匹配。请检查登录账号和授权状态，无需重新安装。</p>
      <p v-else-if="phase === 'error'" role="alert">{{ error }}</p>
      <div v-if="!['confirm', 'install', 'offline'].includes(phase)" class="actions footer">
        <button v-if="!pending || phase === 'waiting'" :disabled="busy" @click="detect(true, tenant)">重新检测</button>
        <a :href="manual" @click="hide">手动连接</a>
      </div>
    </template>
  </aside>
</template>

<style scoped>
.welcome { position: fixed; z-index: 1900; right: 20px; bottom: 20px; width: min(386px, calc(100vw - 40px)); max-height: calc(100dvh - 40px); overflow: auto; box-sizing: border-box; padding: 18px; display: grid; grid-template-columns: minmax(0,1fr); gap: 10px; background: white; border: 1px solid #d8e1ec; box-shadow: 0 10px 36px #102e5721; border-radius: 14px; }
header, .actions, .badge, button, a { display:flex; align-items:center; gap:8px; }
header h2 {flex:1; min-width:0}
.badge { background: var(--surface-hover); color:#215fc8; padding:8px; border-radius:10px; }
.actions { flex-wrap:wrap; }
button, a { text-decoration:none; color:#215fc8; font:inherit; background:none; border:0; border-radius:7px; cursor:pointer; padding:4px; min-height:36px; box-sizing:border-box; overflow-wrap:anywhere; }
button:hover, a:hover { background:var(--surface-hover); }
button:disabled { opacity:.55; cursor:default; }
.primary { background:#215fc8; color:white; padding:8px 14px; justify-self:start; }
.primary:hover {background:#174da8}
.fingerprint {font-family:monospace; letter-spacing:2px; color:#215fc8}
summary { color: #215fc8; cursor:pointer; padding:8px 4px; }
details[open] { width: 100% }
.footer { border-top:1px solid #e7ecf3; padding-top:6px; }
.spin { animation: rotate 1.6s linear infinite; }
@keyframes rotate { to { transform:rotate(360deg) } }
@media (prefers-reduced-motion: reduce) { .spin { animation:none } }
@media (max-width:480px) { .welcome { right:10px; bottom:10px; width:calc(100vw - 20px); max-height:calc(100dvh - 20px); padding:16px; } }
</style>
