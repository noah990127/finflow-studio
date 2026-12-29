<script setup lang="ts">
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { Bell } from 'lucide-vue-next'
import { get, post } from './api'
import { dateTime } from './labels'
import { message } from './formSupport'
import type { DesktopDevice } from './welink'

type Settings = {
  enabled: boolean; supported: boolean; version: number
  lastPollAt?: string; lastReceiptAt?: string; lastOutcome?: 'SHOWN' | 'FAILED'; lastKind?: 'TEST' | 'WORK'
}
const props = defineProps<{ tenant: string; device: DesktopDevice }>()
const route = '/devices/' + encodeURIComponent(props.device.id) + '/notifications'
const state = shallowRef<Settings>()
const issue = ref('')
const busy = ref(false)
const waiting = ref(false)
const status = computed(() => state.value?.enabled ? '已开启' : state.value ? '未开启' : issue.value ? '待检查' : '正在读取')
let seq = 0
let release: ReturnType<typeof setTimeout>

async function refresh() {
  if (busy.value || document.hidden) return
  const current = ++seq
  try {
    const data = await get<Settings>(props.tenant, route)
    if (seq !== current) return
    state.value = data
    issue.value = ''
    if (!data.enabled) waiting.value = false
  } catch (e) {
    if (seq !== current) return
    state.value = undefined
    issue.value = message(e)
  }
}
// The parent replaces the device snapshot after a visible refresh. No extra timer
// is needed for hidden pages, and the component is keyed by pairing.
watch(() => props.device, refresh, { immediate: true })
onBeforeUnmount(() => { seq++; clearTimeout(release) })

async function change(test = false) {
  const previous = state.value
  if (!previous || busy.value || (test && (!previous.enabled || waiting.value))) return
  const current = ++seq
  const grant = { confirmed: true, version: previous.version, fingerprint: props.device.fingerprint }
  busy.value = true
  issue.value = ''
  try {
    if (test) {
      const result = await post<{ accepted: boolean }>(props.tenant, route + '/test', grant)
      if (current !== seq) return
      if (!result.accepted) throw new Error('测试未入队，请刷新后重试。')
      waiting.value = true
      clearTimeout(release)
      release = setTimeout(() => { waiting.value = false }, 60_000)
    } else {
      const data = await post<Settings>(props.tenant, route, { ...grant, enabled: !previous.enabled })
      if (current !== seq) return
      state.value = data
      waiting.value = false
    }
  } catch (e) {
    if (current !== seq) return
    // Unknown write outcome. Require a new version before another toggle.
    state.value = undefined
    issue.value = message(e)
  } finally {
    if (current === seq) busy.value = false
  }
}
</script>

<template>
  <section class="reminders ux-surface" aria-label="桌面提醒" :aria-busy="busy">
    <header>
      <Bell :size="16" aria-hidden="true"/>
      <h3 class="ux-section-title">桌面提醒</h3>
      <span class="ux-caption" role="status">{{ status }}</span>
      <button v-if="state && (state.supported || state.enabled)" type="button" class="tf-btn" :disabled="busy"
              @click="change()">{{ state.enabled ? '关闭桌面提醒' : '开启桌面提醒' }}</button>
    </header>
    <p>关掉网页后也能收到个人起草、AI 成果、评审、共编邀请和本人各组织的待办提醒。锁屏时也可能显示，通知只提示返回工作台。</p>
    <p v-if="state && !state.supported" class="ux-caption">还未收到新版助手连接。请更新并启动这台电脑上的标准助手，等待约半分钟。</p>
    <template v-if="state?.enabled">
      <div class="actions">
        <button type="button" class="tf-link" :disabled="busy || waiting || !device.online" @click="change(true)">发送测试提醒</button>
        <span v-if="waiting" role="status" class="ux-caption">请查看系统通知，一分钟后可重试。</span>
        <span v-else-if="!device.online" class="ux-caption">电脑离线，连接后补收仍有效的提醒。</span>
        <span v-else-if="state.lastPollAt" class="ux-caption">最近检查 {{ dateTime(state.lastPollAt) }}</span>
      </div>
      <p v-if="state.lastOutcome && state.lastReceiptAt" class="ux-caption">
        {{ state.lastKind === 'TEST' ? '最近测试' : '最近提醒' }} · {{ dateTime(state.lastReceiptAt) }} ·
        {{ state.lastOutcome === 'SHOWN' ? '已送交系统，不代表已读' : '未送交系统，请检查助手和系统通知权限' }}
      </p>
      <p class="ux-caption">保持助手在后台运行，并允许系统显示通知。多台电脑需分别开启。</p>
    </template>
    <div v-if="issue" class="actions">
      <p class="tf-error" role="alert">无法确认桌面提醒状态。{{ issue }}</p>
      <button type="button" class="tf-link" @click="refresh">重新读取提醒状态</button>
    </div>
  </section>
</template>

<style scoped>
.reminders { min-width:0; display:grid; gap:8px; padding:16px; border:1px solid var(--line); border-radius:8px; overflow-wrap:anywhere }
header,.actions { display:flex; align-items:center; flex-wrap:wrap; gap:6px }
header button { margin-inline-start:auto }
p { margin:0 }
</style>
