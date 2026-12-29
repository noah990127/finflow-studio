<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { request } from '../api/client'
import { post } from './api'
import { checkWeLink, type LinkState } from './desktopDiscovery'
import DesktopBusinessTeam from './DesktopBusinessTeam.vue'
import { personalDesktop, type DesktopScope } from './desktopScopes'
import type { DesktopDevice } from './welink'

const props = defineProps<{ device: DesktopDevice; actor: string; requested?: string; quiet: boolean; taskOnly?: DesktopScope }>()
const emit = defineEmits<{ reveal: []; finish: [] }>()
const linkLabels = {
  CHECKING: '正在检测本机 CLI…', READY: '已登录，工号一致', MISMATCH: '账号不一致，请在本机切换到本人账号',
  LOGIN_REQUIRED: '需要在本机扫码登录', CLI_MISSING: '未找到 CLI，请从公司软件中心安装后重新检测',
  LEGACY: '当前助手不支持登录检测，请升级企业版', UNAVAILABLE: '暂时无法核对，请检查本机助手和企业适配器',
}
const taskLabels = {
  CHECKING: '正在核对个人授权…', CONNECTED: '本人授权已验证', MISMATCH: '账号不一致，请切换到本人账号',
  LOGIN_REQUIRED: '需要在公司授权页完成绑定', DISABLED: '本组织未启用', UNMAPPED: '请联系管理员配置工号映射',
  UNAVAILABLE: '暂时无法核对，请检查企业桥接服务',
}
type TaskState = keyof typeof taskLabels
const link = ref<LinkState | 'CHECKING'>(props.taskOnly ? 'LEGACY' : 'CHECKING')
const task = ref<TaskState>('CHECKING')
const tenant = ref('')
const portals = ref<Record<string, string>>({})
const busy = computed(() => link.value === 'CHECKING' || task.value === 'CHECKING')
let show = !props.quiet
let gone = false
let linkTimer: ReturnType<typeof setTimeout>
let taskTimer: ReturnType<typeof setTimeout>
let doneTimer: ReturnType<typeof setTimeout>
let linkGeneration = 0
let taskGeneration = 0
const linkUntil = ref(0)
const taskUntil = ref(0)
const waiting = computed(() => !!(linkUntil.value || taskUntil.value))
function report() {
  if (gone || props.taskOnly || (show && !tenant.value)) return
  const issue = !['CHECKING', 'READY', 'LEGACY'].includes(link.value) ||
    ['LOGIN_REQUIRED', 'MISMATCH', 'UNAVAILABLE'].includes(task.value)
  if (issue && !show) { show = true; emit('reveal') }
  if (busy.value || waiting.value) return
  if (!show || (!issue && task.value !== 'UNMAPPED' && link.value !== 'LEGACY')) {
    doneTimer = setTimeout(() => emit('finish'), show ? 4500 : 0)
  }
}
function connect(which: 'link' | 'task') {
  clearTimeout(doneTimer)
  if (which === 'link') {
    linkUntil.value = Date.now() + 180000
    clearTimeout(linkTimer)
    linkTimer = setTimeout(readLink, 6000)
  } else {
    taskUntil.value = Date.now() + 180000
    clearTimeout(taskTimer)
    taskTimer = setTimeout(() => readTask(true), 6000)
  }
}
async function readLink() {
  const n = ++linkGeneration
  const next = await checkWeLink(props.device).catch(() => 'UNAVAILABLE' as const)
  if (gone || n !== linkGeneration) return
  link.value = next
  if (linkUntil.value) {
    if (Date.now() < linkUntil.value && ['LOGIN_REQUIRED', 'CLI_MISSING', 'MISMATCH'].includes(next)) linkTimer = setTimeout(readLink, 6000)
    else linkUntil.value = 0
  }
  report()
}
function changeTeam(team?: DesktopScope) {
  if (gone || (team && team.id === tenant.value)) return
  ++taskGeneration
  clearTimeout(taskTimer)
  clearTimeout(doneTimer)
  taskUntil.value = 0
  tenant.value = team?.id ?? ''
  task.value = team ? 'CHECKING' : 'DISABLED'
  if (team) void readTask()
  else report()
}
async function readTask(refresh = false, until = Date.now() + 40000) {
  if (!tenant.value || tenant.value === personalDesktop) return
  const n = ++taskGeneration
  let state: TaskState = 'UNAVAILABLE'
  try {
    const result = await post<{state: TaskState}>(tenant.value, '/devices/' + encodeURIComponent(props.device.id) + '/wetask-account', { refresh })
    if (Object.hasOwn(taskLabels, result.state)) state = result.state
  } catch { /* Keep the working desktop usable even if the bridge is offline. */ }
  if (gone || n !== taskGeneration) return
  if (state === 'CHECKING' && Date.now() >= until) state = 'UNAVAILABLE'
  task.value = state
  if (state === 'CHECKING') taskTimer = setTimeout(() => readTask(false, until), 2500)
  else if (taskUntil.value) {
    if (Date.now() < taskUntil.value && ['LOGIN_REQUIRED', 'MISMATCH'].includes(state)) {
      taskTimer = setTimeout(() => readTask(true), 8000)
    } else taskUntil.value = 0
  }
  report()
}
function refresh() {
  clearTimeout(taskTimer)
  clearTimeout(linkTimer)
  clearTimeout(doneTimer)
  linkUntil.value = taskUntil.value = 0
  if (!props.taskOnly) {
    link.value = 'CHECKING'
    void readLink()
  }
  if (tenant.value) task.value = 'CHECKING'
  void readTask(true)
}
onMounted(() => {
  void request<Record<string, string>>('/api/auth/company-portals').then(urls => {
    if (gone) return
    for (const name of ['wetask', 'welinkHelp']) {
      if (!urls[name]) continue
      const url = new URL(urls[name])
      if (url.protocol === 'https:' && !url.username && !url.password && !url.search && !url.hash) portals.value[name] = url.href
    }
  }).catch(() => {})
  if (props.taskOnly) changeTeam(props.taskOnly)
  else void readLink()
})
onBeforeUnmount(() => {
  gone = true
  clearTimeout(linkTimer)
  clearTimeout(taskTimer)
  clearTimeout(doneTimer)
})
</script>

