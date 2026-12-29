<script setup lang="ts">
import { computed, ref, shallowRef, watch } from 'vue'
import { ArrowLeft, CalendarDays, LockKeyhole, Send } from 'lucide-vue-next'
import { message, toLocal } from './formSupport'
import { dateTime } from './labels'
import WeLinkSeriesAutomation from './WeLinkSeriesAutomation.vue'
import type { Directory } from './types'
import {
  bindingCommand, canUse, importCommand, importProjects, meetingOptions, pending, sendCommand, upcomingRecap, usableList,
  type DesktopDevice, type DesktopJob, type MeetingBinding, type MeetingSource, type MessagePreview,
} from './welink'

// The parent keys this form by desktop. Draft text and consent never follow a device switch.
const props = defineProps<{
  device: DesktopDevice; jobs: DesktopJob[]; directory?: Directory; now: number
  projectId?: string; bindings: MeetingBinding[]
  queue: (deviceId: string, command: object) => Promise<boolean>
  bind: (deviceId: string, command: ReturnType<typeof bindingCommand>) => Promise<boolean>
}>()
const emit = defineEmits<{ refresh: []; meeting: [id: string] }>()
const date = ref(toLocal(new Date().toISOString()).slice(0, 10))
const projects = computed(() => props.directory ? importProjects(props.directory) : [])
const bindingProject = ref('')
const projectScope = computed(() => props.projectId || bindingProject.value || undefined)
const pinned = computed(() => projects.value.find(p => p.id === projectScope.value))
const list = computed(() => props.jobs.find(job => job.date === date.value && usableList(job, props.device, props.now)))
const rows = computed(() => list.value?.meetings.map(source => ({
  source, ...meetingOptions(source, props.device.id, projects.value, props.bindings, projectScope.value),
})) ?? [])
const nextRecap = computed(() => upcomingRecap(rows.value, props.device, props.now))
const fetching = computed(() => props.jobs.some(job => job.deviceId === props.device.id && job.kind === 'LIST'
  && job.date === date.value && pending(job)))
const choice = shallowRef<{ listJobId: string; source: MeetingSource }>()
const reviewed = computed(() => {
  const saved = choice.value
  if (!saved || list.value?.id !== saved.listJobId || !canUse(props.device, 'IMPORT')) return
  const row = rows.value.find(r => r.source.id === saved.source.id)
  if (row?.canImport && row.source.bindingId === saved.source.bindingId) return row
})
const project = ref('')
const consent = ref(false)
const allowModel = ref(false)
watch(reviewed, current => {
  if (!current) consent.value = allowModel.value = false
})
const composing = ref(!canUse(props.device, 'LIST'))
const target = ref('')
const text = ref('')
const preview = shallowRef<MessagePreview>()
const error = ref('')

function viewList(day: string) {
  date.value = day
  composing.value = false
  preview.value = choice.value = undefined
  error.value = ''
}
defineExpose({ viewList })

async function bindMeeting(source: MeetingSource, scope: MeetingBinding['scope']) {
  if (!props.directory || !list.value || !pinned.value) return
  error.value = ''
  try {
    const command = bindingCommand(props.device, props.jobs, props.directory, list.value.id,
      source.id, pinned.value.id, scope, props.bindings)
    await props.bind(props.device.id, command)
  } catch (e) { error.value = message(e) }
}

function selectMeeting(row: typeof rows.value[number]) {
  if (!list.value || !row.canImport) return
  choice.value = { listJobId: list.value.id, source: row.source }
  project.value = row.project?.id ?? ''
  consent.value = allowModel.value = false
  error.value = ''
}

async function capture() {
  if (!props.directory || !choice.value || !reviewed.value) return
  try {
    const command = importCommand(props.device, props.jobs, props.directory, choice.value.listJobId,
      choice.value.source.id, projectScope.value ?? project.value, consent.value, allowModel.value,
      props.bindings, choice.value.source.bindingId ?? '')
    if (await props.queue(props.device.id, command)) viewList(date.value)
  } catch (e) { error.value = message(e) }
}

async function confirmSend() {
  if (!preview.value) return
  try {
    if (await props.queue(props.device.id, sendCommand(props.device, preview.value))) {
      text.value = target.value = ''
      preview.value = undefined
    }
  } catch (e) { error.value = message(e) }
}
</script>

