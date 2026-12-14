<script setup lang="ts">
import { computed, onBeforeUnmount, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { write } from './api'
import { inScope, message, person } from './formSupport'
import { dateTime } from './labels'
import type { Meeting, Suggestion } from './meetingApi'
import type { Directory, TaskDetail, TaskInput } from './types'

const props = defineProps<{ meeting: Meeting; directory: Directory; actor: string; items: Suggestion[] }>()
const emit = defineEmits<{ close: []; refresh: [] }>()
const scope = inScope(props.directory, props.meeting.unitId, props.meeting.projectId)
const original = new Map(props.meeting.segments.map(s => [s.id, s]))
// Freeze the exact proposed rows for review. A revision refresh must not replace them mid-save.
const rows = ref(props.items.slice(0, 20).map(item => {
  const member = scope.find(m => m.username === item.owner)
  const owner = member && member.username !== props.actor ? member.username : ''
  const body: TaskInput = {
    title: item.title, description: item.description, priority: item.priority, criteria: item.criteria, dueAt: item.dueAt,
    unitId: props.meeting.unitId, projectId: props.meeting.projectId, meetingId: props.meeting.id,
    segmentId: item.segmentId, owner, reviewer: props.actor, confirmed: false,
  }
  return { body, selected: true, saved: false, error: '', source: original.get(item.segmentId) }
}))
const pending = computed(() => rows.value.filter(row => row.selected && !row.saved))
const saved = computed(() => rows.value.filter(row => row.saved).length)
const busy = ref(false)
let mounted = true
onBeforeUnmount(() => { mounted = false })

async function save() {
  if (busy.value || !pending.value.length) return
  busy.value = true
  let hasError = false
  const tenant = props.directory.tenant.id
  for (const row of pending.value) {
    if (!mounted) break
    row.error = ''
    try {
      await write<TaskDetail>(tenant, '/tasks', row.body)
      row.saved = true
    } catch (e) {
      hasError = true
      row.error = message(e)
      const status = (e as { status?: number }).status
      // Stop on authorization or delivery uncertainty. Identical commands retain their retry key.
      if (!status || status === 403 || status === 401 || status >= 500) break
    }
  }
  busy.value = false
  if (!mounted) return
  emit('refresh')
  if (!hasError) {
    ElMessage.success('已保存 ' + saved.value + ' 份草稿，待核对派发')
    emit('close')
  }
}
</script>

<template>
  <el-dialog :model-value="true" append-to-body title="批量保存任务草稿" width="min(660px, 95vw)" top="5vh"
    :close-on-click-modal="false" :show-close="!busy" :close-on-press-escape="!busy" :before-close="() => emit('close')">
    <div class="tf-form tf-stack">
      <p class="tf-hint">草稿和引用片段将对当前范围的管理人员可见。保存后仍须逐项确认派发，此时不会通知建议的负责人。</p>
      <p v-if="rows.length === 20" class="tf-meta">每批最多核对 20 项，其余建议保留在原会议中。</p>
      <div class="tf-stack batch-items">
        <div v-for="row in rows" :key="row.body.segmentId" class="tf-card">
          <label class="tf-check">
            <input v-model="row.selected" type="checkbox" :disabled="busy || row.saved" />
            <strong>{{ row.body.title }}</strong>
            <span v-if="row.saved" class="tf-chip done">已保存</span>
          </label>
          <p class="tf-meta">{{ row.body.owner ? person(directory, row.body.owner) + '（' + row.body.owner + '）' : '负责人待确认' }} · {{ row.body.dueAt ? dateTime(row.body.dueAt) : '期限待确认' }}</p>
          <blockquote v-if="row.source">{{ row.source.at }} {{ row.source.speaker }}　{{ row.source.text }}</blockquote>
          <p v-if="row.error" class="tf-error" role="alert">{{ row.error }}</p>
        </div>
      </div>
    </div>
    <template #footer>
      <div class="tf-form tf-buttons">
        <button class="tf-btn" :disabled="busy" @click="emit('close')">关闭</button>
        <button class="tf-btn primary" :disabled="busy || !pending.length" @click="save">
          {{ busy ? '已保存 ' + saved + ' 项' : '保存 ' + pending.length + ' 份草稿' }}
        </button>
      </div>
    </template>
  </el-dialog>
</template>

<style scoped>
.batch-items { max-height: 55dvh; overflow: auto; }
.tf-card p { margin-block: 7px; }
</style>
