<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Check, FileText, History, PencilLine, PlayCircle, Send, Sparkles } from 'lucide-vue-next'
import { meetingApi, minuteLabels, type Meeting, type MeetingMatch, type AccessChange, type MeetingLink, type Minutes, type Segment, type Suggestion } from './meetingApi'
import { minuteSections } from './minutePresentation'
import { dateTime, namesOf, statusLabels } from './labels'
import { message, unitPath } from './formSupport'
import type { Directory } from './types'
import TaskComposer from './TaskComposer.vue'
import MeetingDraftBatch from './MeetingDraftBatch.vue'
import ConnectorAction from './ConnectorAction.vue'

const props = defineProps<{ tenant: string; actor: string; directory: Directory; record: Meeting; outlook?: boolean; revision: number }>()
const emit = defineEmits<{ changed: [meeting: Meeting]; refresh: []; open: [id: string]; saved: [id: string] }>()
let mounted = true
onBeforeUnmount(() => { mounted = false })
const names = computed(() => namesOf(props.directory))
const composing = ref<MeetingLink>()
const batch = ref(false)
const unlinked = computed(() => props.record.items.filter(item => !openLink(item.segmentId)))
const checks = computed(() => Object.entries(props.record.reviewReasons || {}))
const draftable = computed(() => unlinked.value.filter(item => !props.record.matches?.[item.segmentId]?.length
  && !props.record.reviewReasons?.[item.segmentId]))
const deputy = ref(props.record.deputy || '')
watch(() => props.record.accessVersion, () => { deputy.value = props.record.deputy || '' })
const failure = ref('')
const busy = ref(false)
const edit = ref(false)
const fields = ref<Record<string, string>>({})
const editVersion = ref(0)
const selected = ref(props.record.version)
const revision = ref<Awaited<ReturnType<typeof meetingApi.revision>>>()
const loadingRevision = ref(false)
const earliest = computed(() => props.record.canEdit && (props.record.host === props.actor || props.record.version === 1) ? 1 : 2)
const versions = computed(() => Array.from({ length: props.record.version - earliest.value + 1 }, (_, i) => props.record.version - i))
const prior = computed(() => selected.value !== props.record.version)
const visibleMinutes = computed(() => prior.value ? revision.value?.minutes : props.record.minutes)
const sections = computed(() => minuteSections(visibleMinutes.value,
  prior.value ? revision.value?.minuteSources : props.record.minuteSources, props.record.segments))
const confirmed = computed(() => props.record.status === 'CONFIRMED')
const segments = computed(() => new Map(props.record.segments.map(s => [s.id, s])))
const proposals = computed(() => new Map(props.record.items.map(item => [item.segmentId, item])))
const assigned = computed(() => Object.keys(props.record.linkedTasks || {}).length)
const transcript = ref<HTMLDetailsElement>()
const player = ref<HTMLAudioElement>()
const playError = ref('')
const filter = ref('')
const highlighted = ref('')
const limit = ref(30)
const matching = computed(() => props.record.segments.filter(segment =>
  (segment.speaker + ' ' + segment.at + ' ' + segment.text).toLowerCase().includes(filter.value.toLowerCase())))
const minuteKeys = Object.keys(minuteLabels) as (keyof Minutes)[]
watch(() => props.record.version, value => { selected.value = value })
watch(() => props.record.canEdit, allowed => {
  if (allowed) return
  selected.value = props.record.version
  edit.value = false
  fields.value = {}
  batch.value = false
  composing.value = undefined
})
watch(selected, async (value, _, invalidate) => {
  let active = true
  invalidate(() => { active = false })
  revision.value = undefined
  failure.value = ''
  loadingRevision.value = prior.value
  if (!prior.value) return
  try {
    const result = await meetingApi.revision(props.tenant, props.record.id, value)
    if (active) revision.value = result
  } catch (e) {
    if (active) failure.value = message(e)
  } finally { if (active) loadingRevision.value = false }
})