<template>
  <section aria-label="工作账号" class="accounts">
    <template v-if="!taskOnly">
      <p role="status"><strong>WeLink</strong> · {{ linkLabels[link] }}</p>
      <a v-if="link === 'LOGIN_REQUIRED' && !linkUntil" class="tf-btn primary" href="databuddy-assistant://welink/" @click="connect('link')">在本机扫码登录</a>
      <a v-else-if="portals.welinkHelp && !['READY','CHECKING'].includes(link) && !linkUntil" class="tf-link"
         :href="portals.welinkHelp" target="_blank" rel="noopener noreferrer" @click="connect('link')">查看安装与登录说明</a>
      <DesktopBusinessTeam :actor="actor" :requested="requested" :disabled="waiting" @change="changeTeam"/>
    </template>
    <p v-if="tenant" role="status"><strong>WeTask</strong> · {{ taskLabels[task] }}</p>
    <template v-if="['LOGIN_REQUIRED', 'MISMATCH'].includes(task)">
      <a v-if="portals.wetask && !taskUntil" class="tf-btn primary" :href="portals.wetask" target="_blank" rel="noopener noreferrer"
         @click="connect('task')">打开 WeTask 授权页</a>
      <p v-else-if="!portals.wetask" class="ux-caption">请联系管理员配置公司 WeTask 授权入口。</p>
    </template>
    <p v-if="waiting" class="ux-caption">完成后自动复查，等待期间可继续使用工作台。</p>
    <button class="tf-link" type="button" :disabled="busy && !waiting" @click="refresh">重新检测账号</button>
  </section>
</template>

<style scoped>
.accounts { display: grid; gap: 10px; justify-items: start; overflow-wrap: anywhere; }
.accounts p { margin: 0; }
.accounts a, .accounts button { min-height: 36px; display: inline-flex; align-items: center; }
</style>
