<script setup lang="ts">
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { CircleCheck, Link2, ListPlus, Mail, RefreshCw } from 'lucide-vue-next'
import { useWeTaskProgress } from './useWeTaskWorkspace'
import { get, write } from './api'
import { actionLabels, message } from './formSupport'
import { minuteMailParts } from './minutePresentation'
import { dateTime } from './labels'
import {
  canAssociate, canDeliver, deliveryCommand, linkCommand, validExternalId, weTaskOrigin,
  type Delivery, type Destination, type ExternalProgress,
} from './connectors'

const props = defineProps<{
  tenant: string; destination: Destination; id: string; version: number; revision: number
  automatic?: boolean
  task?: { title: string; owner: string; project: string }
}>()
const emit = defineEmits<{ refresh: [] }>()
// Parents key the detail view by the resource ID.
const mail = props.destination === 'outlook'
const service = mail ? 'Outlook' : 'WeTask'
const deliveryPath = '/connectors/' + props.destination + '/' + encodeURIComponent(props.id)
const progressPath = '/tasks/' + encodeURIComponent(props.id) + '/external-progress'
const delivery = shallowRef<Delivery>()
const progress = shallowRef<ExternalProgress>()
const failure = ref('')
const busy = ref(false)
const loading = ref(false)
const externalId = ref('')
const validId = computed(() => validExternalId(externalId.value))
type Mode = 'send' | 'link' | 'status'
const review = shallowRef<{ mode: Mode; preview: Delivery; version: number; projectKey?: string }>()
let generation = 0
let mounted = true
onBeforeUnmount(() => { mounted = false; generation++ })

const state = computed(() => progress.value?.linked ? 'LINKED' : delivery.value?.state)
const sendable = computed(() => delivery.value && !progress.value?.linked && !progress.value?.needsReconciliation
  && canDeliver(delivery.value, props.version))
const linkable = computed(() => delivery.value && canAssociate(delivery.value, progress.value, props.automatic))
const retrying = computed(() => props.automatic && sendable.value && ['FAILED', 'CANCELLED'].includes(state.value ?? ''))
const { state: outbound, files: fileReceipt } = useWeTaskProgress(props.tenant, props.id, () => props.version,
  () => !mail && !progress.value?.needsReconciliation && (progress.value?.linked
    || delivery.value?.state === 'UNAVAILABLE' && !delivery.value.reason) ? progress.value : undefined, load)
const origin = computed(() => {
  const source = weTaskOrigin(progress.value, props.version)
  if (!outbound.value || progress.value?.taskVersion !== props.version || progress.value?.needsReconciliation) return source
  return { label: outbound.value, received: outbound.value === '已同步',
    hint: outbound.value + '。自动写回任务状态和进度。只有单独确认的成果会作为附件发送。' }
})
const status = computed(() => {
  switch (state.value) {
    case 'READY': return mail ? '可发送' : props.automatic ? '尚未建单' : '可发布'
    case 'SENT': return mail ? '已发送' : props.automatic ? '已建单' : '已发布'
    case 'QUEUED': return props.automatic ? '等待自动建单' : '排队中'
    case 'LEASED': return mail ? '发送中' : props.automatic ? '自动建单中' : '发布中'
    case 'FAILED': return mail ? '发送失败' : props.automatic ? '建单失败' : '发布失败'
    case 'CANCELLED': return props.automatic ? '建单已取消' : '已取消'
    case 'UNCERTAIN': return '结果待核对'
    case 'LINKED': return origin.value.label
    default: return '未就绪'
  }
})
const done = computed(() => state.value === 'LINKED' ? origin.value.received : state.value === 'SENT')
const changed = computed(() => {
  const r = review.value
  if (!r || r.mode === 'status') return false
  if (r.version !== props.version) return true
  return r.mode === 'link' ? !linkable.value || r.projectKey !== progress.value?.projectKey
    : !sendable.value || r.preview.fingerprint !== delivery.value?.fingerprint
})
const title = computed(() => review.value?.mode === 'link' ? '关联已有 WeTask 任务'
  : review.value?.mode === 'send' ? (mail ? '核对 Outlook 邮件' : '核对 WeTask 任务') : service + ' · ' + status.value)

async function load() {
  if (busy.value) return
  const marker = ++generation
  loading.value = true
  try {
    const [latest, sync] = await Promise.all([
      get<Delivery>(props.tenant, deliveryPath),
      mail ? undefined : get<ExternalProgress>(props.tenant, progressPath),
    ])
    if (marker !== generation) return
    delivery.value = latest
    progress.value = sync
    failure.value = ''
  } catch (e) {
    if (marker !== generation) return
    delivery.value = progress.value = undefined
    failure.value = message(e)
  } finally { if (marker === generation) loading.value = false }
}

