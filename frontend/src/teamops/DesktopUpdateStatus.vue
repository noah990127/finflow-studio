<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { post } from './api'
import { message } from './formSupport'
import { CheckCircle2, CircleAlert, RefreshCw } from 'lucide-vue-next'
import { dateTime } from './labels'
import type { DesktopDevice } from './welink'
import { updateView } from './desktopUpdate'

const props = defineProps<{ tenant: string; device: DesktopDevice; compact?: boolean }>()
const emit = defineEmits<{ refresh: [] }>()
const sending = ref(false)
const error = ref('')
const accepted = ref(false)
watch(() => props.device, (device, previous) => {
  accepted.value = false
  if (device.id !== previous.id || device.updateControl !== previous.updateControl ||
      device.update?.reportedAt !== previous.update?.reportedAt) error.value = ''
})
const status = computed(() => props.device.update)
const view = computed(() => updateView(props.device))

async function check() {
  if (!view.value.enabled || sending.value || accepted.value) return
  const { id, fingerprint } = props.device
  sending.value = true
  error.value = ''
  try {
    const result = await post<{ accepted: boolean }>(props.tenant,
      '/devices/' + encodeURIComponent(id) + '/update/check', { confirmed: true, fingerprint })
    if (!result.accepted) throw new Error('未能发起检查，请重试。')
    if (props.device.id === id) accepted.value = true
  } catch (e) {
    if (props.device.id === id) error.value = message(e)
  } finally {
    sending.value = false
    emit('refresh')
  }
}
</script>

<template>
  <section class="update" :data-tone="view.tone" aria-label="桌面助手更新">
    <header role="status">
      <CheckCircle2 v-if="view.tone === 'ok'" :size="16"/>
      <CircleAlert v-else-if="view.tone === 'warning'" :size="16"/>
      <RefreshCw v-else :size="15" :class="{ spinning: view.updating }"/>
      <strong>{{ compact && view.notice === 'success' ? '更新成功' : view.label }}</strong>
      <strong v-if="view.progress !== null">{{ view.progress }}%</strong>
      <span v-if="status?.version || status?.targetVersion" class="version">
        {{ status?.version }}<template v-if="status?.targetVersion">{{ status.version ? ' → ' : '目标 ' }}{{ status.targetVersion }}</template>
      </span>
    </header>
    <progress v-if="view.progress !== null" :value="view.progress" max="100" aria-label="安装包下载进度"/>
    <p v-if="view.detail && !(compact && view.notice === 'success')">{{ view.detail }}</p>
    <footer v-if="status && !compact">
      <span v-if="status.checkedAt">最近检查 {{ dateTime(status.checkedAt) }}</span>
      <span v-else>最近上报 {{ dateTime(status.reportedAt) }}</span>
      <span v-if="status.updatedAt">上次更新成功 {{ dateTime(status.updatedAt) }} · {{ status.updatedVersion }}</span>
    </footer>
    <div v-if="!compact || (view.notice === 'failure' && view.retry)" class="controls">
      <button type="button" :disabled="sending || accepted || !view.enabled" @click="check">
        {{ sending ? '正在发送请求…' : accepted ? '已请求检查' : view.action }}
      </button>
      <span v-if="error" role="alert">{{ error }}</span>
      <span v-else-if="view.hint">{{ view.hint }}</span>
    </div>
  </section>
</template>

<style scoped>
.update { display:grid; min-width:0; gap:6px; background:#f3f6fa; border-radius:10px; padding:11px 13px; color:#475971; font-size:13px; line-height:1.5; overflow-wrap:anywhere }
header,footer,.controls { display:flex; align-items:center; flex-wrap:wrap; gap:4px 8px }
.controls { font-size:12px; margin-top:2px }
.controls button { cursor:pointer; color:#195bb8; background:white; border:1px solid #b4c8e4; padding:6px 10px; font-size:13px; border-radius:7px }
.controls button:hover:enabled { background:#e4efff }
.controls button:disabled { color:#68768a; cursor:default; border-color:#d6deeb }
.controls [role=alert] { color:#a92c22 }
.update strong { color:inherit; font-size:14px }
.version { margin-left:auto; font-variant-numeric:tabular-nums }
p,footer { margin:0; color:#52627a }
footer { font-size:12px; column-gap:14px }
progress { width:100%; height:6px; accent-color:#215fc8 }
[data-tone=active] { color:#195cc3; background:#edf4ff }
[data-tone=ok] { color:#126c53; background:#eff9f5 }
[data-tone=warning] { color:#955100; background:#fff5e6 }
@media (prefers-reduced-motion:no-preference) { .spinning { animation:turn 1.8s linear infinite } }
@keyframes turn { to { transform:rotate(360deg) } }
</style>
