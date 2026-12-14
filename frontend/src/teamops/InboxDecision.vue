<script setup lang="ts">
import { ref, shallowRef, watch } from 'vue'
import { ElMessage } from 'element-plus'
import DecisionRecord from './DecisionRecord.vue'
import { get } from './api'
import { message } from './formSupport'
import type { Directory } from './types'
import type { TaskRef } from './personal'
import { decisionLabel, type DecisionDetail } from './decisions'

const props = defineProps<{ actor: string; selected: TaskRef; revision?: string }>()
const emit = defineEmits<{ close: []; changed: []; task: [target: TaskRef] }>()
const entry = shallowRef<{ detail: DecisionDetail; directory: Directory }>()
const issue = ref('')
const retry = ref(0)
watch([() => props.revision, retry], async (_, __, invalidate) => {
  let stale = false
  invalidate(() => { stale = true })
  const { tenantId, id } = props.selected
  try {
    const [detail, directory] = await Promise.all([
      get<DecisionDetail>(tenantId, '/decisions/' + encodeURIComponent(id)),
      get<Directory>(tenantId, '/directory'),
    ])
    if (stale) return
    entry.value = { detail, directory }
    issue.value = ''
  } catch (error) {
    if (stale) return
    // Keep an edit intact across transient network failures. Revoke on access loss.
    if ([401, 403, 404].includes((error as { status?: number }).status || 0)) entry.value = undefined
    issue.value = message(error)
  }
}, { immediate: true })
function saved(result: DecisionDetail) {
  ElMessage.success('决策已更新 · ' + decisionLabel(result.decision))
  emit('changed')
}
</script>

<template>
  <el-drawer :model-value="true" class="tf-drawer" append-to-body size="min(620px, 100vw)"
    title="处理决策" @close="emit('close')">
    <p v-if="issue" role="alert" class="team-alert">{{ issue }}
      <button class="team-link" @click="retry++">重试</button>
    </p>
    <DecisionRecord v-if="entry" :actor="actor" :directory="entry.directory" :detail="entry.detail"
      @refresh="retry++" @updated="saved" @open="emit('task', { tenantId: selected.tenantId, id: $event })"/>
    <p v-else-if="!issue" class="team-empty" role="status">正在核对决策权限…</p>
  </el-drawer>
</template>

<style scoped>
.record { padding: 0; }
</style>
