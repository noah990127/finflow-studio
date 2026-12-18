<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { Download, LoaderCircle, Play, ExternalLink, Monitor } from 'lucide-vue-next'
import { api } from '../api/client'
import AssistantRichText from './AssistantRichText.vue'
import BrowserApprovalDialog from './BrowserApprovalDialog.vue'
import { browserInteraction } from '../domain/browserInteraction'
import { procedureLabel } from '../domain/procedureStatus'

type Tasks = Awaited<ReturnType<typeof api.browserAgentTasks>>
const props = defineProps<{ sessionId: string; stepIds?: string[]; items?: Tasks }>()
const emit = defineEmits<{ present: [value: boolean]; active: [value: boolean]; updated: [value: Tasks]; openViewer: [taskId: string] }>()
const tasks = ref<Awaited<ReturnType<typeof api.browserAgentTasks>>>([])
const message = (task: Tasks[number]) => task.status.message?.parts.map(part => part.text || '').join('') || ''
const isApproval = (task: Tasks[number]) => task.status.state === 'input-required' && task.metadata?.interaction?.kind === 'APPROVAL'
const error = ref('')
const busy = ref('')
let timer: ReturnType<typeof setInterval> | undefined
let generation = 0
let fetching = false
const active = (state: string) => ['submitted', 'working', 'input-required', 'auth-required'].includes(state)
// Unfinished tasks keep their handoff controls; finished answers belong only to their turn.
const visibleTasks = computed(() => props.items ?? tasks.value.filter(task =>
  active(task.status.state) || !!task.stepId && props.stepIds?.includes(task.stepId)))
watch(visibleTasks, value => {
  emit('present', value.length > 0)
  emit('active', value.some(task => active(task.status.state)))
}, { immediate: true })
watch(tasks, value => emit('updated', value))
async function refresh() {
  if (props.items !== undefined || !props.sessionId || fetching) return
  const version = generation
  fetching = true
  try {
    const result = await api.browserAgentTasks(props.sessionId)
    if (version === generation) { tasks.value = result; error.value = '' }
  } catch (e) {
    if (version === generation) error.value = e instanceof Error ? e.message : '无法读取浏览器任务状态'
  } finally {
    fetching = false
    if (version !== generation) void refresh()
  }
}
async function control(id: string, action: 'resume' | 'approve' | 'cancel' | 'focus' | 'finalize' | 'takeover', promptId?: number) {
  if (busy.value) return
  busy.value = id
  const version = generation
  try { await api.browserAgentControl(id, action, promptId); if (version === generation) await refresh() }
  catch (e) { if (version === generation) error.value = e instanceof Error ? e.message : '操作失败，请重试' }
  finally { busy.value = '' }
}
watch(() => props.sessionId, () => { generation++; tasks.value = []; error.value = ''; emit('present', false); void refresh() })
onMounted(() => { if (props.items === undefined) { void refresh(); timer = setInterval(refresh, 3000) } })
onUnmounted(() => { generation++; if (timer) clearInterval(timer) })
</script>