watch([() => props.version, () => props.revision], load, { immediate: true })
// The connector can acknowledge a new assignment without changing the task version.
watch([state, () => props.automatic], ([current, automatic], _, invalidate) => {
  if (current !== 'LEASED' && !(automatic && current === 'QUEUED')) return
  const timer = setInterval(() => {
    if (document.visibilityState === 'visible' && !busy.value && !loading.value) void load()
  }, automatic ? 3000 : 15000)
  invalidate(() => clearInterval(timer))
})

function open(mode: Mode) {
  if (!delivery.value) return
  externalId.value = ''
  review.value = { mode, preview: delivery.value, version: props.version, projectKey: progress.value?.projectKey }
}

async function confirm() {
  const r = review.value
  if (!r || r.mode === 'status' || changed.value || !delivery.value || busy.value || failure.value) return
  busy.value = true
  ++generation
  loading.value = false
  try {
    if (r.mode === 'link') {
      progress.value = await write<ExternalProgress>(props.tenant, progressPath, { ...linkCommand(externalId.value, r.version), projectKey: r.projectKey })
    } else {
      const command = deliveryCommand(r.preview, delivery.value, props.version)
      delivery.value = await write<Delivery>(props.tenant, deliveryPath, command)
    }
    if (!mounted) return
    review.value = undefined
    ElMessage.info(service + ' · ' + status.value)
    emit('refresh')
  } catch (e) {
    // If acknowledgement was lost, read status before offering another confirmation.
    failure.value = message(e)
  } finally { busy.value = false }
}

function refresh() {
  emit('refresh')
  void load()
}
</script>

