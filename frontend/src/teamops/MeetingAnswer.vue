<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, shallowRef } from 'vue'
import { get, write } from './api'
import { canUse, desktopPreferenceKey, pending, selectedDesktop, stateNames, type DesktopState, type DesktopJob } from './welink'
import type { AgendaEntry, MeetingResult } from './types'
import { agendaItems } from './assistantQuery'

const props = defineProps<{ tenant: string; actor: string; result: MeetingResult; live: boolean }>()
const emit = defineEmits<{ device: []; meetings: [] }>()
const local = shallowRef<AgendaEntry[]>([])
const status = ref('')
const busy = ref(false)
const rows = computed(() => agendaItems(props.result, local.value))
const clock = computed(() => new Intl.DateTimeFormat('zh-CN', { timeZone: props.result.zone, month:'2-digit',day:'2-digit',hour:'2-digit',minute:'2-digit',hourCycle:'h23' }))
const time = (start:string) => clock.value.format(new Date(start))
let closed = false
let expire: ReturnType<typeof setTimeout> | undefined
let lastJob = ''
onBeforeUnmount(() => { closed = true; clearTimeout(expire) })

async function readDesktop() {
  if (busy.value || closed || !props.result.deviceDay) return
  busy.value = true
  status.value = '正在核对本人选择的电脑…'
  local.value = []
  clearTimeout(expire)
  const day = props.result.deviceDay
  try {
    const key = await desktopPreferenceKey(props.tenant, props.actor)
    const choice = key && localStorage.getItem(key)
    if (!choice) { status.value = '如需查询 WeLink，请先在助手中选定本人的电脑。'; return }
    const panel = await get<DesktopState>(props.tenant, '/devices')
    const device = selectedDesktop(panel.devices, choice)
    if (!device || !(device.meetingSource === 'CLI' || device.meetingSource === 'EXPORT') || !canUse(device,'LIST')) {
      status.value = '请在 WeLink 助手中核对所选设备和查询授权。'; return
    }
    if (!device.online) { status.value = '所选电脑离线，暂时无法核对 WeLink。'; return }
    if (closed || localStorage.getItem(key) !== choice) return
    const origin = device.meetingSource === 'CLI' ? 'WeLink' : '本机导出'
    const path = '/devices/' + encodeURIComponent(device.id) + '/jobs'
    const queued = panel.jobs.find(j => j.deviceId === device.id && j.kind === 'LIST' && j.date === day && pending(j))
    status.value = '正在查询 ' + day + ' 的' + origin + '会议…'
    const id = queued?.id || (await write<{id:string}>(props.tenant,path,{ kind:'LIST',date:day,confirmed:true })).id
    lastJob = id
    for (let i = 0; i < 14 && !closed; i++) {
      await new Promise(resolve => setTimeout(resolve, Math.min(2400, 450 + i*260)))
      if (closed) return
      const reply = await get<{ state: DesktopJob['state']; items: AgendaEntry[] }>(props.tenant,path+'/'+encodeURIComponent(id)+'/listing')
      if (closed || id !== lastJob) return
      if (localStorage.getItem(key) !== choice) { status.value = '所选电脑已切换，请重新查询。'; return }
      if (reply.state === 'QUEUED' || reply.state === 'RUNNING') continue
      if (reply.state !== 'SUCCEEDED') { status.value = 'WeLink 查询' + stateNames[reply.state] + '，请检查助手。'; return }
      local.value = reply.items.map(item => ({ ...item, source:origin }))
      status.value = '已核对 ' + day + ' 的' + origin + '列表。仅有开始时间的会议按开始时间筛选。'
      expire = setTimeout(() => { local.value = []; status.value = '本次 WeLink 列表已过期，请重新查询。' }, 5*60_000)
      return
    }
    status.value = '电脑尚未返回列表，可在 WeLink 助手中查看进度。'
  } catch {
    status.value = '未能读取 WeLink，请核对电脑连接和本人授权后重试。'
  } finally { busy.value = false }
}
onMounted(() => { if (props.live) void readDesktop() })
</script>

<template>
  <div class="answer-list ux-surface">
    <p v-if="result.related" class="focus">{{ result.related }}</p>
    <strong>{{ result.label }}</strong>
    <ul v-if="rows.length">
      <li v-for="(item,index) in rows" :key="index">
        <div class="ux-caption">{{ time(item.start) }}<template v-if="item.end"> 至 {{ time(item.end) }}</template> · {{ item.source }}</div>
        <strong>{{ item.title }}</strong>
      </li>
    </ul>
    <p v-else-if="!busy">已查来源中未找到匹配的会议。</p>
    <p v-if="result.truncated">工作台仅列出前 50 条，请缩小日期范围。</p>
    <div class="ux-caption" role="status">{{ status }}</div>
    <div class="actions">
      <button type="button" @click="emit('meetings')">打开会议</button>
      <button v-if="result.deviceDay" type="button" :disabled="busy" @click="readDesktop">查 {{ result.deviceDay }} 的本机会议</button>
      <button v-if="result.deviceDay" type="button" @click="emit('device')">WeLink 助手</button>
    </div>
  </div>
</template>

<style scoped>
.focus { white-space:pre-wrap; }
.answer-list { overflow-wrap:anywhere; line-height:1.6; min-width:0; }
ul { padding:0; margin:8px 0; list-style:none; max-height:310px; overflow:auto; }
li { padding:8px 0; border-top:1px solid var(--line,#dce3ef); }
.actions { display:flex; flex-wrap:wrap; gap:0 14px; }
button { min-height:36px; background:none; border:0; padding:0; color:#2156b0; font:inherit; cursor:pointer; }
button:disabled { opacity:.6; }
</style>