function editMinutes() {
  fields.value = Object.fromEntries(minuteKeys.map(key => [key, props.record.minutes[key].join('\n')]))
  editVersion.value = props.record.version
  failure.value = ''
  edit.value = true
}

async function publish() {
  if (!props.record.canEdit || busy.value || prior.value) return
  const meeting = props.record
  failure.value = ''
  busy.value = true
  try {
    const minutes = edit.value
      ? Object.fromEntries(minuteKeys.map(k => [k, fields.value[k].split('\n').map(s => s.trim()).filter(Boolean)])) as Minutes
      : meeting.minutes
    if (edit.value && editVersion.value !== meeting.version) throw new Error('会议已有新版本，请返回查看最新内容。')
    const empty = !minuteKeys.some(k => minutes[k].length)
    const audience = meeting.participants.length
      ? '原文及纪要将向 ' + meeting.participants.length + ' 位参会人开放，并向他们发送站内通知。'
      : '没有指定其他参会人，原文和纪要仅自己可见。'
    const tasks = assigned.value ? '已关联的任务不会重复派发，其余行动项需单独确认。' : '行动项仍需单独确认派发。'
    const ok = await ElMessageBox.confirm((empty ? '当前没有结构化纪要，将仅发布原文。' : '') + audience + tasks, confirmed.value ? '确认发布更正' : '发布会议纪要', {
      confirmButtonText: '确认发布', cancelButtonText: '继续核对', closeOnClickModal: false,
    }).then(() => true, () => false)
    if (!ok || !mounted) return
    const result = await meetingApi.confirm(props.tenant, meeting, minutes)
    edit.value = false
    emit('changed', result)
    ElMessage.success('会议纪要已发布')
  } catch (e) { failure.value = message(e) } finally { busy.value = false }
}

async function access(action: AccessChange) {
  if (busy.value) return
  const meeting = props.record
  const user = action === 'DEPUTY' ? deputy.value : ''
  const description = action === 'TAKE_OVER'
    ? '主持人已失去管理权限。接手后你可更正纪要、处理行动项，无法回放录音或代发邮件。'
    : action === 'PRUNE'
      ? '从参会名单移除已失去访问权限的成员 ' + meeting.inactiveParticipants?.map(names.value.person).join('、') + '。此操作只缩小分享范围。'
      : user
        ? names.value.person(user) + '（' + user + '）将可查看原文和当前纪要、发布更正、处理行动项。录音和外发邮件权限仍属于主持人。'
        : '撤销协管后，对方作为参会人仍可查看已发布的纪要。'
  failure.value = ''
  busy.value = true
  try {
    const ok = await ElMessageBox.confirm(description, '确认会议权限', {
      confirmButtonText: '确认', cancelButtonText: '取消', closeOnClickModal: false,
    }).then(() => true, () => false)
    if (!ok || !mounted) return
    const next = await meetingApi.access(props.tenant, meeting, action, user)
    if (mounted) { emit('changed', next); ElMessage.success('已更新会议权限') }
  } catch (e) {
    if (mounted) failure.value = message(e)
  } finally { busy.value = false }
}

async function reference(segment: string, match?: MeetingMatch) {
  if (busy.value || !confirmed.value || !props.record.canEdit) return
  busy.value = true
  failure.value = ''
  try {
    const result = await meetingApi.reference(props.tenant, props.record, segment, match)
    if (!mounted) return
    emit('changed', result)
    ElMessage.success(match ? '已关联原任务，未重复派发' : '已取消关联，原任务未改动')
  } catch (e) {
    if (mounted) { failure.value = message(e); ElMessage.error(failure.value) }
  } finally { busy.value = false }
}