<template>
  <section v-if="visibleTasks.length || error" class="browser-tasks" aria-label="浏览器任务">
    <div v-for="task in visibleTasks" :key="task.id" class="browser-task">
      <LoaderCircle v-if="['working', 'submitted'].includes(task.status.state) || (task.procedureState || task.metadata?.procedureState) === 'FINALIZING'" class="spinning" :size="14" />
      <span>{{ task.metadata?.verificationOnly ? (task.status.state === 'completed' ? '只读核验已结束 · 原业务状态不变' : task.status.state === 'failed' ? '只读核验未完成' : '正在核对上次业务结果') : (task.procedureState || task.metadata?.procedureState) === 'FINALIZING' ? '网页操作已完成，正在整理固定工序' : task.status.state === 'completed' ? '网页操作已完成' : task.status.state === 'submitted' ? '等待浏览器资源' : task.status.state === 'input-required' ? '需要你完成网页操作' : task.status.state === 'canceled' ? (task.files?.some(f => !f.name.startsWith('browser-procedure')) ? '已停止 · 已保留成果' : '执行已停止') : task.status.state === 'failed' ? (task.files?.some(f => !f.name.startsWith('browser-procedure')) ? '部分完成' : '执行未完成') : '正在处理网页操作' }}</span>
      <div v-if="task.metadata?.attachmentCheckpoint" class="attachment-checkpoint">
        附件：平台已选择 {{ task.metadata.attachmentCheckpoint.files.filter(f => ['SELECTED','DRAFT_VERIFIED'].includes(f.state)).length }}/{{ task.metadata.attachmentCheckpoint.files.length }}
        · 已核验 {{ task.metadata.attachmentCheckpoint.files.filter(f => f.state === 'DRAFT_VERIFIED').length }}/{{ task.metadata.attachmentCheckpoint.files.length }}
        · {{ task.metadata.attachmentCheckpoint.submissionState === 'NOT_DISPATCHED' ? '尚未执行最终提交' : task.metadata.attachmentCheckpoint.submissionState === 'BUSINESS_VERIFIED' ? '业务结果已核验' : ['DISPATCHING','UNCERTAIN','UNKNOWN'].includes(task.metadata.attachmentCheckpoint.submissionState) ? '提交结果待核对，不要重复提交' : '已派发，结果以业务核验为准' }}
      </div>
      <details v-if="(task.status.state === 'completed' && !task.metadata?.verificationOnly) || task.metadata?.componentDelivery" class="procedure-state">
        <summary>{{ task.status.state !== 'completed' && task.metadata?.componentDelivery ? '执行记录已保留 · 尚未发布脚本' : task.metadata?.assistedReplay && task.status.state === 'completed' ? '人工协助恢复成功 · 原工序未独立验证' : procedureLabel(task.procedureState || task.metadata?.procedureState) }}</summary>
        <div v-if="task.metadata?.assistedReplay">人工协助与后续执行凭据独立保存；有可靠控件凭据时生成待校验候选版本，不覆盖原工序。</div>
        <div v-if="task.metadata?.componentDelivery">已记录 {{ task.metadata.componentDelivery.recordedDispatches || task.metadata.componentDelivery.recordedActions }} 个动作。执行记录与业务结果独立保存。</div>
        <div>{{ (task.procedureState || task.metadata?.procedureState) === 'FINALIZING' ? '正在从操作记录中整理最终步骤和数据绑定，校验通过后自动保存；不会重复执行网页操作。' : task.procedureIssue || task.procedureError || task.metadata?.procedureError || '已保存固定工具与输入绑定；不会为验证而自动重复提交。' }}</div>
        <a v-for="file in task.files?.filter(file => file.name.startsWith('browser-procedure')) || []" :key="file.url" :href="file.url" :download="file.name">{{ file.name === 'browser-procedure-handoff.json' ? '查看执行记录与交付凭据' : file.name === 'browser-procedure-candidate.json' ? '查看待校验草稿' : '查看可重放脚本' }}</a>
      </details>
      <a v-for="file in task.files?.filter(file => !file.name.startsWith('browser-procedure')) || []" :key="file.url" :href="file.url" :download="file.name" :title="file.name" class="download"><Download :size="14" />{{ file.name }}</a>
      <button v-if="task.status.state === 'input-required' && !isApproval(task)" class="continue-action" :disabled="!!busy" @click="control(task.id, browserInteraction(task.metadata?.interaction?.kind).action, task.metadata?.promptId)"><Play :size="14" />{{ browserInteraction(task.metadata?.interaction?.kind).label }}</button>
      <template v-if="task.metadata?.desktop && !props.items && ['working','submitted','input-required'].includes(task.status.state)">
        <span class="ux-caption">{{ task.status.state === 'input-required' ? '请在本机浏览器操作，完成后再继续。' : task.metadata.pauseRequested ? '正在等待当前步骤结束，请暂勿操作。' : '正在你的电脑上执行，可直接查看独立窗口。' }}</span>
        <button v-if="task.status.state === 'working' && !task.metadata.pauseRequested" class="continue-action" :disabled="!!busy" @click="control(task.id, 'takeover', task.metadata.promptId)">暂停并接管</button>
      </template>
      <button v-if="task.metadata?.remoteViewer?.available" class="continue-action" @click="emit('openViewer',task.id)"><Monitor :size="14" />查看实时浏览器</button>
      <button v-else-if="task.status.state === 'input-required' && task.metadata?.canFocus" class="continue-action" :disabled="!!busy" @click="control(task.id, 'focus', task.metadata?.promptId)"><ExternalLink :size="14" />打开操作窗口</button>
      <BrowserApprovalDialog v-if="isApproval(task) && !props.items" :key="`${task.id}-${task.metadata?.promptId}`" :content="message(task)" :busy="!!busy" :error="error" @approve="control(task.id, 'approve', task.metadata?.promptId)" @cancel="control(task.id, 'cancel', task.metadata?.promptId)" />
      <template v-if="message(task) && !isApproval(task)">
        <AssistantRichText v-if="message(task).length <= 240" class="task-reply" :content="message(task)" />
        <template v-else>
          <p class="task-summary">{{ task.status.state === 'failed' ? (task.metadata?.attachmentCheckpoint?.submissionState === 'NOT_DISPATCHED' ? '本轮尚未提交，已有成果已保留，可从准备阶段继续。' : '本次任务未完成，请先核对实际结果，不要重复提交。') : task.status.state === 'completed' ? '本次操作已完成，结果与附件见下方详情。' : '任务需要处理，请查看详情。' }}</p>
          <details class="task-details"><summary>查看详细记录</summary><AssistantRichText class="task-reply" :content="message(task)" /></details>
        </template>
      </template>
    </div>
    <p v-if="error" role="alert">{{ error }} <button class="text-button" @click="refresh">重试</button></p>
  </section>
