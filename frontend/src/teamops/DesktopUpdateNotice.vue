<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { X } from 'lucide-vue-next'
import { get } from './api'
import DesktopUpdateStatus from './DesktopUpdateStatus.vue'
import { desktopChoice, selectedDesktop, type DesktopDevice } from './welink'
import { updateView } from './desktopUpdate'

// Only follow the exact desktop matched by the local connection check.
// Keep the lightweight summary independent of account detection and the job queue.
const props = defineProps<{ tenant: string; matched: DesktopDevice; visible: boolean }>()
const emit = defineEmits<{ refreshed: [device: DesktopDevice] }>()
const tenant = props.tenant
const choice = desktopChoice(props.matched)
const device = shallowRef<DesktopDevice | undefined>(props.matched)
const key = 'studio:desktop-update:' + tenant + ':' + props.matched.id
const dismissed = ref('')
let generation = 0
let timer: ReturnType<typeof setTimeout>
let hideTimer: ReturnType<typeof setTimeout>
const event = computed(() => {
  if (!device.value || !props.visible) return ''
  const kind = updateView(device.value).notice
  const update = device.value.update
  if (!kind || !update) return ''
  if (kind === 'active') return 'active'
  return kind + ':' + (kind === 'success' ? update.updatedAt : update.reportedAt)
})
function dismiss() {
  dismissed.value = event.value
  if (event.value && event.value !== 'active') {
    try { localStorage.setItem(key, event.value) } catch { /* Keep dismissal in this tab. */ }
  }
}
watch(event, value => {
  clearTimeout(hideTimer)
  if (value !== 'active' && dismissed.value === 'active') dismissed.value = ''
  if (!value || value === 'active') return
  try { dismissed.value = localStorage.getItem(key) ?? '' } catch { /* Optional. */ }
  hideTimer = setTimeout(dismiss, value.startsWith('success:') ? 9000 : 18000)
}, { immediate: true })

function schedule() {
  if (document.hidden) return
  const active = device.value && (updateView(device.value).updating || device.value.updateControl === 'COOLDOWN')
  timer = setTimeout(refresh, active ? 3500 : 55000 + Math.random() * 15000)
}
async function refresh() {
  clearTimeout(timer)
  const current = ++generation
  if (document.hidden) return
  try {
    const items = await get<DesktopDevice[]>(tenant, '/devices/summary')
    if (current !== generation) return
    device.value = selectedDesktop(items, choice)
    if (!device.value) return
    emit('refreshed', device.value)
  } catch (error) {
    if (current !== generation) return
    device.value = undefined
    if ([401, 403, 404].includes((error as {status?: number}).status ?? 0)) return
  }
  schedule()
}
defineExpose({ refresh })
onMounted(() => {
  document.addEventListener('visibilitychange', refresh)
  schedule()
})
onBeforeUnmount(() => {
  ++generation
  clearTimeout(timer)
  clearTimeout(hideTimer)
  document.removeEventListener('visibilitychange', refresh)
})
</script>

<template>
  <aside v-if="device && event && event !== dismissed" class="notice tf-form" aria-label="桌面助手更新提示">
    <header>桌面助手 · {{ device.name }}
      <button type="button" aria-label="关闭更新提示" @click="dismiss"><X :size="16"/></button>
    </header>
    <DesktopUpdateStatus :tenant="tenant" :device="device" compact @refresh="refresh"/>
  </aside>
</template>

<style scoped>
.notice { position:fixed; right:16px; bottom:16px; z-index:1850; padding:10px; box-sizing:border-box;
  width:min(340px,calc(100vw - 32px)); background:white; border:1px solid #dbe4ef; box-shadow:0 8px 30px #152c4a1f; border-radius:14px }
header { display:flex; align-items:center; justify-content:space-between; gap:10px; padding:0 2px 6px 8px; font-size:13px }
button { display:grid; place-items:center; flex:none; width:28px; height:28px; border:0; border-radius:6px; background:transparent; color:#52627a; cursor:pointer }
button:hover { background:#eff4fa }
</style>