async function create(id: string, suggestion?: Suggestion) {
  if (busy.value) return
  if (checks.value.length) {
    const reason = props.record.reviewReasons?.[id] || '这场会议含待核对的发言，请确认后续发言没有变更这项安排'
    const ok = await ElMessageBox.confirm(reason + '。已核对原文并确认需要新任务吗？', '核对会议指令', {
      confirmButtonText: '继续填写', cancelButtonText: '返回核对',
    }).then(() => true, () => false)
    if (!mounted || !ok) return
  }
  if (props.record.matches?.[id]?.length) {
    const ok = await ElMessageBox.confirm('发现相近的未结任务。确实需要单独处理时，再创建新任务。', '确认另建任务', {
      confirmButtonText: '另建任务', cancelButtonText: '核对原任务',
    }).then(() => true, () => false)
    if (!mounted || !ok) return
  }
  const segment = segments.value.get(id)
  if (segment && confirmed.value && props.record.canEdit && !openLink(id)) {
    composing.value = { meetingId: props.record.id, segment, suggestion }
  }
}

async function locate(segmentId: string) {
  if (!transcript.value) return
  transcript.value.open = true
  filter.value = ''
  highlighted.value = segmentId
  await nextTick()
  const index = matching.value.findIndex(s => s.id === segmentId)
  limit.value = Math.max(limit.value, index + 1)
  await nextTick()
  const anchor = document.getElementById('meeting-segment-' + segmentId)
  anchor?.focus({ preventScroll:true })
  anchor?.scrollIntoView({ block: 'center' })
}

async function seek(segment: Segment) {
  if (!player.value) return
  playError.value = ''
  try {
    player.value.currentTime = segment.at.split(':').reduce((time, part) => time * 60 + Number(part), 0)
    await player.value.play()
  } catch { playError.value = '当前浏览器无法播放此录音，或已超过保留期。' }
}

function openLink(segmentId: string) {
  return props.record.linkedTasks?.[segmentId] || proposals.value.get(segmentId)?.createdTaskId
}
</script>

