<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { Paperclip, Sparkles, X } from 'lucide-vue-next'
import { requestId } from './api'
import { uploadRecording } from './transcriptions'
import { memberOptions } from './directory'
import { defaultScope, inScope, message, recordingTypes, timeZone, toInstant, toLocal, transcriptTypes, validateAttachment } from './formSupport'
import { meetingApi, type Meeting } from './meetingApi'
import type { Directory, Project } from './types'
import ScopeFields from './ScopeFields.vue'

const props = defineProps<{ tenant: string; directory: Directory; actor: string; project?: Project }>()
const emit = defineEmits<{ captured: [meeting: Meeting]; queued: [id: string]; close: [] }>()
const initial = props.project ? { unitId: props.project.unitId, projectId: props.project.id } : defaultScope(props.directory, props.actor)
const unitId = ref(initial.unitId)
const projectId = ref(initial.projectId)
const text = ref('')
const title = ref('')
const held = ref(toLocal(new Date().toISOString()))
const participants = ref<string[]>([])
const consent = ref(false)
const agenda = ref('')
const allowModel = ref(true)
const failure = ref('')
const busy = ref(false)
const recording = ref(false)
const attachment = ref<File>()
const picker = ref<HTMLInputElement>()
const accept = [...recordingTypes, ...transcriptTypes].map(ext => '.' + ext).join(',')
const automaticTitle = computed(() => attachment.value?.name.replace(/\.[^.]+$/, '').slice(0, 200)
  || text.value.trim().split('\n')[0].replace(/^#+\s*/, '').slice(0, 40))
const people = computed(() => memberOptions(inScope(props.directory, unitId.value, projectId.value)
  .filter(m => m.username !== props.actor)))
watch(people, () => {
  participants.value = participants.value.filter(id => people.value.some(m => m.value === id))
})

let key = requestId()
watch([attachment, unitId, projectId, text, title, held, participants, consent, agenda, allowModel], () => {
  key = requestId()
}, { deep: true })

function changeFile(file?: File) {
  failure.value = ''
  consent.value = recording.value = false
  attachment.value = undefined
  try {
    if (file) {
      recording.value = validateAttachment(file)
      attachment.value = file
    }
  } catch (e) { failure.value = message(e) }
  if (picker.value) picker.value.value = ''
}

async function capture() {
  if (busy.value) return
  busy.value = true
  failure.value = ''
  try {
    const data = {
      unitId: unitId.value, projectId: projectId.value, title: title.value.trim() || automaticTitle.value,
      heldAt: toInstant(held.value), participants: participants.value, agenda: agenda.value.trim(), text: text.value,
      allowModel: allowModel.value, requestId: key, consent: consent.value,
    }
    if (recording.value && attachment.value) {
      const receipt = await uploadRecording(props.tenant, data, attachment.value)
      emit('queued', receipt.id)
    } else {
      emit('captured', await meetingApi.capture(props.tenant, data, attachment.value))
    }
  } catch (e) { failure.value = message(e) } finally { busy.value = false }
}
</script>

<template>
  <el-drawer :model-value="true" append-to-body title="整理会议" class="tf-drawer" size="min(640px, 100vw)"
    :close-on-click-modal="false" :close-on-press-escape="!busy" :show-close="!busy" :before-close="() => emit('close')">
    <div class="tf-form tf-stack" :inert="busy">
      <div class="tf-row tf-between">
        <strong>会议记录</strong>
        <input ref="picker" type="file" hidden :accept="accept" aria-label="选择会议文件" @change="changeFile(picker?.files?.[0])" />
        <button v-if="!attachment" class="tf-link" :disabled="!!text.trim()" @click="picker?.click()">
          <Paperclip :size="15" />上传文件
        </button>
      </div>
      <div v-if="attachment" class="tf-card tf-row tf-between">
        <span>{{ attachment.name }} · {{ attachment.size < 1024 ? attachment.size + ' B' : attachment.size < 1048576 ? (attachment.size / 1024).toFixed(1) + ' KiB' : (attachment.size / 1048576).toFixed(1) + ' MiB' }}</span>
        <button class="tf-link" title="移除文件" aria-label="移除文件" @click="changeFile()"><X :size="17" /></button>
      </div>
      <template v-else>
        <textarea v-model="text" class="tf-input" rows="6" maxlength="100000" aria-label="会议原文"
          placeholder="粘贴会议记录，保留原文中的时间、发言人和待办。可用 [时:分:秒] 姓名：发言内容。" />
        <p class="tf-meta">支持 TXT、MD、SRT、VTT（1 MiB 以内）和 MP3、WAV、M4A、MP4、MOV、MKV（100 MiB、12 小时以内）。</p>
      </template>
      <label v-if="recording" class="tf-check tf-alert"><input v-model="consent" type="checkbox" />
        已向参会人说明录制、转写和组织留存政策，并获得同意。
      </label>
      <div class="tf-grid">
        <label class="tf-field"><span>会议主题</span>
          <input v-model="title" maxlength="200" :placeholder="automaticTitle || '可从文件名或首行提取'" />
        </label>
        <label class="tf-field"><span>会议时间</span>
          <input v-model="held" type="datetime-local" :title="timeZone" />
        </label>
      </div>
      <ScopeFields :fixed="!!project" v-model:unit-id="unitId" v-model:project-id="projectId" :directory="directory" />
      <div class="tf-field"><span>参会人（发布后可见原文和纪要）</span>
        <el-select-v2 v-model="participants" :options="people" multiple clearable filterable collapse-tags collapse-tags-tooltip
          aria-label="参会人" placeholder="可选，默认仅自己" no-match-text="未找到成员" no-data-text="该范围内没有可选成员" />
      </div>
      <details>
        <summary>补充议程</summary>
        <textarea v-model="agenda" class="tf-input" rows="3" maxlength="4000" aria-label="会议议程" />
      </details>
      <label class="tf-check"><input v-model="allowModel" type="checkbox" />允许使用组织配置的模型整理内容</label>
    </div>
    <template #footer>
      <div class="tf-form tf-stack">
        <p v-if="failure" role="alert" class="tf-error">{{ failure }}</p>
        <div class="tf-row tf-between">
          <span class="tf-meta" role="status">{{ busy ? recording ? '正在上传，保存后可离开页面…' : '正在整理会议记录…' : '草稿仅自己可见，确认后才会发布。' }}</span>
          <button class="tf-btn primary" :disabled="busy || !(text.trim() || attachment) || (recording && !consent)" @click="capture">
            <Sparkles :size="16" />{{ recording ? '上传并后台转写' : '生成纪要草稿' }}
          </button>
        </div>
      </div>
    </template>
  </el-drawer>
</template>