</template>

<style scoped>
.attachment-checkpoint { flex-basis: 100%; color: #64748b; font-size: 12px; }
.task-summary { flex-basis: 100%; margin: 4px 0; color: var(--text-body, #334155); }
.task-details { flex-basis: 100%; min-width: 0; }
.task-details summary { cursor: pointer; color: #64748b; }
.browser-tasks { min-width: 0; padding: 4px 0; }
.browser-task { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; font-size: 12px; padding: 4px 0; }
.browser-task > span { flex: 1 1 140px; min-width: 0; overflow-wrap: anywhere; max-height: 96px; overflow: auto; }
button { display: inline-flex; align-items: center; gap: 4px; }
.continue-action { flex: 0 0 auto; width: auto; height: 28px; min-height: 28px; padding: 0 8px; border: 1px solid var(--border, #dce4df); border-radius: 4px; background: transparent; color: var(--text-body, #334155); font-size: 12px; cursor: pointer; order: 2; }
.continue-action:disabled { opacity: .5; cursor: wait; }
.task-reply { flex-basis: 100%; min-width: 0; overflow-wrap: anywhere; line-height: 1.6; }
.browser-task > .icon-button { order: 2; }
.download { display: inline-flex; align-items: center; gap: 4px; overflow-wrap: anywhere; max-width: 100%; }
.procedure-state { min-width: 0; max-width: 100%; font-size: 12px; color: var(--text-muted, #667085); }
.procedure-state summary { cursor: pointer; overflow-wrap: anywhere; }
.procedure-state > div { max-width: 360px; padding: 6px 0; overflow-wrap: anywhere; }
p { color: #b42318; font-size: 12px; overflow-wrap: anywhere; }
.spinning { animation: spin 1s linear infinite; flex-shrink: 0; }
@keyframes spin { to { transform: rotate(360deg); } }
@media (prefers-reduced-motion: reduce) { .spinning { animation: none; } }
</style>