<template>
  <article class="tf-stack tf-form ux-surface">
    <header class="tf-stack">
      <div class="tf-row tf-between">
        <div class="tf-row">
          <span class="tf-chip" :class="{done: confirmed}">{{ confirmed ? '已发布' : '待核对' }}</span>
          <span class="tf-meta">{{ unitPath(directory, record.unitId) }}<template v-if="record.projectId"> · {{ names.project(record.projectId) }}</template></span>
        </div>
        <label v-if="versions.length > 1" class="tf-row tf-meta"><History :size="14" />
          <select v-model.number="selected" aria-label="纪要版本">
            <option v-for="version in versions" :key="version" :value="version">
              版本 {{ version }}{{ version === record.version ? ' · 最新' : version === 1 ? ' · 草稿' : '' }}
            </option>
          </select>
        </label>
      </div>
      <h2 class="ux-page-title">{{ record.title }}</h2>
      <div class="tf-meta tf-row">
        <span class="ux-caption">{{ dateTime(record.heldAt) }}</span> · <span>{{ names.person(record.host) }} 主持</span>
        <span v-if="record.deputy"> · {{ names.person(record.deputy) }} 协管</span>
        <button v-if="record.canTakeOver && !prior" class="tf-link" :disabled="busy" @click="access('TAKE_OVER')">接手会议</button>
        <details v-if="record.participants.length">
          <summary>参会人 {{ record.participants.length }} 位</summary>
          <span>{{ record.participants.map(names.person).join('、') }}</span>
        </details>
      </div>
      <details v-if="!prior && record.canEdit && record.host === actor && (record.deputies?.length || record.deputy)" class="tf-meta">
        <summary>设置会议协管</summary>
        <div class="tf-row">
          <label for="meeting-deputy">会议协管人</label>
          <select id="meeting-deputy" v-model="deputy" :disabled="busy">
            <option value="">仅主持人</option>
            <option v-for="user in record.deputies" :key="user" :value="user">{{ names.person(user) }}（{{ user }}）</option>
          </select>
          <button class="tf-link" :disabled="deputy === record.deputy || busy" @click="access('DEPUTY')">保存</button>
        </div>
      </details>
      <p v-if="record.canEdit && !prior && record.inactiveParticipants?.length" class="tf-hint">
        {{ record.inactiveParticipants.length }} 位参会人权限已变化，发布前请核对。
        <button class="tf-link" :disabled="busy" @click="access('PRUNE')">核对并移除</button>
      </p>
      <p v-if="record.agenda" class="tf-pre tf-meta">议程 · {{ record.agenda }}</p>
    </header>
    <section class="tf-section tf-stack">
      <div class="tf-row tf-between">
        <h3 class="ux-section-title">会议纪要</h3>
        <div v-if="record.canEdit && !prior" class="tf-buttons">
          <button class="tf-link" @click="editMinutes"><PencilLine :size="14" />{{ confirmed ? '更正纪要' : '编辑纪要' }}</button>
          <ConnectorAction v-if="outlook && confirmed && record.host === actor" destination="outlook" :tenant="tenant"
            :id="record.id" :version="record.version" :revision="props.revision" @refresh="emit('refresh')" />
          <button v-if="!confirmed" class="tf-btn primary" :disabled="busy" @click="publish"><Check :size="15" />确认并发布</button>
        </div>
      </div>
      <p v-if="failure && !edit" role="alert" class="tf-error">{{ failure }}</p>
      <p v-if="loadingRevision" class="tf-meta">正在读取历史纪要…</p>
      <p v-if="revision" class="tf-hint">历史版本 · {{ names.person(revision.actor) }} · {{ dateTime(revision.createdAt) }}</p>
      <div v-if="selected === 1" class="tf-row tf-hint"><Sparkles :size="15" />
        {{ record.mode === 'MODEL' ? 'AI 整理草稿' : '规则整理草稿' }}　{{ record.warning }}
      </div>
      <div v-if="visibleMinutes" class="tf-stack minute-list">
        <section v-for="section in sections" :key="section.key" :data-kind="section.key">
          <h4>{{ minuteLabels[section.key] }} <span class="ux-caption">{{ section.lines.length }} 项</span></h4>
          <ol>
            <li v-for="(row, index) in section.lines" :key="index">
              <span class="tf-pre">{{ row.text }}</span>
              <button v-if="row.citation" type="button" class="tf-link citation"
                :aria-label="minuteLabels[section.key] + '第' + (index + 1) + '项，查看原文第' + row.citation.ordinal + '段'"
                @click="locate(row.citation.id)"><FileText :size="13" />原文 {{ row.citation.at || '第' + row.citation.ordinal + '段' }}</button>
            </li>
          </ol>
        </section>
        <p v-if="!sections.length" class="tf-meta">没有提取到明确纪要。可根据原文补充议题或待澄清事项。</p>
      </div>
    </section>
    <section v-if="record.canEdit && !prior" class="tf-section tf-stack">
      <div class="tf-row tf-between">
        <h3 class="ux-section-title">{{ assigned ? '行动项' : '行动项建议' }} · {{ record.items.length }}</h3>
        <button v-if="confirmed && !checks.length && draftable.length > 1" class="tf-link" @click="batch = true">批量保存草稿</button>
        <span v-else-if="assigned" class="tf-chip done">{{ confirmed ? '已关联' : '已派' }} {{ assigned }} 项</span>
        <span v-else class="tf-meta">{{ confirmed ? '核对后再派发' : '纪要发布后可转为任务' }}</span>
      </div>
      <p v-if="!confirmed && assigned" class="tf-hint">任务和对应发言片段已进入负责人的个人待办，完整纪要尚未发布。<template
        v-if="unlinked.length">还有 {{ unlinked.length }} 项待核对，发布纪要后可转为任务。</template></p>
      <p v-if="record.matchesLimited" class="tf-hint">本次仅核对最近更新的 2,000 项未结任务，已暂停自动派发。请先检查其他历史任务。</p>
      <div v-if="checks.length" class="tf-hint">
        <strong>待核对发言 · {{ checks.length }} 段</strong> · 请逐项核对，暂不批量保存
        <div v-for="([id, reason], index) in checks.slice(0, 12)" :key="id" class="tf-row">
          <button class="tf-link" @click="locate(id)">发言 {{ index + 1 }}</button>
          <span>{{ reason }}</span>
        </div>
        <p v-if="checks.length > 12">仅展示前 12 条，请在会议原文查看其余标记。</p>
      </div>
      <p v-if="unlinked.length > draftable.length" class="tf-hint">
        {{ unlinked.length - draftable.length }} 项需核对指令或原任务，已跳过批量保存。
        {{ confirmed ? '关联原任务可避免重复派发，不会共享本次会议原文。' : '发布纪要后可关联原任务。' }}
      </p>
      <p v-if="!record.items.length" class="tf-meta">未提取到明确行动项，可从下方发言片段手动创建。</p>
      <div v-for="item in record.items" :key="item.segmentId" class="tf-card meeting-action">
        <div>
          <strong>{{ item.title }}</strong>
          <div class="tf-row tf-meta">
            <template v-if="!openLink(item.segmentId)">
              {{ item.owner ? names.person(item.owner) + '（' + item.owner + '）' : '负责人待确认' }} · {{ item.dueAt ? dateTime(item.dueAt) : '期限待确认' }}
            </template>
            <span v-else class="tf-chip done">{{ confirmed ? '已关联任务' : '已自动派单' }}</span>
            <button class="tf-link" @click="locate(item.segmentId)"><FileText :size="14" />查看原文</button>
          </div>
          <button v-if="record.referenceIds?.[item.segmentId]" class="tf-link" :disabled="busy" @click="reference(item.segmentId)">取消关联</button>
          <div v-for="match in record.matches?.[item.segmentId]" :key="match.id" class="tf-row tf-meta match">
            <span>{{ match.reason }}</span>
            <button class="tf-link" @click="emit('open', match.id)">{{ match.title }}</button>
            <span>{{ names.person(match.owner) }} · {{ statusLabels[match.status] || match.status }}</span>
            <button v-if="confirmed" class="tf-link" :disabled="busy" @click="reference(item.segmentId, match)">关联原任务</button>
          </div>
        </div>
        <button v-if="openLink(item.segmentId)" class="tf-link" @click="emit('open', openLink(item.segmentId)!)">查看任务</button>
        <button v-else-if="confirmed" class="tf-btn" @click="create(item.segmentId, item)"><Send :size="14" />{{ record.matches?.[item.segmentId]?.length ? '另建任务' : '转为任务' }}</button>
      </div>
    </section>
    <details ref="transcript" class="tf-section">
      <summary>会议原文 · {{ record.segments.length }} 段</summary>
      <div class="tf-stack">
        <template v-if="record.recordingAvailable">
          <audio ref="player" controls preload="none" :src="meetingApi.recording(tenant, record.id)" aria-label="会议录音"
            @error="playError = '暂时无法播放此录音，请检查格式或保留期限。'" />
          <p class="tf-meta">录音仅主持人可回放，保留至 {{ dateTime(record.recordingExpiresAt) }}</p>
          <p v-if="playError" class="tf-error" role="alert">{{ playError }}</p>
        </template>
        <input v-model="filter" type="search" class="tf-input" placeholder="搜索原文、时间或发言人" aria-label="搜索原文" @input="limit = 30" />
        <p v-if="!matching.length" class="tf-meta">没有匹配的片段</p>
        <div v-for="segment in matching.slice(0, limit)" :id="'meeting-segment-' + segment.id" :key="segment.id"
          class="segment" tabindex="-1" :class="{ highlight: highlighted === segment.id }">
          <div class="tf-row tf-between">
            <div class="tf-row tf-meta">
              <button v-if="record.recordingAvailable && segment.at" class="tf-link" @click="seek(segment)"><PlayCircle :size="14" />{{ segment.at }}</button>
              <span v-else-if="segment.at">{{ segment.at }}</span>
              {{ segment.speaker || '发言人未标注' }}
            </div>
            <template v-if="record.canEdit && !prior">
              <button v-if="openLink(segment.id)" class="tf-link" @click="emit('open', openLink(segment.id)!)">查看任务</button>
              <button v-else-if="confirmed" class="tf-link" @click="create(segment.id, proposals.get(segment.id))">从此段创建任务</button>
            </template>
          </div>
          <p v-if="!prior && record.reviewReasons?.[segment.id]" class="tf-hint">{{ record.reviewReasons[segment.id] }}</p>
          <p class="tf-pre">{{ segment.text }}</p>
        </div>
        <button v-if="matching.length > limit" class="tf-link" @click="limit += 30">显示更多片段</button>
      </div>
    </details>
    <el-dialog v-model="edit" :title="confirmed ? '更正会议纪要' : '编辑会议纪要'" append-to-body width="min(670px, 95vw)"
      top="5vh" :close-on-click-modal="false" :show-close="!busy" :close-on-press-escape="!busy">
      <p class="tf-meta">每行一条。修改内容或调整分类后，该条原文引用会移除，请在发布前核对。</p>
      <div class="tf-grid tf-form">
        <label v-for="key in minuteKeys" :key="key" class="tf-field">
          <span>{{ minuteLabels[key] }}</span><textarea v-model="fields[key]" :disabled="busy" rows="4" placeholder="每行一条" />
        </label>
      </div>
      <template #footer>
        <div class="tf-form tf-stack">
          <p v-if="failure" role="alert" class="tf-error">{{ failure }}</p>
          <div class="tf-buttons">
            <button class="tf-btn" :disabled="busy" @click="edit = false">取消</button>
            <button class="tf-btn primary" :disabled="busy" @click="publish">{{ confirmed ? '发布更正' : '确认并发布' }}</button>
          </div>
        </div>
      </template>
    </el-dialog>
    <MeetingDraftBatch v-if="batch" :meeting="record" :directory="directory" :actor="actor" :items="draftable"
      @close="batch = false" @refresh="emit('refresh')" />
    <TaskComposer v-if="composing" :tenant="tenant" :directory="directory" :actor="actor"
      :unit-id="record.unitId" :project-id="record.projectId" :meeting="composing"
      @close="composing = undefined" @saved="composing = undefined; emit('saved', $event)" />
  </article>
