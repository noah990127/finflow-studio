<script setup lang="ts">
import { onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { dateTime } from './labels'
import { message } from './formSupport'
import { listRecordings, changeRecording, type RecordingStatus } from './transcriptions'

const props = defineProps<{ tenant: string; revision: number; submitted: string }>()
const emit = defineEmits<{ refresh: [] }>()
const jobs = shallowRef<RecordingStatus[]>([])
const cancelling = ref('')
const saving = ref(false)
const error = ref('')
const readError = ref(false)
const labels = { UPLOADING: '保存中', QUEUED: '等待转写', RUNNING: '正在转写', RETRY: '等待自动续转', PAUSED: '转写已暂停' }
let timer: number | undefined
let generation = 0
let stopped = false

async function load() {
  if (stopped) return
  const seq = ++generation
  window.clearTimeout(timer)
  try {
    const result = await listRecordings(props.tenant)
    if (generation !== seq) return
    const removed = jobs.value.some(j => !result.some(item => item.id === j.id))
    jobs.value = result
    readError.value = false
    if (removed) emit('refresh')
    if (result.length) timer = window.setTimeout(load, result.every(j => j.state === 'PAUSED') ? 30000 : 5000)
  } catch {
    if (generation !== seq) return
    jobs.value = []
    readError.value = true
    timer = window.setTimeout(load, 15000)
  }
}

async function change(id: string, action: 'cancel' | 'resume') {
  if (saving.value) return
  saving.value = true
  error.value = ''
  try {
    await changeRecording(props.tenant, id, action)
  } catch (e) { error.value = message(e) }
  finally {
    saving.value = false
    cancelling.value = ''
    await load()
  }
}

watch(() => [props.revision, props.submitted], load, { immediate: true })
onBeforeUnmount(() => { stopped = true; generation++; window.clearTimeout(timer) })
</script>

<template>
  <section v-if="jobs.length || error || readError" aria-label="录音转写" class="tf-card tf-stack">
    <div v-if="jobs.length" class="tf-row tf-between">
      <strong>后台转写 · {{ jobs.length }}</strong>
      <span class="tf-meta">可以离开，完成后草稿会出现在会议列表</span>
    </div>
    <div v-for="job in jobs" :key="job.id" class="tf-row tf-between job">
      <div>
        <strong>{{ job.title }}</strong>
        <p role="status" class="tf-meta">
          {{ labels[job.state] }}<template v-if="job.seconds"> · 已保存至 {{ Math.floor(job.seconds / 60) }} 分 {{ job.seconds % 60 }} 秒</template>
          <template v-if="job.state === 'RETRY'"> · {{ dateTime(job.nextAttempt) }} 重试</template>
          <template v-if="job.state === 'PAUSED'"> · 请检查录音、转写服务和模型，可在 {{ dateTime(job.expiresAt) }} 前继续</template>
        </p>
      </div>
      <div v-if="job.state !== 'UPLOADING'" class="tf-row">
        <template v-if="cancelling === job.id">
          <span class="tf-meta">删除此录音和已转写内容？</span>
          <button class="tf-link" :disabled="saving" @click="cancelling = ''">保留</button>
          <button class="tf-link" :disabled="saving" @click="change(job.id, 'cancel')">确认删除</button>
        </template>
        <template v-else>
          <button v-if="job.state === 'RETRY' || job.state === 'PAUSED'" class="tf-link"
            :disabled="saving" @click="change(job.id, 'resume')">立即继续</button>
          <button class="tf-link" :disabled="saving" @click="cancelling = job.id">取消转写</button>
        </template>
      </div>
    </div>
    <p v-if="error" role="alert" class="tf-error">{{ error }} <button class="tf-link" @click="error = ''">关闭</button></p>
    <p v-if="readError" role="alert" class="tf-error">转写状态暂时无法读取。<button class="tf-link" @click="load">重试</button></p>
  </section>
</template>

<style scoped>
.job > div { min-width: 0; overflow-wrap: anywhere; }
.job strong { font-size: 14px; }
</style>
