<script setup lang="ts">
import { computed, inject, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { RefreshCw } from 'lucide-vue-next'
import { get, post, write } from './api'
import { agendaItems } from './assistantQuery'
import { desktopManagerKey, desktopSelection, personalDesktop } from './desktopScopes'
import { canUse, selectedDesktop, stateNames, type DesktopDevice, type DesktopJob } from './welink'
import type { AgendaEntry, MeetingResult } from './types'

const props = defineProps<{ actor: string; question?: string }>()
const openDesktop = inject(desktopManagerKey)!
type Schedule = { result: MeetingResult; days: string[] }
type ListReply = { state: DesktopJob['state']; items: { title: string; start: string }[] }
const day = ref('')
const query = ref(props.question || '今天的会议')
const calendar = shallowRef<Schedule>()
const local = shallowRef<AgendaEntry[]>([])
const rows = computed(() => calendar.value ? agendaItems(calendar.value.result, local.value) : [])
const busy = ref(false)
const status = ref('')
const issue = ref('')
const clock = computed(() => new Intl.DateTimeFormat('zh-CN', { timeZone: calendar.value?.result.zone,
  month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hourCycle: 'h23' }))

let epoch = 0
let key = ''
let choice = ''
let expire: ReturnType<typeof setTimeout> | undefined
function reset() {
  ++epoch
  clearTimeout(expire)
  busy.value = false
  calendar.value = undefined
  local.value = []
  status.value = issue.value = key = choice = ''
}
function stop(message: string) {
  reset()
  issue.value = message
}
function visibility() {
  // No background calendar queries and no private data left in hidden pages.
  if (document.hidden) stop('已暂停查询。点击刷新，重新核对日程和授权。')
}
function selectionChanged(e: StorageEvent) {
  if (!e.key || e.key === key && e.newValue !== choice) stop('所选电脑已变更，请刷新。')
}
function selected(token: number) {
  if (token !== epoch || document.hidden) return false
  try {
    if (key && choice && localStorage.getItem(key) === choice) return true
  } catch { /* Only an explicit selection is usable. */ }
  stop('无法核对所选电脑，请在桌面助手中重新选择。')
  return false
}

async function list(token: number, device: DesktopDevice, date: string, refresh: boolean) {
  if (!selected(token)) return
  const { id } = await write<{ id: string }>(personalDesktop, '/agenda/day', {
    confirmed: true, date, deviceId: device.id, fingerprint: device.fingerprint,
    grantVersion: device.grants!.version, refresh,
  })
  const path = '/devices/' + encodeURIComponent(device.id) + '/jobs/' + encodeURIComponent(id) + '/listing'
  for (let attempt = 0; attempt < 17; attempt++) {
    if (attempt) await new Promise(resolve => setTimeout(resolve, Math.min(2300, 260 + attempt * 220)))
    if (!selected(token)) return
    const reply = await get<ListReply>(personalDesktop, path)
    if (!selected(token)) return
    if (reply.state === 'QUEUED' || reply.state === 'RUNNING') continue
    if (reply.state !== 'SUCCEEDED') throw new Error('本机查询' + stateNames[reply.state] + '，请核对登录状态后刷新。')
    const source = device.meetingSource === 'CLI' ? 'WeLink' : '本机导出'
    return reply.items.map(row => ({ title: row.title, start: row.start, source }))
  }
  throw new Error('本机尚未返回列表，请稍后刷新。')
}

async function read(q: string, refresh = false) {
  if (document.hidden) return
  reset()
  const token = epoch
  query.value = q
  busy.value = true
  status.value = '正在核对本人日程…'
  try {
    const answer = await post<Schedule>(personalDesktop, '/agenda', { q })
    if (token !== epoch) return
    calendar.value = answer
    day.value = answer.days[0]
    expire = setTimeout(() => stop('本次日程已过期，请刷新。'), 5 * 60_000)
    const panel = await get<DesktopDevice[]>(personalDesktop, '/devices/summary').catch(error => {
      if (error.status === 403) throw new Error('桌面助手不可用，当前只显示工作台日程。')
      throw error
    })
    if (token !== epoch) return
    const preference = await desktopSelection(props.actor, panel)
    if (token !== epoch) return
    key = preference.key
    choice = preference.choice
    const device = selectedDesktop(panel, choice)
    if (!device) throw new Error('如需查询 WeLink，请在桌面助手中连接并选定本人的电脑。')
    if (!device.grants?.meetings || !canUse(device, 'LIST') ||
        !['CLI', 'EXPORT'].includes(device.meetingSource ?? '')) throw new Error('请在桌面助手中核对会议来源并开启会议读取。')
    if (!device.online) throw new Error('所选电脑离线，恢复连接后请刷新。')
    // Read one day at a time. Do not enqueue seven jobs on every click,
    // keep asking after a failure, or query later days after finding "next".
    const source = device.meetingSource === 'CLI' ? 'WeLink' : '本机导出'
    for (const [index, date] of answer.days.entries()) {
      if (!selected(token)) return
      status.value = '正在查询 ' + date + ' 的' + source + '会议' +
        (answer.days.length > 1 ? '（' + (index + 1) + '/' + answer.days.length + '）' : '') + '…'
      const items = await list(token, device, date, refresh)
      if (token !== epoch || !items) return
      local.value = [...local.value, ...items]
      if (answer.result.next && rows.value.length && dayInZone(rows.value[0].start, answer.result.zone) <= date) break
    }
    if (!selected(token)) return
    status.value = source + ' · ' + device.name + ' · 仅本人可见'
  } catch (error) {
    if (token !== epoch) return
    status.value = ''
    if ([401, 403].includes((error as { status?: number }).status ?? 0)) {
      stop('账号或权限已变更，请核对登录和会议授权。')
    } else {
      issue.value = (error as Error).message || '无法读取日程，请重试。'
    }
  } finally {
    if (token === epoch) busy.value = false
  }
}
function dayInZone(value: string, zone: string) {
  return new Intl.DateTimeFormat('sv-SE', { timeZone: zone }).format(new Date(value))
}
function choose(event: Event) {
  const target = event.target as HTMLInputElement
  if (target.value && target.validity.valid) void read(target.value + '的会议')
  else target.value = day.value
}

watch(() => props.actor, () => stop('已切换账号，请重新查询。'), { flush: 'sync' })
onMounted(() => {
  document.addEventListener('visibilitychange', visibility)
  window.addEventListener('storage', selectionChanged)
  void read(query.value)
})
onBeforeUnmount(() => {
  reset()
  document.removeEventListener('visibilitychange', visibility)
  window.removeEventListener('storage', selectionChanged)
})
</script>

<template>
  <section class="private-calendar ux-surface" aria-label="个人日程">
    <div class="agenda-controls">
      <label>日期<input type="date" min="1970-01-01" max="9999-12-31" :value="day" @change="choose"/></label>
      <button type="button" @click="read('今天的会议')">今天</button>
      <button type="button" :disabled="busy" @click="read(query, true)"><RefreshCw :size="14" aria-hidden="true"/>刷新</button>
    </div>
    <h3 v-if="calendar" class="ux-section-title">{{ calendar.result.label }}</h3>
    <p v-if="status" class="ux-caption" role="status">{{ status }}</p>
    <p v-if="issue" role="alert">{{ issue }}</p>
    <ul v-if="rows.length">
      <li v-for="(item, index) in rows" :key="index">
        <p class="ux-caption"><time :datetime="item.start">{{ clock.format(new Date(item.start)) }}</time>
          <template v-if="item.end"> 至 {{ clock.format(new Date(item.end)) }}</template> · {{ item.source }}</p>
        <strong>{{ item.title }}</strong>
      </li>
    </ul>
    <p v-else-if="!busy && !issue && calendar">所选范围没有匹配的会议。</p>
    <p v-if="calendar?.result.truncated">部分工作台记录未展开，请缩小查询范围。</p>
    <div class="agenda-controls">
      <button type="button" @click="openDesktop()">桌面助手</button>
      <span v-if="calendar" class="ux-caption">{{ calendar.result.zone === 'Asia/Shanghai' ? '北京时间' : calendar.result.zone }} · 按会议开始时间筛选</span>
    </div>
  </section>
</template>

<style scoped>
.private-calendar { display:grid; min-width:0; grid-template-columns:minmax(0,1fr); gap:8px; overflow-wrap:anywhere; }
.agenda-controls, label, button { display:flex; flex-wrap:wrap; align-items:center; gap:8px; }
label { min-width:0; max-width:100%; }
input { min-width:0; max-width:100%; min-height:36px; border:1px solid var(--line); border-radius:6px; padding:3px 6px; }
button { min-height:36px; color:#2156b0; border:0; background:none; padding:0 4px; gap:4px; cursor:pointer; }
button:disabled { opacity:.6; cursor:default; }
p, ul { margin:0; }
[role=alert] { color:#8c4811; }
ul { padding:0; list-style:none; }
li { padding:10px 0; border-top:1px solid var(--line); }
li strong { display:block; margin-top:3px; }
</style>