</template>

<style scoped>
header.tf-stack { gap: 10px; }
select { padding: 4px 6px; color: #40576e; border: 0; background: #f4f7fb; border-radius: 6px; font-size: var(--font-control); }
.minute-list { gap: 16px; overflow-wrap:anywhere; }
.minute-list section { min-width:0; }
.minute-list h4 { display:flex; flex-wrap:wrap; gap:8px; align-items:baseline; margin:0 0 6px; color:var(--text-strong); font-weight:600; }
.minute-list h4 span { font-weight:400; color:var(--text-muted); }
.minute-list [data-kind="decisions"], .minute-list [data-kind="risks"] { padding:12px 16px; border-radius:8px; background:var(--surface-hover); }
.minute-list [data-kind="risks"] { background:#fff8ee; }
.minute-list [data-kind="risks"] h4 { color:#895010; }
.minute-list ol { padding-left:21px; margin:0; list-style:decimal; }
.minute-list li { padding-left:2px; overflow-wrap:anywhere; }
.minute-list li + li { margin-top:6px; }
.minute-list li::marker { color:var(--text-muted); font-variant-numeric:tabular-nums; }
.minute-list .citation { margin-inline-start:8px; min-height:36px; max-width:100%; white-space:normal; vertical-align:middle; }
.segment:focus-visible { box-shadow:var(--focus-ring); outline:none; }
.meeting-action { display: flex; gap: 12px; justify-content: space-between; align-items: center; }
.meeting-action > div { min-width: 0; overflow-wrap: anywhere; }
.meeting-action > button { flex-shrink: 0; }
.match { padding: 8px 10px; background: #f5f8fd; border-radius: 8px; }
.match button { text-align: left; white-space: normal; overflow-wrap: anywhere; }
details select { max-width: 100%; margin-top: 6px; }
.meeting-action .tf-row { margin-top: 5px; }
audio { width: 100%; }
.segment { padding: 9px 12px; border-radius: 8px; background: #f7f9fc; }
.segment.highlight { background: #fff4da; }
.segment p { margin-top: 4px; }
@media (max-width: 580px) {
  .meeting-action { align-items: flex-start; flex-direction: column; }
}
</style>
