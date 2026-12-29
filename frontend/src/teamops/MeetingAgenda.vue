<script setup lang="ts">
import { computed, ref, shallowRef, useId, watch } from 'vue'
import { CalendarClock, ChevronRight, FilePenLine, Link2 } from 'lucide-vue-next'
import { hostedDrafts, mailLabel, type Agenda, type MailCheck } from './todayFocus'
import { get, post } from './api'
import { message, timeZone } from './formSupport'
import { dateTime } from './labels'
import type { CalendarEvent } from './connectors'
import type { Directory } from './types'
import MeetingPrep from './MeetingPrep.vue'
import CalendarBindingDialog from './CalendarBindingDialog.vue'



const props = defineProps<{ tenant: string; directory: Directory; outlook: boolean; welink: boolean; active: string; revision: number }>()
defineEmits<{ open: [meetingId: string]; task: [id: string] }>()
const brief = ref<{ event: string; project: string }>()
const agenda = shallowRef<Agenda>()
const error = ref('')
const retry = ref(0)
const metaId = useId()
const allDrafts = ref(false)
const allEvents = ref(false)
const drafts = computed(() => hostedDrafts(agenda.value))
const checks = computed(() => props.outlook ? agenda.value?.mailChecks ?? [] : [])
const skipping = ref(false)
async function skip(row:MailCheck){
  if(skipping.value || row.state==='UNCERTAIN') return
  skipping.value=true
  try {
    await post(props.tenant,'/agenda/'+encodeURIComponent(row.meetingId)+'/skip-mail',{version:row.version})
    retry.value++
  } catch(e) { error.value=message(e) }
  finally { skipping.value=false }
}
const upcoming = computed(() => props.outlook ? agenda.value?.upcoming ?? [] : [])
const selected = shallowRef<CalendarEvent>()
const current = computed(() => upcoming.value.find(event => event.externalId === selected.value?.externalId))
const projects = computed(() => {
  const managed = new Set(props.directory.managedProjects)
  return props.directory.projects.filter(p => managed.has(p.id)).map(p => ({ value: p.id, label: p.name }))
})
function projectLabel(event: CalendarEvent) {
  const project = projects.value.find(p => p.value === event.projectId)?.label || '原项目'
  return event.binding ? (event.binding === 'SERIES' ? '整个周期' : '仅本次') + ' · ' + project : '关联项目'
}
const local = new Intl.DateTimeFormat('zh-CN', {
  year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hour12: false,
})

watch([() => props.tenant, () => props.revision, retry], async ([tenant], previous, invalidate) => {
  let stale = false
  invalidate(() => { stale = true })
  if (tenant !== previous[0]) {
    agenda.value = undefined
    selected.value = undefined
    allDrafts.value = allEvents.value = false
  }
  error.value = ''
  try {
    const result = await get<Agenda>(tenant, '/agenda')
    if (!stale) agenda.value = result
  } catch (e) {
    if (stale) return
    agenda.value = undefined
    error.value = message(e)
  }
}, { immediate: true })
</script>

