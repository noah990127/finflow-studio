<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { executionStatus } from '../domain/executionExperience'
import { api, type FixedRun, type ExecutionReview } from '../api/client'
const props = defineProps<{ projectId: string; sessionId: string; run: FixedRun; runs?: FixedRun[] }>()
const emit = defineEmits<{ saved: [] }>()
const historyOpen = ref(false)
const selectedId = ref('')
const activeRun = computed(() => props.runs?.find(r => r.id === selectedId.value) ?? props.run)
watch(() => props.run.id, () => { selectedId.value = ''; historyOpen.value = false })
const reviews = ref<ExecutionReview[]>([]), feedbackOpen = ref(false), note = ref(''), error = ref(''), busy = ref(false), loaded = ref(false)
let generation = 0
const requestId = ref(crypto.randomUUID())
const formKind = ref<'FEEDBACK'|'VERIFICATION'>('FEEDBACK')
const selectedOutcome = ref('UNKNOWN')
const needsVerification = computed(() => ['FAILED','CANCELED'].includes(activeRun.value.status) && /可能已经|尚未核实|先.*核验|不能自动重放/.test(activeRun.value.resumeBlockedReason || '') && !['CONFIRMED','NOT_CONFIRMED'].includes(verification.value?.outcome || ''))
watch([note,selectedOutcome], () => { requestId.value = crypto.randomUUID() })
const verification = computed(() => reviews.value.find(r => r.kind === 'VERIFICATION'))
const outcomeLabel: Record<string, string> = { CONFIRMED: '已确认结果符合预期', NOT_CONFIRMED: '已确认未达到预期', UNKNOWN: '仍无法确认结果' }
const status = computed(() => executionStatus(activeRun.value.status))
const quality = computed(() => activeRun.value.quality?.status === 'PASSED' ? '自动检查通过' : activeRun.value.quality?.status === 'FAILED' ? '自动检查未通过' : '')
watch(() => `${props.projectId}:${props.sessionId}:${activeRun.value.id}`, async () => {
  const current = ++generation; reviews.value = []; feedbackOpen.value = false; error.value = ''; loaded.value = false; busy.value = false
  try { const result = await api.executionReviews(props.projectId, props.sessionId, activeRun.value.id); if (current === generation) { reviews.value = result; loaded.value = true } }
  catch (e) { if (current === generation) error.value = e instanceof Error ? e.message : '记录加载失败' }
}, { immediate: true })
function openFeedback() { formKind.value='FEEDBACK'; feedbackOpen.value = true; note.value = ''; requestId.value = crypto.randomUUID(); error.value = '' }
function openVerification() { openFeedback(); formKind.value='VERIFICATION'; selectedOutcome.value='UNKNOWN' }
async function save() {
  const current = generation; busy.value = true; error.value = ''
  try {
    const result = await api.saveExecutionReview(props.projectId, props.sessionId, activeRun.value.id, { requestId: requestId.value, kind: formKind.value, outcome: formKind.value === 'VERIFICATION' ? selectedOutcome.value : 'RECEIVED', note: note.value.trim() })
    if (current === generation) { reviews.value = [result, ...reviews.value.filter(r => r.id !== result.id)]; feedbackOpen.value = false; historyOpen.value = false; emit('saved') }
  } catch (e) { if (current === generation) error.value = e instanceof Error ? e.message : '保存失败，请重试' }
  finally { if (current === generation) busy.value = false }
}
</script>
<template>
  <details class="execution-receipt work-disclosure" aria-label="执行记录与反馈" :open="historyOpen" @toggle="historyOpen = ($event.target as HTMLDetailsElement).open">
    <summary>执行记录与反馈</summary>
    <label v-if="runs && runs.length > 1" class="receipt-history">查看执行记录<select v-model="selectedId" aria-label="查看执行记录"><option value="">最近执行 · {{ new Date(run.createdAt).toLocaleString() }}</option><option v-for="item in runs.filter(r => r.id !== run.id)" :key="item.id" :value="item.id">{{ new Date(item.createdAt).toLocaleString() }} · {{ item.id.slice(0, 8) }}</option></select></label>
    <div class="receipt-line"><span>{{ status }}<template v-if="quality"> · {{ quality }}</template></span><span class="receipt-actions"><button v-if="needsVerification && loaded" class="text-button" @click="openVerification">登记已核对的结果</button><button class="text-button" @click="openFeedback">反馈问题</button></span></div>
    <p v-if="verification" class="receipt-verification">用户核验：{{ outcomeLabel[verification.outcome] }} · {{ new Date(verification.createdAt).toLocaleString() }}</p>

    <form v-if="feedbackOpen" @submit.prevent="save">
      <template v-if="formKind === 'VERIFICATION'"><p>仅在已查阅原网站的本次执行记录后登记，不会重新提交，也不会改写原执行历史。</p><label>实际核验结论<select v-model="selectedOutcome" aria-label="实际核验结论"><option value="UNKNOWN">仍无法确认</option><option value="CONFIRMED">确认本次结果符合预期</option><option value="NOT_CONFIRMED">确认本次未达到预期</option></select></label></template><label>{{ formKind === 'VERIFICATION' ? '本次实际凭据（时间、记录、数据等）' : '遇到了什么问题，预期是什么？' }}<textarea v-model="note" :disabled="busy" required minlength="5" maxlength="2000" rows="3" placeholder="请勿填写密码、验证码或其他敏感信息" /></label>
      <small>将记录本次执行编号与反馈内容，供维护人员排查。</small>
      <div class="receipt-actions"><button type="button" class="text-button" :disabled="busy" @click="feedbackOpen = false">取消</button><button type="submit" class="text-button" :disabled="busy || note.trim().length < 5">{{ busy ? '正在保存' : '保存记录' }}</button></div>
    </form>
    <p v-if="error" role="alert">{{ error }}</p>
    <details v-if="reviews.length"><summary>历史记录 · {{ reviews.length }}</summary><article v-for="review in reviews" :key="review.id"><strong>{{ review.kind === 'VERIFICATION' ? outcomeLabel[review.outcome] : ({ OPEN: '反馈待处理', IN_PROGRESS: '反馈处理中', RESOLVED: '反馈已解决' } as Record<string,string>)[review.supportStatus || 'OPEN'] }}</strong><small>{{ review.actor }} · {{ new Date(review.createdAt).toLocaleString() }}</small><p>{{ review.note }}</p><p v-if="review.resolution">处理结论：{{review.resolution}}</p><small>记录编号：{{ review.id }}</small></article></details>
  </details>
</template>
<style scoped>
.execution-receipt{color:#64748b}.receipt-line,.receipt-actions{display:flex;align-items:center;justify-content:space-between;gap:12px;flex-wrap:wrap}.receipt-history{display:flex;align-items:center;gap:10px;margin-bottom:8px}.receipt-history select{max-width:300px;width:auto;min-width:0}.receipt-verification{color:#245da8}p{line-height:1.6;overflow-wrap:anywhere}form{display:grid;gap:10px;padding:12px 0}label{display:grid;gap:6px}textarea,select{font:inherit;color:#334155;border:1px solid #dbe3ee;border-radius:6px;padding:8px;background:white;width:100%;box-sizing:border-box}small{display:block;line-height:1.6}summary{cursor:pointer;margin-top:10px}article{border-left:2px solid #e2e8f0;padding:8px 12px;margin-top:8px}article p{white-space:pre-wrap;margin:6px 0}button:disabled{opacity:.5}
</style>

<style scoped src="../styles/workDisclosure.css"></style>
