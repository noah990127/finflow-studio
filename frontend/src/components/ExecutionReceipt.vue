<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { executionStatus } from '../domain/executionExperience'
import type { FixedRun } from '../api/client'
const props = defineProps<{ run: FixedRun; runs?: FixedRun[] }>()
const historyOpen = ref(false)
const selectedId = ref('')
const activeRun = computed(() => props.runs?.find(r => r.id === selectedId.value) ?? props.run)
watch(() => props.run.id, () => { selectedId.value = ''; historyOpen.value = false })
const status = computed(() => executionStatus(activeRun.value.status))
const quality = computed(() => activeRun.value.quality?.status === 'PASSED' ? '自动检查通过' : activeRun.value.quality?.status === 'FAILED' ? '自动检查未通过' : '')
</script>
<template>
  <details class="execution-receipt work-disclosure" aria-label="执行记录" :open="historyOpen" @toggle="historyOpen = ($event.target as HTMLDetailsElement).open">
    <summary>执行记录</summary>
    <label v-if="runs && runs.length > 1" class="receipt-history">查看执行记录<select v-model="selectedId" aria-label="查看执行记录"><option value="">最近执行 · {{ new Date(run.createdAt).toLocaleString() }}</option><option v-for="item in runs.filter(r => r.id !== run.id)" :key="item.id" :value="item.id">{{ new Date(item.createdAt).toLocaleString() }} · {{ item.id.slice(0, 8) }}</option></select></label>
    <div class="receipt-line"><span>{{ status }}<template v-if="quality"> · {{ quality }}</template></span></div>
  </details>
</template>
<style scoped>
.execution-receipt{color:#64748b}
.receipt-history{display:flex;align-items:center;gap:10px;margin-bottom:8px}
.receipt-history select{max-width:300px;min-width:0;font:inherit;color:#334155;border:1px solid #dbe3ee;border-radius:6px;padding:8px;background:white;box-sizing:border-box}
</style>

<style scoped src="../styles/workDisclosure.css"></style>
