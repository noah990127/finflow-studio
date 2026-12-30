<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { X } from 'lucide-vue-next'
import { get } from './api'
import DesktopUpdateStatus from './DesktopUpdateStatus.vue'
import { desktopChoice, desktopPreferenceKey, selectedDesktop, type DesktopDevice } from './welink'
import { personalDesktop } from './desktopScopes'
import { useDesktopUpdates } from './desktopUpdateTracker'
import { updateView } from './desktopUpdate'

// Follow only the signed-in employee's server-verified, exact device choice.
// This watcher does not connect to localhost, pair a computer or select a new one.
const props = defineProps<{ actor: string; matched?: DesktopDevice; visible: boolean }>()
const emit = defineEmits<{ refreshed: [device: DesktopDevice]; unavailable: [] }>()
const { observed, panel } = useDesktopUpdates()
const device = shallowRef<DesktopDevice>()
const dismissed = ref('')
const interrupted = ref(false)
let failures = 0
let choice = ''
let preference = ''
let generation = 0
let closed = false
let timer: ReturnType<typeof setTimeout>
let hideTimer: ReturnType<typeof setTimeout>
const key = computed(() => 'studio:desktop-update:' + device.value?.id)
const event = computed(() => {
  if (!props.visible || panel.value) return ''
  if (interrupted.value) return 'interrupted'
  if (!device.value) return ''
  const kind = updateView(device.value).notice
  const update = device.value.update
  if (!kind || !update) return ''
  return kind + ':' + device.value.id + ':' + (kind === 'active' ? '' :
    kind === 'available' ? update.offer : kind === 'success' ? update.updatedAt : update.reportedAt)
})
function dismiss() {
  dismissed.value = event.value
  if (device.value && event.value && !event.value.startsWith('active:')) {
    try { localStorage.setItem(key.value, event.value) } catch { /* Keep dismissal in this tab. */ }
  }
}
watch(event, value => {
  clearTimeout(hideTimer)
  if (!value) { dismissed.value = ''; return }
  if (value.startsWith('active:') || value === 'interrupted') return
  try { dismissed.value = localStorage.getItem(key.value) ?? '' } catch { /* Optional. */ }
  if (value.startsWith('available:') || value.startsWith('recovering:')) return
  hideTimer = setTimeout(dismiss, value.startsWith('success:') ? 9000 : 18000)
})

function setDevice(item?: DesktopDevice) {
  device.value = item
  observed.value = { actor: props.actor, device: item }
}
function schedule() {
  clearTimeout(timer)
  if (closed || document.hidden || panel.value || !choice) return
  const item = device.value
  const view = item && updateView(item)
  const active = view?.updating || item?.updateControl === 'COOLDOWN'
  const idle = item?.online && (item.update || item.runtimeMode === 'LOGIN') ? 12000 + Math.random() * 4000 : 55000 + Math.random() * 15000
  const delay = failures ? Math.min(30000, 1500 * 2 ** failures) + Math.random() * 1000
    : active ? 2000 : view?.recovering ? 5000 : idle
  timer = setTimeout(refresh, delay)
}
function loseSelection() {
  follow()
  emit('unavailable')
}
async function refresh() {
  clearTimeout(timer)
  const current = ++generation
  if (closed || document.hidden || panel.value || !choice) return
  try {
    const items = await get<DesktopDevice[]>(personalDesktop, '/devices/summary')
    if (current !== generation) return
    const item = selectedDesktop(items, choice)
    if (!item) return loseSelection()
    failures = 0
    interrupted.value = false
    setDevice(item)
    emit('refreshed', item)
  } catch (error) {
    if (current !== generation) return
    if ([401, 403, 404].includes((error as {status?: number}).status ?? 0)) return loseSelection()
    // Keep only the exact expected identity, never an actionable stale offer
    // or progress sample. Recovery consists solely of GETs to the inventory.
    failures = Math.min(failures + 1, 5)
    interrupted.value ||= !!device.value && !!updateView(device.value).notice && event.value !== dismissed.value
    setDevice()
  }
  schedule()
}
function follow(item?: DesktopDevice) {
  ++generation
  failures = 0
  interrupted.value = false
  choice = item?.state === 'ACTIVE' ? desktopChoice(item) : ''
  setDevice(choice ? item : undefined)
  schedule()
}
// The open panel already polls authoritative inventory. Never double-poll or
// replace a pending pairing with another computer from storage.
watch(panel, current => {
  if (current?.actor === props.actor) follow(current.device)
  else if (!current) schedule()
}, { immediate: true })
watch(() => props.matched, item => { if (!panel.value && item) follow(item) })
function restore() {
  if (panel.value || !preference || closed) return
  try {
    const stored = localStorage.getItem(preference) ?? ''
    if (stored === choice) return
    follow()
    choice = stored
    void refresh()
  } catch { /* An explicitly selected computer can still be tracked in this tab. */ }
}
function storage(event: StorageEvent) {
  if (event.key === preference || event.key === null) restore()
}
defineExpose({ refresh })
onMounted(async () => {
  document.addEventListener('visibilitychange', refresh)
  window.addEventListener('online', refresh)
  window.addEventListener('storage', storage)
  preference = await desktopPreferenceKey(props.actor)
  if (!choice) restore()
})
onBeforeUnmount(() => {
  closed = true
  ++generation
  clearTimeout(timer)
  clearTimeout(hideTimer)
  if (observed.value?.actor === props.actor) observed.value = undefined
  document.removeEventListener('visibilitychange', refresh)
  window.removeEventListener('online', refresh)
  window.removeEventListener('storage', storage)
})
</script>

<template>
  <aside v-if="event && event !== dismissed" class="notice ux-surface tf-form" aria-label="桌面助手更新提示">
    <header>桌面助手<template v-if="device"> · {{ device.name }}</template>
      <button type="button" :aria-label="event.startsWith('available:') ? '稍后再更新' : '关闭更新提示'"
        title="关闭更新提示" @click="dismiss"><X :size="16"/></button>
    </header>
    <p v-if="interrupted" role="status">更新状态暂时不可用。网络恢复后会自动查询原设备，无需重新安装。</p>
    <DesktopUpdateStatus v-else-if="device" :key="device.id" :tenant="personalDesktop" :device="device" compact @refresh="refresh"/>
  </aside>
</template>

<style scoped>
.notice { position:fixed; right:16px; bottom:16px; z-index:1850; padding:10px; box-sizing:border-box;
  width:min(360px,calc(100vw - 32px)); max-height:calc(100dvh - 32px); overflow:auto; background:white; border:1px solid #dbe4ef; box-shadow:0 8px 30px #152c4a1f; border-radius:14px }
header { display:flex; align-items:center; justify-content:space-between; gap:10px; padding:0 2px 6px 8px; font-size:var(--font-body) }
button { display:grid; place-items:center; flex:none; width:36px; height:36px; border:0; border-radius:6px; background:transparent; color:#52627a; cursor:pointer }
button:hover { background:#eff4fa }
</style>
