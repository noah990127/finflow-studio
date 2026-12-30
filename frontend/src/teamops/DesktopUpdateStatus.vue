<script setup lang="ts">
import { computed, ref, useId, watch, onBeforeUnmount } from 'vue'
import { post } from './api'
import { message } from './formSupport'
import { CheckCircle2, CircleAlert, RefreshCw } from 'lucide-vue-next'
import { dateTime } from './labels'
import type { DesktopDevice } from './welink'
import { updateRequest, updateRevision, updateView } from './desktopUpdate'

const props = defineProps<{ tenant: string; device: DesktopDevice; compact?: boolean }>()
const emit = defineEmits<{ refresh: [] }>()
const sending = ref(false)
const error = ref('')
const accepted = ref('')
const detailId = useId()
const revision = computed(() => updateRevision(props.device))
const rejected = ref('')
watch([revision, () => props.device.updateControl], () => {
  accepted.value = ''
  error.value = ''
})
const status = computed(() => props.device.update)
const now = ref(Date.now())
const ticker = setInterval(() => { if (!document.hidden) now.value = Date.now() }, 3000)
onBeforeUnmount(() => clearInterval(ticker))
const view = computed(() => updateView(props.device, now.value, rejected.value))

const install = computed(() => {
  const offer = status.value?.offer
  const displayed = revision.value
  return view.value.install && offer ? () => submit(displayed, offer) : undefined
})

async function submit(displayed: string, offer: string | null) {
  if (sending.value || accepted.value) return
  const request = updateRequest(props.device, displayed, offer, Date.now(), rejected.value)
  if (!request) {
    emit('refresh')
    return
  }
  sending.value = true
  error.value = ''
  try {
    const result = await post<{ accepted: boolean }>(props.tenant, request.path, request.body)
    if (!result.accepted) throw new Error('请求未被接受，请刷新后重试。')
    if (revision.value === displayed) {
      accepted.value = offer ? '已确认更新' : '已请求检查'
    }
  } catch (e) {
    if (revision.value === displayed) {
      if (offer) rejected.value = displayed
      error.value = message(e)
    }
  } finally {
    sending.value = false
    emit('refresh')
  }
}
</script>

<template>
  <section class="update ux-surface tf-form" :data-tone="view.tone" aria-label="桌面助手更新">
    <header role="status">
      <CheckCircle2 v-if="view.tone === 'ok'" :size="16"/>
      <CircleAlert v-else-if="view.tone === 'warning'" :size="16"/>
      <RefreshCw v-else :size="15" :class="{ spinning: view.updating }"/>
      <strong>{{ compact && view.notice === 'success' ? '更新成功' : view.label }}</strong>
      <strong v-if="view.progress !== null">{{ view.progress }}%</strong>
      <span v-if="status?.version || status?.targetVersion" class="version ux-caption">
        {{ status?.version }}<template v-if="status?.targetVersion">{{ status.version ? ' → ' : '目标 ' }}{{ status.targetVersion }}</template>
      </span>
    </header>
    <ol v-if="view.step >= 0 && !compact" class="stages" aria-label="更新阶段">
      <li v-for="(name, index) in view.stages" :key="name" :aria-current="index === view.step ? 'step' : undefined"
        :class="{ done: index < view.step }">{{ name }}</li>
    </ol>
    <progress v-if="view.progress !== null" :value="view.progress" max="100" aria-label="安装包下载进度"/>
    <div class="sample" v-if="view.transfer">
      <span v-if="view.transfer.amount">{{ view.transfer.amount }}</span>
      <strong>{{ view.transfer.estimate }}</strong>
    </div>
    <p :id="detailId" v-if="view.detail && !(compact && view.notice === 'success')">{{ view.detail }}</p>
    <div v-if="view.recovering && status" class="controls">
      <button type="button" class="tf-btn" @click="emit('refresh')">刷新连接状态</button>
      <span class="ux-caption">最后上报 {{ dateTime(status.reportedAt) }}</span>
    </div>
    <footer class="ux-caption" v-if="status && !view.recovering && !compact">
      <span v-if="view.elapsed">{{ view.elapsed }}</span>
      <span v-if="view.updating || !status.checkedAt">最近上报 {{ new Date(status.reportedAt).toLocaleTimeString() }}</span>
      <span v-if="status.checkedAt && !view.updating">最近检查 {{ dateTime(status.checkedAt) }}</span>
      <span v-if="view.nextCheck">{{ view.nextCheck }}</span>
      <span v-if="status.updatedAt">上次更新成功 {{ dateTime(status.updatedAt) }} · {{ status.updatedVersion }}</span>
    </footer>
    <div v-if="!view.recovering && (!compact || install || (view.notice === 'failure' && view.retry))" class="controls">
      <button v-if="install" :key="revision" type="button" class="tf-btn primary"
        :aria-describedby="detailId" :disabled="sending || !!accepted || !view.enabled" @click="install">
        {{ sending ? '正在发送请求…' : accepted || view.action }}
      </button>
      <button v-else type="button" class="tf-btn" :disabled="sending || !!accepted || !view.enabled" @click="submit(revision, null)">
        {{ sending ? '正在发送请求…' : accepted || view.action }}
      </button>
      <span v-if="error" role="alert">{{ error }}</span>
      <span v-else-if="view.hint">{{ view.hint }}</span>
    </div>
  </section>
</template>

<style scoped>
.update { display:grid; min-width:0; gap:8px; background:var(--surface-subtle); border-radius:10px; padding:16px; overflow-wrap:anywhere }
header,footer,.controls { min-width:0; display:flex; align-items:center; flex-wrap:wrap; gap:4px 8px }
.controls [role=alert] { color:#a92c22 }
.update strong { color:inherit; font-size:var(--font-body) }
.version { margin-left:auto; font-variant-numeric:tabular-nums }
p,footer { margin:0; color:#52627a }
footer { column-gap:14px }
.sample { display:flex; justify-content:space-between; flex-wrap:wrap; column-gap:8px; font-variant-numeric:tabular-nums }
.sample strong { font-size:13px }
.stages { display:grid; grid-template-columns:repeat(5,minmax(0,1fr)); margin:4px 0; padding:0; gap:3px; list-style:none; font-size:var(--font-caption); color:#546984 }
.stages li { text-align:center; padding-top:4px; border-top:3px solid #c7d5e7 }
.stages .done { border-color:#288267 }
.stages [aria-current] { color:#124caa; border-color:#2465d0; font-weight:600 }
progress { width:100%; height:8px; accent-color:#215fc8 }
[data-tone=available],[data-tone=active] { color:#195cc3; background:#edf4ff }
[data-tone=ok] { color:#126c53; background:#eff9f5 }
[data-tone=warning] { color:#955100; background:#fff5e6 }
@media (prefers-reduced-motion:no-preference) { .spinning { animation:turn 1.8s linear infinite } }
@keyframes turn { to { transform:rotate(360deg) } }
</style>
