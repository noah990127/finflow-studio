<script setup lang="ts">
import { onBeforeUnmount, ref, watch } from 'vue'
import { Monitor } from 'lucide-vue-next'
import { api, type BrowserExecutionProgress, type FixedRun } from '../api/client'
import { browserProgressSteps, progressStepState } from '../domain/progressSteps'

const props = defineProps<{ projectId: string; sessionId: string; run: FixedRun }>()
const emit = defineEmits<{ summary: [text: string]; openViewer: [taskId: string] }>()
const records = ref<BrowserExecutionProgress[]>([]), error = ref(''), loading = ref(true)
let generation = 0, timer: ReturnType<typeof setTimeout> | undefined
async function refresh() {
  clearTimeout(timer)
  const current = ++generation
  try {
    const next = await api.browserExecutionProgress(props.projectId, props.sessionId, props.run.id)
    if (current !== generation) return
    records.value = next; error.value = ''
    emit('summary', next.map(r => r.summary).filter(Boolean).join('；'))
  } catch {
    if (current === generation) error.value = '进展暂时无法读取，已显示的记录可能尚未更新。'
  } finally {
    if (current === generation) {
      loading.value = false
      if (['QUEUED', 'RUNNING', 'WAITING_INPUT', 'CANCEL_REQUESTED'].includes(props.run.status) || error.value)
        timer = setTimeout(() => void refresh(), 4000)
    }
  }
}
watch(() => `${props.projectId}:${props.sessionId}:${props.run.id}`, () => {
  generation++; clearTimeout(timer); records.value = []; error.value = ''; loading.value = true; emit('summary', '')
  void refresh()
}, { immediate: true })
watch(() => props.run.status, () => void refresh())
onBeforeUnmount(() => { generation++; clearTimeout(timer) })
</script>

<template>
  <section class="browser-execution-progress" aria-label="浏览器执行进展">
    <p class="run-context">最近执行 · {{ new Date(run.createdAt).toLocaleString() }}</p>
    <p v-if="error" role="status">{{ error }} <button @click="refresh">刷新进展</button></p>
    <p v-if="loading && !records.length">正在读取执行进展</p>
    <p v-else-if="!records.length">{{ run.status === 'QUEUED' ? '等待开始执行' : '暂无分阶段执行记录，详情可查看对话。' }}</p>
    <div v-for="record in records" :key="record.taskId">
      <button v-if="record.remoteViewer?.available" class="viewer-link" @click="emit('openViewer',record.taskId)"><Monitor :size="14"/> 查看实时浏览器</button>
      <p v-if="!record.phases.length">{{ record.summary }}</p>
      <ul v-else class="browser-operation-log" aria-label="浏览器执行记录">
        <li v-for="entry in browserProgressSteps(record.phases)" :key="entry.id">
          <div><span>{{ entry.title }}</span><strong :class="progressStepState(entry).tone">{{ progressStepState(entry).label }}</strong></div>
          <p v-if="entry.detail">{{ entry.detail }}</p>
        </li>
      </ul>
    </div>
  </section>
</template>

<style scoped>
.browser-execution-progress{padding:4px 0 8px;font-size:12px;color:#748399;line-height:1.6}
.run-context{font-size:11px;color:#8996a7;margin:6px 0 0}
button{border:0;background:none;color:#236dcc;font:inherit;cursor:pointer;padding:0 4px}.viewer-link{display:inline-flex;align-items:center;gap:5px;margin:5px 0}
.browser-operation-log{list-style:none;margin:10px 0 0;padding:0}.browser-operation-log li{padding:9px 0;border-bottom:1px solid #edf0f4}.browser-operation-log li:last-child{border-bottom:0}.browser-operation-log li>div{display:flex;gap:12px;align-items:baseline;justify-content:space-between}.browser-operation-log li>div>span{color:#43566d}.browser-operation-log strong{font-size:11px;font-weight:500}.browser-operation-log strong.succeeded{color:#29816b}.browser-operation-log strong.failed{color:#b65858}.browser-operation-log strong.running{color:#236dcc}.browser-operation-log p{margin:4px 0 0;overflow-wrap:anywhere}
</style>
