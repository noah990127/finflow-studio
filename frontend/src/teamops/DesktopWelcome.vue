<script setup lang="ts">
import { computed, inject, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { Check, Download, Laptop, LoaderCircle, X } from 'lucide-vue-next'
import { get, post } from './api'
import { connectLocal, detectionBlocked, matchDesktop, matchesActor, probe, supportedDesktop, type Ready, type Paired } from './desktopDiscovery'
import { emptyChoice, enrollment, sameOffer, transientFailure, type Choice } from './desktopPairing'
import { desktopChoice, packageLinks, pairingApproval, selectedDesktop, type AgentPackage, type DesktopDevice } from './welink'
import { desktopManagerKey, desktopSelection, personalDesktop } from './desktopScopes'
import { useDesktopUpdates } from './desktopUpdateTracker'
import { updateView } from './desktopUpdate'
import DesktopUpdateNotice from './DesktopUpdateNotice.vue'
import DesktopUpdateStatus from './DesktopUpdateStatus.vue'
import DesktopAccounts from './DesktopAccounts.vue'
import './forms.css'

const props = defineProps<{ actor: string }>()
const requestedTeam = ref('')
const installer = shallowRef<ReturnType<typeof packageLinks>[number]>()
const title = {
  hidden: '', checking: '正在检测本机助手', install: '连接工作账号', offline: '唤起桌面助手', ready: '连接工作账号',
  waiting: '正在等待助手启动', pairing: '正在核对本机账号', confirm: '请在电脑上确认连接',
  starting: '正在等待助手上线', switch: '使用这台电脑？', other: '请核对登录账号', declined: '已取消连接',
  done: '桌面助手已连接', blocked: '浏览器未允许本机检测', error: '暂时无法连接',
}
const phase = ref<keyof typeof title>('hidden')
const quietAccounts = ref(false)
const taskOnly = ref(false)
const error = ref('')
const reconnecting = ref(false)
const opening = ref(false)
const pending = computed(() => ['checking', 'waiting', 'pairing', 'confirm', 'starting'].includes(phase.value))
const device = shallowRef<DesktopDevice>()
const updateNotice = ref<InstanceType<typeof DesktopUpdateNotice>>()
const tracked = shallowRef<DesktopDevice>()
const choices = ref<Choice>({ meetings: true, browser: false })
const browserInUse = ref(false)
const offer = shallowRef<Ready | Paired>()
const manage = inject(desktopManagerKey)!
const updates = useDesktopUpdates()
const inventory = () => get<DesktopDevice[]>(personalDesktop, '/devices/summary')
let key = ''
let revision = 0
let closed = false
let wake: (() => void) | undefined
function read(k: string) { try { return k && localStorage.getItem(k) || '' } catch { return '' } }
function save(k: string, value: string) { try { if (k) localStorage.setItem(k, value) } catch { /* Optional browser preference. */ } }
function cancel() { wake?.(); reconnecting.value = false; return ++revision }
function stale(n: number) { return closed || n !== revision }
function hide() { cancel(); phase.value = 'hidden'; offer.value = undefined; choices.value = emptyChoice() }
function settings() {
  hide()
  manage(requestedTeam.value)
}
defineExpose({ hide })
function dismiss() {
  if (key && phase.value === 'done') save(key + ':accounts', String(Date.now() + 86400000))
  if (key && ['install', 'offline', 'other', 'ready', 'blocked', 'switch'].includes(phase.value)) save(key + ':later', String(Date.now() + 7 * 86400000))
  hide()
}
function fail(reason?: unknown) {
  error.value = reason instanceof Error && !(reason instanceof TypeError) ? reason.message : '请确认助手正在运行，允许浏览器访问本地网络后重试。'
  phase.value = 'error'
}
function pause(ms: number) {
  return new Promise<void>(resolve => {
    function finish() {
      clearTimeout(timer)
      if (wake === finish) wake = undefined
      resolve()
    }
    const timer = setTimeout(finish, ms)
    wake = finish
  })
}
function useDevice(item: DesktopDevice, quiet: boolean) {
  if (item.state !== 'ACTIVE' || !item.online) return
  const chosen = desktopChoice(item)
  if (!chosen || !key) return fail()
  save(key, chosen)
  if (read(key) !== chosen) return fail(new Error('已连接，但浏览器禁止保存本机选择。请允许本站使用本地存储。'))
  tracked.value = item
  save(key + ':later', '')
  if (quiet && Number(read(key + ':accounts')) > Date.now()) return hide()
  device.value = item
  quietAccounts.value = quiet
  phase.value = 'done'
}
function refreshing(item: DesktopDevice) {
  const view = updateView(item)
  return view.switching || view.recovering
}
function refreshed(item: DesktopDevice) {
  if (phase.value !== 'done' || !device.value || desktopChoice(device.value) !== desktopChoice(item)) return
  if (refreshing(item) || !item.online) return hide()
  device.value = item
}

async function detect(explicit = false, business = '') {
  const n = cancel()
  device.value = offer.value = installer.value = undefined
  taskOnly.value = false
  choices.value = { meetings: true, browser: false }
  key = ''
  const current = /^#\/team(?:\?|$)/.test(location.hash) ? new URLSearchParams(location.hash.split('?')[1]).get('tenant') : ''
  requestedTeam.value = business || current || ''
  phase.value = explicit ? 'checking' : 'hidden'
  try {
    const items = await inventory()
    if (stale(n)) return
    const preference = await desktopSelection(props.actor, items)
    if (stale(n)) return
    key = preference.key
    browserInUse.value = props.actor === 'default' || items.some(item => item.state === 'ACTIVE' && item.grants?.browser)
    const remembered = selectedDesktop(items, read(key))
    if (remembered && refreshing(remembered)) { tracked.value = remembered; return hide() }
    const local = await probe()
    const blocked = !local && await detectionBlocked()
    if (stale(n)) return
    error.value = ''
    const snoozed = !explicit && key && Number(read(key + ':later')) > Date.now()
    if (local?.state === 'paired') {
      const found = await matchDesktop(local, items)
      if (stale(n)) return
      if (!found) { phase.value = snoozed ? 'hidden' : 'other'; return }
      device.value = found
      if (found.state === 'PENDING') {
        offer.value = local
        phase.value = 'ready'
        return
      }
      if (!found.online && refreshing(found)) { tracked.value = found; return hide() }
      if (!found.online) { phase.value = snoozed ? 'hidden' : 'offline'; return }
      if (read(key) && read(key) !== desktopChoice(found)) { phase.value = snoozed ? 'hidden' : 'switch'; return }
      return useDevice(found, !explicit)
    }
    if (snoozed) return hide()
    if (local?.state === 'ready') {
      // A reload can occur while the system dialog is open. Recover only
      // the same in-flight offer, without consuming a second challenge.
      const pending = await matchDesktop(local, items)
      if (stale(n)) return
      if (pending?.state === 'PENDING') device.value = pending
      offer.value = local
      phase.value = 'ready'
      return
    }
    if (local?.state === 'declined') { phase.value = 'declined'; return }
    if (!explicit && remembered?.online) return hide()
    if (blocked) { phase.value = 'blocked'; return }
    // Never make a working helper wait for package metadata or suggest a
    // reinstall because the catalog is temporarily offline.
    const result = await get<{items: AgentPackage[]}>(personalDesktop, '/devices/packages').catch(() => ({items: []}))
    if (stale(n)) return
    installer.value = packageLinks(personalDesktop, result.items).find(item => 'installer' in item)
    if (remembered || items.some(item => item.state !== 'REVOKED')) phase.value = 'offline'
    else if (installer.value) phase.value = 'install'
    else if (explicit) fail(new Error('未获取到 Windows 标准安装包。请重新检测，仍不可用时请联系管理员检查内网发布。已安装可直接打开助手。'))
  } catch (e) { if (!stale(n) && explicit) fail(e) }
}

async function follow(local: Ready | Paired, choice: Choice, n: number) {
  const flow = enrollment(local, choice)
  const deadline = Date.now() + 270000
  let retries = 0
  let checkReceiptUntil = 0
  let nextDelay = 300
  while (!stale(n)) {
    await pause(nextDelay)
    if (stale(n)) return
    if (Date.now() >= deadline) throw new Error('连接已超时。重新检测可继续核对原设备，无需重装。')
    nextDelay = 1300
    // A hidden tab never issues a new approval.
    if (document.hidden) { nextDelay = 4000; continue }
    let items: DesktopDevice[]
    try {
      items = await inventory()
      retries = 0
      reconnecting.value = false
    } catch (e) {
      if (stale(n)) return
      if (!transientFailure(e)) throw e
      reconnecting.value = true
      nextDelay = Math.min(10000, 1200 * 2 ** ++retries)
      continue
    }
    if (stale(n)) return
    const current = await probe()
    const step = await flow.inspect(items, current)
    if (stale(n) || document.hidden) continue
    if (step === 'declined') { phase.value = 'declined'; return }
    if (!current && await detectionBlocked()) { if (!stale(n)) phase.value = 'blocked'; return }
    if (stale(n) || document.hidden) continue
    if (step === 'changed' || step === 'expired') throw new Error('设备或授权已变化。请重新检测，核对本机账号。')
    if (step === 'conflict') throw new Error('另一台电脑已有网页操作权限。请重新检测，只连接会议，或先关闭原电脑的网页权限。')
    const item = flow.device
    if (!item) continue
    device.value = item
    if (step === 'online') {
      if (read(key) && read(key) !== desktopChoice(item)) { phase.value = 'switch'; return }
      return useDevice(item, false)
    }
    if (step === 'starting') { phase.value = 'starting'; continue }
    if (step === 'submitted') {
      if (Date.now() > checkReceiptUntil) throw new Error('还未确认授权结果。请重新检测，继续连接这台电脑。')
      continue
    }
    if (step === 'confirm') { phase.value = 'confirm'; continue }
    if (step !== 'approve') continue
    const grants = flow.take()
    if (!grants || stale(n)) return
    phase.value = 'starting'
    checkReceiptUntil = Date.now() + 30000
    try {
      await post(personalDesktop, '/devices/' + encodeURIComponent(item.id) + '/approve',
        { ...pairingApproval(item, item.fingerprint), grants })
      nextDelay = 500
    } catch (e) {
      if (stale(n)) return
      if (!transientFailure(e)) throw e
      // Never repeat a write whose response may have been lost.
      reconnecting.value = true
    }
  }
}

async function begin(local: Ready | Paired, n: number, choice: Choice) {
  if (stale(n)) return
  phase.value = 'pairing'
  async function connect() {
    if (stale(n)) return
    if (local.state === 'ready') {
      if (!await matchesActor(local, props.actor)) throw new Error('本机 WeLink 和工作台工号不同。请切换到本人账号再连接。')
      if (stale(n)) return
      if (!sameOffer(local, await probe())) throw new Error('本机助手状态已变化，请重新检测。')
      if (stale(n)) return
      if (device.value?.state === 'PENDING' && await matchDesktop(local, [device.value])) {
        if (!stale(n)) await follow(local, choice, n)
        return
      }
      await post(personalDesktop, '/devices/quick-pair', { confirmed: true, challenge: local.challenge, accountCheck: local.accountCheck })
      if (stale(n)) return
      try { await connectLocal(local) } catch (e) {
        // A lost acknowledgment can follow a successful one-time claim.
        if (stale(n)) return
        if (!transientFailure(e)) throw e
      }
    }
    if (!stale(n)) await follow(local, choice, n)
  }
  if (!navigator.locks) return connect()
  await navigator.locks.request('studio:desktop-pair', { ifAvailable: true }, async lock => {
    if (!lock) throw new Error('另一个工作台页面正在连接。请在原页面完成，或稍后重新检测。')
    await connect()
  })
}

async function start(kind: 'connect' | 'install' | 'open') {
  if (pending.value || closed) return
  const intent = phase.value === 'install' || phase.value === 'ready'
  const choice = intent ? { ...choices.value } : emptyChoice()
  const n = cancel()
  try {
    if (kind === 'connect' && offer.value) return await begin(offer.value, n, choice)
    phase.value = 'waiting'
    opening.value = kind === 'open'
    const until = Date.now() + 10 * 60000
    while (!stale(n)) {
      await pause(1800)
      if (stale(n)) return
      if (Date.now() > until) throw new Error('还没有检测到助手。已安装请打开本机助手，无需再下载。')
      if (document.hidden) continue
      const local = await probe()
      if (stale(n)) return
      if (local?.state === 'ready') {
        // Waking a paused/revoked installation is not consent to create a replacement.
        if (!intent) return await detect(true, requestedTeam.value)
        return await begin(local, n, choice)
      }
      if (local?.state === 'declined') { phase.value = 'declined'; return }
      if (local?.state === 'paired') return await detect(true, requestedTeam.value)
      if (!local && await detectionBlocked()) { if (!stale(n)) phase.value = 'blocked'; return }
    }
  } catch (e) { if (!stale(n)) fail(e) }
}

function launch(event: Event) {
  const detail = (event as CustomEvent<string | { tenant: string; business?: string }>).detail
  if (typeof detail === 'string') void detect(true, detail)
  else if (typeof detail?.tenant === 'string') void detect(true, detail.business || detail.tenant)
}
async function resume() {
  if (document.hidden || closed) return
  const n = revision
  if (phase.value === 'blocked' && (await detectionBlocked() || stale(n))) return
  if (wake) wake()
  else if (phase.value === 'blocked') void detect(true, requestedTeam.value)
}
// A change in the site permission bubble need not cause a focus event.
watch(phase, async (stage, _, onCleanup) => {
  if (stage !== 'blocked') return
  let status: PermissionStatus | undefined
  let disposed = false
  onCleanup(() => { disposed = true; status?.removeEventListener('change', resume) })
  for (const name of ['loopback-network', 'local-network-access']) {
    try {
      status = await navigator.permissions.query({ name: name as PermissionName })
      if (disposed) return
      status.addEventListener('change', resume)
      if (status.state !== 'denied') void resume()
      return
    } catch { /* Fall back to the next permission name or window focus. */ }
  }
})
watch(updates.panel, value => { if (value?.actor === props.actor) hide() })
onMounted(() => {
  if (!supportedDesktop()) return
  updates.ready.value = true
  window.addEventListener('studio:connect-desktop', launch)
  window.addEventListener('focus', resume)
  window.addEventListener('online', resume)
  document.addEventListener('visibilitychange', resume)
  if (!updates.panel.value && new URLSearchParams(location.hash.split('?')[1]).get('entry') !== 'device') void detect()
})
onBeforeUnmount(() => {
  closed = true
  updates.ready.value = false
  cancel()
  window.removeEventListener('studio:connect-desktop', launch)
  window.removeEventListener('focus', resume)
  window.removeEventListener('online', resume)
  document.removeEventListener('visibilitychange', resume)
})
</script>

<template>
  <DesktopUpdateNotice ref="updateNotice" :actor="actor" :matched="tracked"
    :visible="phase === 'hidden' || (phase === 'done' && quietAccounts)"
    @unavailable="phase === 'done' && hide()" @refreshed="refreshed"/>
  <aside v-if="phase !== 'hidden'" v-show="phase !== 'done' || !quietAccounts" class="welcome ux-surface tf-form" aria-label="连接本机桌面助手">
    <header>
      <span class="badge"><Check v-if="phase === 'done'" :size="20"/><LoaderCircle v-else-if="pending" class="spin" :size="20"/><Laptop v-else :size="20"/></span>
      <h2 class="ux-section-title" aria-live="polite">{{ title[phase] }}</h2>
      <button aria-label="关闭连接提示" title="关闭连接提示" @click="dismiss"><X :size="17"/></button>
    </header>
    <template v-if="phase === 'done' && device">
      <DesktopUpdateStatus :key="device.id" :tenant="personalDesktop" :device="device" @refresh="updateNotice?.refresh()"/>
      <p v-if="!device.grants?.meetings && !device.grants?.browser && !device.grants?.send">已配对，未授予会议、发送或网页操作权限。</p>
      <DesktopAccounts :key="device.id" :actor="actor" :device="device" :quiet="quietAccounts" :task-only="!device.grants?.meetings"
        @reveal="quietAccounts = false" @finish="hide"/>
      <button type="button" @click="settings">管理权限和桌面提醒</button>
    </template>
    <template v-else>
      <p class="ux-caption">{{ actor }} · 本人电脑连接一次，个人和团队工作台共用。</p>
      <template v-if="phase === 'install' || phase === 'ready'">
        <p v-if="device">{{ offer?.state === 'paired' ? '本机已确认，继续即可完成连接。' : '上次连接尚未完成，继续后请在电脑上确认。' }}</p>
        <p>确认后{{ choices.meetings ? '允许读取本机 WeLink 会议和转写，' : '' }}自动核对本人 WeTask 授权。{{ choices.browser ? '允许在本机操作网页。' : '' }}不会开启消息发送。</p>
        <div class="actions">
          <button v-if="phase === 'ready'" class="primary" @click="start('connect')">{{ device ? '继续连接' : choices.meetings ? '连接 WeLink 和 WeTask' : '连接本机助手' }}</button>
          <a v-else-if="installer" class="primary" :href="installer.href" download @click="start('install')"><Download :size="16"/>下载并连接{{ choices.meetings ? ' WeLink 和 WeTask' : '' }}</a>
          <a v-else class="primary" href="databuddy-assistant://open/" @click="start('open')">打开本机助手</a>
          <button @click="dismiss">稍后再说</button>
        </div>
        <a v-if="phase === 'install' && installer" href="databuddy-assistant://open/" @click="start('open')">已安装，打开助手</a>
      </template>
      <template v-else-if="phase === 'offline'">
        <p>已登记的电脑无需重装。请打开本机助手，连接后会自动核对原授权。</p>
        <a class="primary" href="databuddy-assistant://open/" @click="start('open')">打开本机助手</a>
      </template>
      <template v-else-if="phase === 'blocked'">
        <p>点击地址栏左侧的网站设置，允许访问本地网络，返回后自动检测。无需重装。</p>
        <button class="primary" @click="detect(true, requestedTeam)">重新检测</button>
      </template>
      <template v-else-if="phase === 'waiting'">
        <p>{{ opening ? '请允许浏览器打开本机助手。' : '请双击刚下载的安装包，安装完成会自动启动助手。' }}若 WeLink 提示登录，请在本机扫码。此页会自动继续。</p>
        <a href="databuddy-assistant://open/" @click="opening = true">打开本机助手</a>
      </template>
      <p v-else-if="phase === 'pairing'">正在核对工号。请留意电脑上的确认窗口。</p>
      <template v-else-if="phase === 'confirm' && device">
        <p>在电脑弹窗中核对工号和指纹后点「是」，此页将自动完成连接。</p>
        <strong class="fingerprint">{{ device.fingerprint }}</strong>
      </template>
      <p v-else-if="phase === 'starting'">正在核实授权和在线状态，无需再次配对。</p>
      <template v-else-if="phase === 'switch' && device">
        <p>你之前选择了其他设备。是否改用本机的「{{ device.name }}」？</p>
        <button class="primary" @click="useDevice(device, false)">改用这台电脑</button>
      </template>
      <p v-else-if="phase === 'other'">本机配对与当前账号不匹配或已经失效。请在助手中核对本人登录账号，无需重装。</p>
      <p v-else-if="phase === 'error'" role="alert">{{ error }}</p>
      <p v-if="reconnecting && pending" role="status">网络暂时中断，正在自动恢复。</p>
      <div v-if="['error','other','declined'].includes(phase)" class="actions">
        <button class="primary" @click="detect(true, requestedTeam)">重新检测</button>
        <a href="databuddy-assistant://open/" @click="start('open')">打开本机助手</a>
      </div>
      <details v-if="['offline','ready','install'].includes(phase)">
        <summary>{{ phase === 'install' || phase === 'ready' ? '调整权限' : '更多方式' }}</summary>
        <div v-if="phase === 'install' || phase === 'ready'" class="options">
          <label class="tf-check"><input type="checkbox" v-model="choices.meetings"/>读取 WeLink 会议和转写</label>
          <label v-if="!browserInUse" class="tf-check"><input type="checkbox" v-model="choices.browser"/>在本机独立浏览器操作网页</label>
        </div>
        <div class="actions">
          <a v-if="phase === 'offline' && !device && installer" :href="installer.href" download @click="start('install')">下载 {{ installer.label }}</a>
          <button v-if="['install','offline','ready'].includes(phase)" @click="detect(true, requestedTeam)">重新检测</button>
        </div>
        <p v-if="phase === 'install' && installer" class="ux-caption">Windows x64 安装包内置 Python 和独立浏览器。</p>
      </details>
      <template v-if="actor !== 'default' && ['install', 'offline', 'blocked', 'error'].includes(phase)">
        <button type="button" class="task-only" :aria-expanded="taskOnly" @click="taskOnly = !taskOnly">{{ taskOnly ? '收起 WeTask 状态' : '只用 WeTask，无需安装' }}</button>
        <DesktopAccounts v-if="taskOnly" :actor="actor" :quiet="false" embedded task-only/>
      </template>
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
.task-only { color: var(--text-secondary, #52627a); justify-self: start }
.welcome p { margin: 0; overflow-wrap: anywhere; }
.options { display: grid; gap: 4px; }
.options label { min-height: 36px; }
.spin { animation: rotate 1.6s linear infinite; }
@keyframes rotate { to { transform:rotate(360deg) } }
@media (prefers-reduced-motion: reduce) { .spin { animation:none } }
@media (max-width:480px) { .welcome { right:10px; bottom:10px; width:calc(100vw - 20px); max-height:calc(100dvh - 20px); padding:16px; } }
</style>
