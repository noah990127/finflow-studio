<script setup lang="ts">
import { computed, ref, shallowRef } from 'vue'
import { ArrowLeft, CalendarDays, LockKeyhole, Send } from 'lucide-vue-next'
import { message, toLocal } from './formSupport'
import { dateTime } from './labels'
import type { Directory } from './types'
import {
  canUse, importCommand, importProjects, pending, sendCommand, usableList,
  type DesktopDevice, type DesktopJob, type MeetingSource, type MessagePreview,
} from './welink'

// The parent keys this form by desktop. Draft text and consent never follow a device switch.
const props = defineProps<{
  device: DesktopDevice; jobs: DesktopJob[]; directory: Directory; now: number
  queue: (deviceId: string, command: object) => Promise<boolean>
}>()
const date = ref(toLocal(new Date().toISOString()).slice(0, 10))
const projects = computed(() => importProjects(props.directory))
const list = computed(() => props.jobs.find(job => job.date === date.value && usableList(job, props.device, props.now)))
const fetching = computed(() => props.jobs.some(job => job.deviceId === props.device.id && job.kind === 'LIST'
  && job.date === date.value && pending(job)))
const choice = shallowRef<{ listJobId: string; source: MeetingSource }>()
const project = ref('')
const consent = ref(false)
const allowModel = ref(false)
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

function selectMeeting(source: MeetingSource) {
  if (!list.value) return
  choice.value = { listJobId: list.value.id, source }
  project.value = projects.value.length === 1 ? projects.value[0].id : ''
  consent.value = allowModel.value = false
  error.value = ''
}

async function capture() {
  if (!choice.value) return
  try {
    const command = importCommand(props.device, props.jobs, props.directory, choice.value.listJobId,
      choice.value.source.id, project.value, consent.value, allowModel.value)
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
    <template v-if="composing && canUse(device, 'SEND')">
      <div class="tf-row tf-between">
        <h3 class="ux-section-title">{{ preview ? '核对消息' : '发送消息' }}</h3>
        <button v-if="canUse(device, 'LIST')" class="tf-link" @click="viewList(date)"><ArrowLeft :size="15"/>会议列表</button>
      </div>
      <template v-if="preview">
        <div class="tf-card tf-stack">
          <p>通过 <strong>{{ device.name }}</strong> 发给 <strong>{{ preview.target }}</strong></p>
          <p class="tf-pre">{{ preview.text }}</p>
        </div>
        <p>请在电脑上核实别名对应的联系人或群。确认后，工作台会将消息交给桌面助手发送，排队最多 10 分钟。</p>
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
      <label class="tf-field"><span>关联项目</span>
        <select v-model="project">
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
    <template v-else-if="canUse(device, 'LIST')">
      <div class="tf-row tf-between">
        <h3 class="ux-section-title">WeLink 会议</h3>
        <button v-if="canUse(device, 'SEND')" class="tf-link" @click="composing = true"><Send :size="15"/>发送消息</button>
      </div>
      <div class="tf-row list-query">
        <label class="tf-field"><span>会议日期</span>
          <input v-model="date" type="date" min="1970-01-01" />
        </label>
        <button class="tf-btn primary" :disabled="!date || fetching" @click="queue(device.id, { kind: 'LIST', date, confirmed: true })">
          <CalendarDays :size="15"/>获取会议列表
        </button>
      </div>
      <p v-if="fetching" role="status">正在等待桌面助手返回列表，可以先关闭窗口。</p>
      <template v-else-if="list">
        <p v-if="!list.meetings.length" class="tf-meta">当天没有可导入的会议。请切换日期或检查电脑上的 WeLink 数据源。</p>
        <template v-else>
          <p v-if="!projects.length" class="tf-alert">你还没有可管理的项目。请联系组织管理员分配项目后再导入转写。</p>
          <div class="tf-stack results">
            <div v-for="item in list.meetings" :key="item.id" class="tf-row tf-between source">
              <div>
                <strong>{{ item.title }}</strong>
                <p class="ux-caption">{{ dateTime(item.heldAt) }}</p>
              </div>
              <button v-if="projects.length && canUse(device, 'IMPORT')" class="tf-btn" @click="selectMeeting(item)">导入转写</button>
            </div>
          </div>
        </template>
      </template>
      <p v-else class="tf-meta">工作台只向你展示当天的会议主题和时间，列表最多保留 20 分钟。选中会议后再导入转写。</p>
      <details v-if="!fetching && !list?.meetings.length">
        <summary>如何准备转写文件？</summary>
        <p>使用默认配置时，在电脑上的助手设置中查看转写文件夹，将获授权的 UTF-8 文本放入其中。按会议日期、时间和主题命名，例如 <code>2026-03-15_0930_产品周会.txt</code>，再查询对应日期。</p>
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
.results { max-height: max(180px, 40dvh); overflow-y: auto; padding: 4px; }
.source > div { flex: 1 1 150px; min-width: 0; }
.tf-pre { max-height: 32dvh; overflow: auto; }
</style>