<template>
  <div v-if="error || drafts.length || upcoming.length || checks.length" class="meeting-agenda ux-surface">
    <p v-if="error" class="tf-error" role="alert">未能读取会议安排。{{ error }}
      <button type="button" class="tf-link" @click="retry++">重试</button>
    </p>
    <section v-if="drafts.length" aria-label="WeLink 草稿">
      <div class="tf-row tf-between">
        <h3 class="tf-row ux-section-title"><FilePenLine :size="14" />WeLink 草稿 · {{ drafts.length }}</h3>
        <button v-if="drafts.length > 1" type="button" class="tf-link" :aria-expanded="allDrafts"
          @click="allDrafts = !allDrafts">{{ allDrafts ? '收起' : '展开所有草稿' }}</button>
      </div>
      <div class="agenda-items">
        <button v-for="(m, index) in allDrafts ? drafts : drafts.slice(0, 1)" :key="m.meetingId" type="button"
          :aria-label="'打开 WeLink 草稿 ' + m.title"
          :aria-describedby="metaId + index" :aria-current="active === m.meetingId" @click="$emit('open', m.meetingId)">
          <span class="item-title" :title="m.title">{{ m.title }}</span>
          <span :id="metaId + index" class="tf-row ux-caption import-meta">
            <time :datetime="m.heldAt">{{ dateTime(m.heldAt) }}</time>
            <span>纪要仅自己可见</span>
            <span v-if="(m.assignedCount ?? 0) > 0" class="tf-chip done">已派 {{ m.assignedCount }} 项</span>
          </span>
          <ChevronRight :size="16" />
        </button>
      </div>
    </section>
    <section v-if="checks.length" aria-label="会后邮件">
      <details :open="checks[0].state==='UNCERTAIN'">
        <summary>纪要邮件 · {{checks.length}}{{checks.length===50?'+':''}}</summary>
        <p class="ux-caption">近 30 天的邮件建议和待对账记录。打开纪要核对收件人、正文和实际回执。</p>
        <div class="agenda-items">
          <div v-for="m in checks" :key="m.meetingId">
            <button type="button" class="tf-link" @click="$emit('open',m.meetingId)">{{m.title}} · 第 {{m.version}} 版</button>
            <div class="tf-row ux-caption">{{mailLabel[m.state]}}
              <button v-if="m.state!=='UNCERTAIN'" :disabled="skipping" type="button" class="tf-link" @click="skip(m)">本版不再提醒</button>
            </div>
          </div>
        </div>
      </details>
    </section>
    <section v-if="upcoming.length" aria-label="Outlook 日程">
      <div class="tf-row tf-between">
        <h3 class="tf-row ux-section-title"><CalendarClock :size="14" />Outlook 日程 · {{ upcoming.length }}</h3>
        <button v-if="upcoming.length > 1" type="button" class="tf-link" :aria-expanded="allEvents"
          @click="allEvents = !allEvents">{{ allEvents ? '收起' : '展开所有日程' }}</button>
      </div>
      <div class="agenda-items">
        <div v-for="(event, index) in allEvents ? upcoming : upcoming.slice(0, 1)" :key="event.externalId">
          <span :id="metaId + 'title' + index" class="item-title" :title="event.title">{{ event.title }}</span>
          <span class="ux-caption" :title="timeZone">{{ local.formatRange(new Date(event.startsAt), new Date(event.endsAt)) }}<template
            v-if="event.timeZone !== timeZone"> · {{ timeZone }}</template></span>
          <div class="tf-row">
            <button v-if="event.version && (projects.length || event.binding)" type="button" class="tf-link binding-link"
              aria-label="关联项目" :aria-describedby="metaId + 'title' + index + ' ' + metaId + 'bound' + index"
              :title="projectLabel(event)" @click="selected = event">
              <Link2 :size="14" /><span :id="metaId + 'bound' + index">{{ projectLabel(event) }}</span>
            </button>
            <button v-if="event.projectId" type="button" class="tf-link"
              @click="brief = { event: event.externalId, project: event.projectId }">会前简报</button>
          </div>
        </div>
      </div>
    </section>
  </div>
  <MeetingPrep v-if="brief && directory.managedProjects.includes(brief.project)
    && upcoming.some(e => e.externalId === brief?.event && e.projectId === brief?.project)"
    :directory="directory" :project-id="brief.project" :revision="revision"
    @close="brief = undefined" @task="brief = undefined; $emit('task', $event)" />
  <CalendarBindingDialog v-if="selected" :tenant="tenant" :event="selected" :current="current" :projects="projects"
    @close="selected = undefined" @refresh="selected = undefined; retry++" />
</template>

<style scoped>
.meeting-agenda { padding: 10px; margin-bottom: 6px; background: var(--surface-subtle); border-radius: 8px; }
summary { cursor:pointer }
.agenda-items .tf-link { overflow-wrap:anywhere; white-space:normal; text-align:left }
section + section { border-top: 1px solid #e2eaf4; margin-top: 6px; padding-top: 10px; }
.meeting-agenda .ux-section-title { gap: 6px; }
.meeting-agenda :is(.tf-link, .tf-error) { font-size: var(--font-body); line-height: 1.5; }
.meeting-agenda button { min-height: 36px; }
.agenda-items { max-height: min(34vh, 310px); overflow: auto; margin-inline: -6px; }
.agenda-items > * { display: grid; grid-template-columns: minmax(0, 1fr); gap: 3px; padding: 6px; }
.agenda-items > button {
  grid-template-columns: minmax(0, 1fr) auto; width: 100%; border: 0; border-radius: 6px; background: none;
  color: #215fc8; font: inherit; text-align: left; outline-offset: -2px;
}
.agenda-items > button:hover, .agenda-items > button[aria-current="true"] { background: #e6efff; }
.agenda-items > button svg { grid-area: 1 / 2 / 3; align-self: center; }
.agenda-items .tf-row .binding-link { justify-self: start; min-width: 0; max-width: 100%; }
.binding-link span { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.agenda-items .ux-caption { font-variant-numeric: tabular-nums; }
.import-meta { gap: 4px 8px; overflow-wrap: anywhere; }
.item-title { display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden; overflow-wrap: anywhere; }
</style>
