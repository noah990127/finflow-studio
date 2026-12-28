<script setup lang="ts">
import { computed } from 'vue'
import { CheckCircle2, CircleAlert, RefreshCw } from 'lucide-vue-next'
import { dateTime } from './labels'
import type { DesktopDevice } from './welink'
import { updateView } from './desktopUpdate'

const props = defineProps<{ device: DesktopDevice; compact?: boolean }>()
const status = computed(() => props.device.update)
const view = computed(() => updateView(props.device))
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
  </section>
</template>

<style scoped>
.update { display:grid; min-width:0; gap:6px; background:#f3f6fa; border-radius:10px; padding:11px 13px; color:#475971; font-size:13px; line-height:1.5; overflow-wrap:anywhere }
header,footer { display:flex; align-items:center; flex-wrap:wrap; gap:4px 8px }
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
