<script setup lang="ts">
import { computed, ref, shallowRef, watch } from 'vue'
import { ArrowLeft, Mic2, Plus, Settings2 } from 'lucide-vue-next'
import { message } from './formSupport'
import { meetingApi, type Meeting, type MeetingSummary } from './meetingApi'
import { dateTime, namesOf } from './labels'
import type { Directory } from './types'
import TeamPager from './TeamPager.vue'
import MeetingCapture from './MeetingCapture.vue'
import RecordingQueue from './RecordingQueue.vue'
import MeetingRecord from './MeetingRecord.vue'
import MeetingAgenda from './MeetingAgenda.vue'
import MeetingRuleDialog from './MeetingRuleDialog.vue'
import { useConnectors } from './useConnectors'
import './forms.css'

const props = defineProps<{ tenant: string; directory: Directory; actor: string; meetingId?: string; revision: number }>()
const emit = defineEmits<{ changed: []; open: [id: string]; saved: [id: string] }>()
const names = computed(() => namesOf(props.directory))
const { connectors, connectorError, retryConnectors } = useConnectors(() => props.directory)
const canCreate = computed(() => ['ADMIN', 'LEADER'].includes(props.directory.tenant.role)
  || !!(props.directory.managedProjects.length || props.directory.managedUnits.length))
const configure = ref(false)
const page = ref(1)
const records = shallowRef<MeetingSummary[]>([])
const total = ref(0)
const loading = ref(true)
const failure = ref('')
const capturing = ref(false)
defineExpose({ capture() { if (canCreate.value) capturing.value = true } })
const submitted = ref('')
function queued(id: string) {
  submitted.value = id
  capturing.value = false
  page.value = 1
  emit('changed')
}
const active = ref(props.meetingId || '')
const record = shallowRef<Meeting>()
const recordError = ref('')
let listGeneration = 0, detailGeneration = 0
async function load() {
  const marker = ++listGeneration
  try {
    const result = await meetingApi.list(props.tenant, page.value)
    if (marker !== listGeneration) return
    total.value = result.total
    records.value = result.items
    failure.value = ''
    if (!active.value && result.items.length && window.matchMedia('(min-width: 861px)').matches) active.value = result.items[0].id
  } catch (e) {
    if (marker === listGeneration) { failure.value = message(e); records.value = [] }
  } finally {
    if (marker === listGeneration) loading.value = false
  }
}

async function read() {
  const marker = ++detailGeneration
  if (record.value?.id !== active.value) record.value = undefined
  recordError.value = ''
  if (!active.value) return
  try {
    const result = await meetingApi.detail(props.tenant, active.value)
    if (marker === detailGeneration) record.value = result
  } catch (e) {
    if (marker === detailGeneration) { record.value = undefined; recordError.value = message(e) }
  }
}

function changed(meeting: Meeting) {
  detailGeneration++
  if (capturing.value) page.value = 1
  capturing.value = false
  record.value = meeting
  active.value = meeting.id
  recordError.value = ''
  emit('changed')
}
watch(() => props.meetingId, id => { active.value = id || '' })
watch([page, () => props.revision], load, { immediate: true })
watch([active, () => props.revision], read, { immediate: true })
</script>