<template>
  <section class="tf-stack tf-section">
    <p v-if="projectId && !pinned" class="tf-alert" role="alert">项目已停用或管理权限已变更，请返回项目列表刷新后重试。</p>
    <template v-else-if="!projectId && composing && canUse(device, 'SEND')">
      <div class="tf-row tf-between">
        <h3 class="ux-section-title">{{ preview ? '核对消息' : '发送消息' }}</h3>
        <button v-if="canUse(device, 'LIST')" class="tf-link" @click="viewList(date)"><ArrowLeft :size="15"/>会议列表</button>
      </div>
      <template v-if="preview">
        <div class="tf-card tf-stack">
          <p>通过 <strong>{{ device.name }}</strong> 发给 <strong>{{ preview.target }}</strong></p>
          <p class="tf-pre">{{ preview.text }}</p>
        </div>
        <p>请在电脑上核实别名对应的联系人或群。确认后，仅由选定电脑的桌面助手通过本机 WeLink CLI 发送，排队最多 10 分钟。</p>
        <div class="tf-buttons">
          <button class="tf-btn" @click="preview = undefined; error = ''">返回修改</button>
          <button class="tf-btn primary" @click="confirmSend"><Send :size="15"/>确认发送</button>
        </div>
      </template>
      <template v-else>
        <label class="tf-field"><span>接收对象</span>
          <select v-model="target">
            <option disabled value="">选择电脑上配置的别名</option>
            <option v-for="alias in device.targets" :key="alias" :value="alias">{{ alias }}</option>
          </select>
        </label>
        <label class="tf-field"><span>消息内容</span>
          <textarea v-model="text" rows="4" maxlength="2000" placeholder="仅发送你在此填写的内容" />
        </label>
        <div class="tf-row tf-between">
          <span class="ux-caption">{{ text.length }} / 2000</span>
          <button class="tf-btn primary" :disabled="!device.targets.includes(target) || !text.trim()"
            @click="preview = { deviceId: device.id, fingerprint: device.fingerprint, target, text: text.trim() }">核对消息</button>
        </div>
      </template>
    </template>
    <template v-else-if="choice">
      <div class="tf-row tf-between">
        <h3 class="ux-section-title">导入转写</h3>
        <button class="tf-link" @click="viewList(date)"><ArrowLeft :size="15"/>会议列表</button>
      </div>
      <div>
        <strong>{{ choice.source.title }}</strong>
        <p class="ux-caption">{{ dateTime(choice.source.heldAt) }}</p>
      </div>
      <p v-if="!reviewed" class="tf-alert" role="alert">会议列表已过期或项目绑定已变更，请返回会议列表重新选择。</p>
      <template v-else>
        <p v-if="pinned || choice.source.bindingId" class="import-project">关联项目 · <strong>{{ reviewed.project?.name }}</strong></p>
        <label v-else class="tf-field"><span>关联项目</span>
          <select v-model="project" @change="consent = allowModel = false">
            <option disabled value="">选择你管理的项目</option>
            <option v-for="item in projects" :key="item.id" :value="item.id">{{ item.name }}</option>
          </select>
        </label>
        <p class="tf-hint"><LockKeyhole :size="14"/> 仅将这场会议的转写导入工作台。草稿仅你可见，发布和派单都需另行确认。排队最多 30 分钟。</p>
        <label class="tf-check"><input v-model="consent" type="checkbox"/>我已获得转写内容的导入授权</label>
        <label class="tf-check"><input v-model="allowModel" type="checkbox"/>允许使用组织配置的模型整理内容</label>
        <div class="tf-buttons">
          <button class="tf-btn primary" :disabled="!consent || !projects.some(p => p.id === project)" @click="capture">生成私密草稿</button>
        </div>
      </template>
    </template>
    <template v-else-if="canUse(device, 'LIST')">
      <div class="tf-row tf-between">
        <h3 class="ux-section-title">WeLink 会议</h3>
        <button v-if="!projectId && canUse(device, 'SEND')" class="tf-link" @click="composing = true"><Send :size="15"/>发送消息</button>
      </div>
      <label v-if="!projectId && list?.meetings.length && projects.length" class="tf-field">绑定会议到项目
        <select v-model="bindingProject" @change="error = ''">
          <option value="">暂不绑定，仅查看或导入</option>
          <option v-for="item in projects" :key="item.id" :value="item.id">{{ item.name }}</option>
        </select>
      </label>
      <p v-if="pinned">绑定到「<strong>{{ pinned.name }}</strong>」。单次绑定优先于周期绑定。<template v-if="device.meetingSource === 'CLI'">绑定整个周期后，可展开「会后自动处理」授权导入转写。</template><template v-else>每场会议的转写都需你另行确认后才会导入。</template></p>
      <div class="tf-row list-query">
        <label class="tf-field"><span>会议日期</span>
          <input v-model="date" type="date" min="1970-01-01" @change="error = ''"/>
        </label>
        <button class="tf-btn primary" :disabled="!date || fetching" @click="queue(device.id, { kind: 'LIST', date, confirmed: true })">
          <CalendarDays :size="15"/>获取会议列表
        </button>
      </div>
      <p v-if="fetching" role="status">正在等待桌面助手返回列表，可以先关闭窗口。</p>
      <template v-else-if="list">
        <p v-if="!list.meetings.length" class="tf-meta">当天没有可导入的会议。请切换日期或检查电脑上的 WeLink 数据源。</p>
        <template v-else>
          <p v-if="directory && !projects.length" class="tf-alert">你还没有可管理的项目。请联系组织管理员分配项目后再导入转写。</p>
          <div class="tf-stack results" :class="{ picker: pinned }">
            <div v-for="row in rows" :key="row.source.id" class="tf-row tf-between source">
              <div class="source-info">
                <strong>{{ row.source.title }}</strong>
                <p class="ux-caption">{{ dateTime(row.source.heldAt) }}<template v-if="row.source.seriesId"> · 周期会议</template></p>
                <p v-if="row.occurrence" class="binding" role="status">已绑定本次 · {{ row.occurrence.name }}</p>
                <p v-if="row.series" class="binding" role="status">已绑定整个周期 · {{ row.series.name }}</p>
                <p v-if="row.unavailable" class="tf-alert">原项目已停用或你已无管理权限。请在可管理的项目中重新绑定本次会议。</p>
                <p v-else-if="pinned && row.occurrence && row.occurrence.id !== pinned.id" class="tf-meta">如需更改本次绑定，请先到原项目解除。</p>
              </div>
              <div v-if="directory && (row.canBindOccurrence || row.canBindSeries || (row.canImport && canUse(device, 'IMPORT')))" class="tf-row">
                <button v-if="row.canBindOccurrence" class="tf-btn" @click="bindMeeting(row.source, 'OCCURRENCE')">绑定本次</button>
                <button v-if="row.canBindSeries" class="tf-btn" @click="bindMeeting(row.source, 'SERIES')">绑定整个周期</button>
                <button v-if="row.canImport && canUse(device, 'IMPORT')" :class="pinned ? 'tf-link' : 'tf-btn'"
                  @click="selectMeeting(row)">导入转写</button>
              </div>
              <WeLinkSeriesAutomation v-if="directory && row.seriesBinding?.automation" :key="row.seriesBinding.id"
                :tenant="directory.tenant.id" :device="device" :binding="row.seriesBinding" :before="row.source.heldAt" :upcoming="row.source.id === nextRecap"
                @refresh="emit('refresh')" @meeting="emit('meeting', $event)"/>
            </div>
          </div>
          <details v-if="pinned && rows.some(row => !row.source.seriesId)">
            <summary>为什么有些会议只能绑定本次？</summary>
            <p v-if="device.meetingSource === 'CLI'">周期会议需要固定的周期编号，请让管理员核对本机 WeLink 连接器返回的 <code>seriesId</code>。</p>
            <p v-else>纯文本转写只支持单次绑定。要绑定整个周期，请确认同一周期的 JSON 转写文件包含相同的周期编号（<code>seriesId</code>），或请管理员核对 WeLink 接口返回的周期编号。</p>
          </details>
        </template>
      </template>
      <p v-else class="tf-meta">会议列表仅你可见，最多保留 20 分钟。<template v-if="directory">选中会议后再导入转写。</template></p>
      <details v-if="!fetching && !list?.meetings.length && device.meetingSource === 'CLI'">
        <summary>没有找到会议？</summary>
        <p>请确认这台电脑上的 WeLink CLI 已登录配对时的账号，并核对会议日期及转写权限。</p>
      </details>
      <details v-else-if="!fetching && !list?.meetings.length && device.meetingSource === 'EXPORT'">
        <summary>如何准备转写文件？</summary>
        <p>在电脑上的助手设置中查看转写文件夹，将获授权的 UTF-8 文本放入其中。按会议日期、时间和主题命名，例如 <code>2026-03-15_0930_产品周会.txt</code>，再查询对应日期。</p>
      </details>
    </template>
    <p v-else class="tf-alert">当前设备未启用可用操作。请在电脑上检查助手配置。</p>
    <p v-if="error" role="alert" class="tf-error">{{ error }}</p>
  </section>
</template>

<style scoped>
.list-query { align-items: end; }
.list-query label { flex: 1 1 144px; }
.list-query button { min-height: 39px; }
.results:has(.series-automation[open]) { max-height: none; }
.results { max-height: max(180px, 40dvh); overflow-y: auto; padding: 4px; }
.picker { container-type: inline-size; }
.source-info { flex: 1 1 160px; min-width: 0; }
.source > .tf-row { max-width: 100%; }
.binding { color: var(--el-color-primary); }
@container (max-width: 400px) {
  .picker .source-info { flex-basis: 100%; }
}
.tf-pre { max-height: 32dvh; overflow: auto; }
</style>