<template>
  <button v-if="failure && !review" class="tf-link danger" :disabled="loading" :title="failure" @click="refresh">
    <RefreshCw :size="14" />重新读取 {{ service }}
  </button>
  <template v-else-if="delivery">
    <button v-if="sendable && state === 'READY'" class="tf-link" @click="open('send')">
      <Mail v-if="mail" :size="14" /><ListPlus v-else :size="15" />{{ mail ? '用 Outlook 发送' : automatic ? '补建 WeTask 工单' : '发布到 WeTask' }}
    </button>
    <span v-else-if="state === 'UNAVAILABLE' && outbound" class="tf-meta" role="status">WeTask · {{ outbound }}</span>
    <button v-else-if="state !== 'UNAVAILABLE' || delivery.reason" class="tf-link sync-state" :class="{ done }"
      :title="state === 'LINKED' ? origin.hint : delivery.reason || '查看详情'"
      @click="open(sendable ? 'send' : 'status')">
      <CircleCheck v-if="done" :size="14" />{{ service }} · {{ status }}{{ retrying ? '，核对并重试' : '' }}
    </button>
    <span v-if="fileReceipt" class="tf-meta" role="status">{{ fileReceipt }}</span>
    <button v-if="linkable" class="tf-link" @click="open('link')"><Link2 :size="14" />关联已有任务</button>
  </template>

  <el-dialog v-if="review" :model-value="true" :title="title" append-to-body :width="mail ? 'min(700px, 94vw)' : 'min(560px, 94vw)'" align-center
    :close-on-click-modal="false" :show-close="!busy" :close-on-press-escape="!busy" :before-close="() => review = undefined">
    <div class="ux-surface tf-form tf-stack connector-detail">
      <p v-if="failure" role="alert" class="tf-error">{{ failure }}</p>
      <p v-else-if="changed" role="alert" class="tf-alert">内容或同步状态有变化，请重新核对后操作。</p>
      <template v-else-if="delivery">
        <p v-if="state === 'UNCERTAIN'" class="tf-alert">请联系内网管理员核对结果，勿重复发送。</p>
        <p v-else-if="state === 'LINKED'" :class="progress?.needsReconciliation ? 'tf-alert' : 'tf-hint'">{{ origin.hint }}</p>
        <p v-if="state !== 'LINKED' && delivery.reason && review.mode !== 'link'" class="tf-alert">{{ delivery.reason }}</p>
        <p v-if="delivery.updatedAt && !progress?.linked" class="tf-meta">{{ status }} · {{ dateTime(delivery.updatedAt) }}</p>
        <template v-if="review.mode === 'send'">
          <h3 class="ux-section-title">{{ review.preview.subject }}</h3>
          <dl>
            <template v-if="!mail"><dt>WeTask 项目</dt><dd>{{ review.preview.projectKey }}</dd></template>
            <dt>{{ mail ? '收件人 · ' + review.preview.recipients.length : '负责人' }}</dt>
            <dd>{{ review.preview.recipients.join('、') }}</dd>
            <template v-if="mail">
              <dt>行动项</dt><dd>仅列出所有收件人都参与的已确认任务</dd>
              <dt>附件</dt>
              <dd v-if="review.preview.attachment">
                {{ review.preview.attachment.name }} · {{ review.preview.attachment.size }} 字节
                <br>UTF-8 文本，内容与下方正文一致
                <details><summary>核对 SHA-256</summary>{{ review.preview.attachment.sha256 }}</details>
              </dd>
              <dd v-else>仅发送正文，未启用附件</dd>
            </template>
          </dl>
          <div v-if="mail" class="tf-section mail-preview" role="document" aria-label="待发送邮件正文"><span
            v-for="(part, index) in minuteMailParts(review.preview.body)" :key="index"
            :class="{ heading:part.heading }">{{ part.text }}</span></div>
          <p v-else class="tf-section tf-pre">{{ review.preview.body }}</p>
        </template>
        <template v-else-if="review.mode === 'link' && task">
          <h3 class="ux-section-title">{{ task.title }}</h3>
          <dl>
            <dt>项目</dt><dd>{{ task.project }}<template v-if="review.projectKey"> · {{ review.projectKey }}</template></dd>
            <dt>负责人</dt><dd>{{ task.owner }}</dd>
          </dl>
          <label class="tf-field"><span>WeTask 任务 ID</span>
            <input v-model="externalId" autocomplete="off" :disabled="busy" placeholder="粘贴已有任务的 ID" />
          </label>
          <p v-if="externalId && !validId" role="alert" class="tf-error">ID 最多 160 个字符，仅支持字母、数字和 _ : . @ / -</p>
          <p v-else class="tf-hint">请确认两边的项目和负责人一致。关联后，此任务将接收 WeTask 的进展。</p>
        </template>
        <dl v-else-if="progress?.linked">
          <dt>WeTask 项目</dt><dd>{{ progress.projectKey }}</dd>
          <dt>任务 ID</dt><dd>{{ progress.externalId }}</dd>
          <dt>关联时间</dt><dd>{{ dateTime(progress.linkedAt || undefined) }}</dd>
          <dt>上次回传</dt><dd>{{ progress.syncedAt ? dateTime(progress.syncedAt) : '尚未回传' }}</dd>
          <template v-if="progress.lastAction">
            <dt>回传操作</dt><dd>{{ actionLabels[progress.lastAction] || progress.lastAction }}</dd>
          </template>
        </dl>
      </template>
    </div>
    <template #footer>
      <div class="ux-surface tf-form tf-buttons">
        <button class="tf-btn" :disabled="busy" @click="review = undefined">{{ review.mode === 'status' ? '关闭' : '取消' }}</button>
        <button v-if="!failure && review.mode === 'status' && sendable" class="tf-btn" @click="open('send')">重新核对</button>
        <button v-else-if="failure || review.mode === 'status'" class="tf-btn" :disabled="loading" @click="refresh">
          <RefreshCw :size="14" />刷新状态
        </button>
        <button v-else-if="changed" class="tf-btn" @click="open(review.mode === 'link' && linkable ? 'link' : sendable ? 'send' : 'status')">重新核对</button>
        <button v-else class="tf-btn primary" :disabled="busy || (review.mode === 'link' && !validId)" @click="confirm">
          {{ busy ? '提交中…' : review.mode === 'link' ? '确认关联' : mail ? '确认发送' : retrying ? '确认重试' : automatic ? '确认补建' : '确认发布' }}
        </button>
      </div>
    </template>
  </el-dialog>
</template>

<style scoped>
.tf-form .sync-state.done { color: #13775e; }
.connector-detail { max-height: 58dvh; overflow: auto; overscroll-behavior: contain; }
.mail-preview { white-space:pre-wrap; overflow-wrap:anywhere; min-width:0; font-variant-numeric:tabular-nums; }
.mail-preview .heading { font-weight:600; color:var(--text-strong); }
.connector-detail h3 { overflow-wrap:anywhere; }
.connector-detail dl { display: grid; grid-template-columns: max-content minmax(0, 1fr); gap: 8px 16px; }
.connector-detail dt { color: #62748a; }
.connector-detail dd { min-width: 0; margin: 0; overflow-wrap: anywhere; }
</style>