<template>
  <div class="tf-form tf-stack">
    <div v-if="failure" class="tf-error tf-row" role="alert">{{ failure }}<button class="tf-link" @click="load">重试</button></div>
    <RecordingQueue v-if="canCreate" :key="tenant + ':' + actor" :tenant="tenant" :revision="revision"
      :submitted="submitted" @refresh="load" />
    <div class="meeting-layout" :class="{selected: active}">
      <aside class="meeting-list team-box">
        <div class="tf-row tf-between">
          <strong>会议记录 · {{ total }}</strong>
          <div v-if="canCreate" class="tf-buttons">
            <button v-if="connectors?.welink" class="team-icon" title="会后自动派单" aria-label="会后自动派单"
              @click="configure = true"><Settings2 :size="17" /></button>
            <button class="tf-btn primary" @click="capturing = true"><Plus :size="15" />整理会议</button>
          </div>
        </div>
        <button v-if="connectorError" class="tf-link" @click="retryConnectors">重新读取会议服务</button>
        <MeetingAgenda v-if="connectors?.welink || connectors?.outlook" :tenant="tenant" :directory="directory" :outlook="connectors.outlook"
          :welink="connectors.welink" :active="active" :revision="revision" @open="active = $event" @task="emit('open', $event)" />
        <p v-if="loading" class="tf-meta" role="status">正在加载…</p>
        <p v-else-if="!records.length && !failure" class="tf-meta">{{ canCreate ? '可粘贴会议记录或上传录音，整理出议题、决策与行动项。' : '受邀参加的会议将在主持人发布后显示。' }}</p>
        <button v-for="m in records" :key="m.id" class="meeting-entry" :aria-current="m.id === active"
          @click="active = m.id">
          <strong>{{ m.title }}</strong>
          <span class="tf-row tf-meta">
            <span class="tf-chip" :class="{done: m.status === 'CONFIRMED'}">{{ m.status === 'CONFIRMED' ? '已发布' : '草稿' }}</span>
            {{ dateTime(m.heldAt) }} · {{ names.person(m.host) }}
          </span>
        </button>
        <TeamPager :page="page" :size="20" :total="total" @change="page = $event; active = ''" />
      </aside>
      <div class="meeting-content team-box">
        <button v-if="active" class="tf-link return-list" @click="active = ''"><ArrowLeft :size="15" />会议列表</button>
        <p v-if="recordError" class="tf-error tf-row" role="alert">{{ recordError }} <button class="tf-link" @click="read">重试</button></p>
        <MeetingRecord v-else-if="record" :key="record.id" :tenant="tenant" :directory="directory" :actor="actor" :record="record"
          :outlook="connectors?.outlook" :revision="revision"
          @changed="changed" @refresh="emit('changed')" @open="emit('open', $event)" @saved="emit('saved', $event)" />
        <p v-else-if="active" class="tf-meta" role="status">正在读取纪要…</p>
        <div v-else class="meeting-empty">
          <Mic2 :size="26" color="#4877be" />
          <h3>{{ records.length ? '选择会议查看纪要' : '会议纪要与行动项' }}</h3>
          <p class="tf-meta">{{ canCreate ? '确认纪要后，可直接从发言片段创建任务。' : '这里会显示已授权给你的会议记录。' }}</p>
        </div>
      </div>
    </div>
    <MeetingCapture v-if="capturing" :tenant="tenant" :directory="directory" :actor="actor"
      @captured="changed" @queued="queued" @close="capturing = false" />
    <MeetingRuleDialog v-if="configure && connectors?.welink && canCreate" :directory="directory" :actor="actor"
      :current="record" @close="configure = false" />
  </div>
</template>

<style scoped>
.meeting-layout { display: grid; grid-template-columns: minmax(288px, 29%) minmax(0, 1fr); gap: 18px; align-items: start; }
.meeting-list { display: grid; grid-template-columns: minmax(0, 1fr); padding: 10px; gap: 4px; }
.meeting-list > .tf-row, .meeting-list > p { padding: 8px 8px 12px; }
.meeting-content { min-width: 0; padding: clamp(16px, 2.4vw, 32px); }
.meeting-entry { display: grid; grid-template-columns: minmax(0, 1fr); gap: 6px; padding: 13px 10px; background: none; border: 0; text-align: left; border-radius: 8px; }
.meeting-entry .tf-meta { font-size: 12px; }
.meeting-entry strong { line-height: 1.55; display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden; }
.meeting-entry:hover { background: #f5f8fd; }
.meeting-entry[aria-current="true"] { background: #edf4ff; }
.meeting-entry[aria-current="true"] strong { color: #215fc8; }
.meeting-empty { display: grid; gap: 10px; text-align: center; justify-items: center; padding: 70px 0; }
.meeting-content .return-list { display: none; margin-bottom: 16px; }
@media (max-width: 860px) {
  .meeting-layout { grid-template-columns: minmax(0, 1fr); }
  .meeting-layout.selected .meeting-list, .meeting-layout:not(.selected) .meeting-content { display: none; }
  .meeting-content .return-list { display: inline-flex; }
}
</style>
