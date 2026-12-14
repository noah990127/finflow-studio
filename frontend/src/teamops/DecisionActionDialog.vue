<script setup lang="ts">
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { get, write } from './api'
import { message } from './formSupport'
import { decisionActions, decisionPeople, decisionResponse, type Decision, type DecisionAction, type DecisionDetail, type DecisionCandidates } from './decisions'

const props = defineProps<{ tenant: string; decision: Decision; action: DecisionAction; instruction?: { title: string; note: string } }>()
const emit = defineEmits<{ close: []; updated: [detail: DecisionDetail]; refresh: [] }>()
// Keep approval tied to the version the user opened, even if a teammate acts meanwhile.
const reviewed = props.decision
const action = props.action
const label = decisionActions[action]
const prompts = {
  DECIDE: '为什么采用这个方案？说明执行要求。',
  REQUEST_INFO: '请说明决定前还需要哪些信息。',
  SUPPLEMENT: '逐项回答决策者提出的问题。',
  REPORT: '说明执行结果、与预期的差异和可核实的依据。',
  CLOSE: '说明复核结论和通过依据。',
  RETURN: '说明需要修正的内容和反馈要求。',
  HANDOVER: '说明交接原因和后续安排。',
  CANCEL: '说明撤销原因。',
}
const candidates = shallowRef<DecisionCandidates>()
const choice = ref<number>()
const requester = ref('')
const decider = ref('')
const note = ref('')
const busy = ref(false)
const failure = ref('')
const retry = ref(0)
const blocked = ref(false)
const stale = computed(() => blocked.value || props.decision.version !== reviewed.version || !props.decision.actions.includes(action))
const dangerous = action === 'CANCEL' || action === 'RETURN'
let mounted = true
onBeforeUnmount(() => { mounted = false })

watch(retry, async (_, __, invalidate) => {
  if (action !== 'HANDOVER') return
  let active = true
  invalidate(() => { active = false })
  failure.value = ''
  try {
    const data = await get<DecisionCandidates>(props.tenant, '/decisions/candidates', { taskId: reviewed.taskId })
    if (!active) return
    candidates.value = data
    if (data.requesters.some(p => p.username === reviewed.requester)) requester.value = reviewed.requester
    if (data.deciders.some(p => p.username === reviewed.decider)) decider.value = reviewed.decider
  } catch (e) {
    if (active) failure.value = message(e)
  }
}, { immediate: true })

async function submit() {
  if (busy.value || stale.value) return
  busy.value = true
  failure.value = ''
  try {
    const command = decisionResponse(reviewed, props.decision, action, {
      choice: choice.value, note: note.value, requester: requester.value, decider: decider.value,
    }, candidates.value)
    const detail = await write<DecisionDetail>(props.tenant, '/decisions/' + encodeURIComponent(reviewed.id) + '/actions', command)
    if (mounted) emit('updated', detail)
  } catch (e) {
    failure.value = message(e)
    blocked.value = [403, 404, 409].includes((e as {status?: number}).status || 0)
  } finally { busy.value = false }
}
</script>

<template>
  <el-dialog :model-value="true" append-to-body :title="label" width="min(520px, 94vw)" align-center
    :show-close="!busy" :close-on-click-modal="false" :close-on-press-escape="!busy" :before-close="() => emit('close')">
    <div class="tf-form ux-surface tf-stack response" :inert="busy">
      <h3 class="ux-section-title">{{ reviewed.question }}</h3>
      <p v-if="stale" class="tf-alert" role="alert">决策或权限已有变化，请核对最新内容后再操作。</p>
      <template v-else>
        <blockquote v-if="instruction && ['DECIDE', 'REQUEST_INFO', 'SUPPLEMENT', 'REPORT'].includes(action)"><strong>{{ instruction.title }}</strong>　{{ instruction.note }}</blockquote>
        <div v-if="action === 'DECIDE'" class="tf-stack choices" role="radiogroup" aria-label="选定方案">
          <label v-for="(option, index) in reviewed.options" :key="index" class="tf-card" :class="{selected: choice === index}">
            <input v-model="choice" type="radio" name="decision-choice" :value="index" :aria-label="'方案 ' + (index + 1)"
              :aria-describedby="'decision-choice-' + index" />
            <span :id="'decision-choice-' + index">
              <strong>方案 {{ index + 1 }} · {{ option.title }}</strong>
              <span class="tf-pre">{{ option.impact }}</span>
            </span>
          </label>
        </div>
        <template v-else-if="action === 'HANDOVER'">
          <template v-if="candidates">
            <div class="tf-field"><span>执行人</span>
              <el-select-v2 v-model="requester" :options="decisionPeople(candidates.requesters, '')" filterable
                aria-label="执行人" placeholder="选择新的执行人" no-data-text="没有可选成员" no-match-text="未找到成员"
                @change="requester === decider && (decider = '')" />
            </div>
            <div class="tf-field"><span>决策者</span>
              <el-select-v2 v-model="decider" :options="decisionPeople(candidates.deciders, requester)" filterable
                aria-label="决策者" placeholder="选择决策者" no-data-text="没有可选成员" no-match-text="未找到成员" />
            </div>
            <p class="tf-meta">交接后，新执行人将能看到本次决策及其历史记录。</p>
          </template>
          <button v-else-if="failure" class="tf-link" @click="retry++">重新读取可选成员</button>
          <p v-else role="status">正在核对交接权限…</p>
        </template>
        <p v-else-if="action === 'CANCEL'" class="tf-alert">撤销后，此决策将结束。处理记录会保留。</p>
        <blockquote v-else-if="(action === 'CLOSE' || action === 'RETURN') && reviewed.result">{{ reviewed.result }}</blockquote>
        <label class="tf-field"><span>处理说明</span>
          <textarea v-model="note" rows="4" maxlength="2000" :placeholder="prompts[action]" />
        </label>
      </template>
    </div>
    <template #footer>
      <div class="tf-form ux-surface tf-stack">
        <p v-if="failure" class="tf-error" role="alert">{{ failure }}</p>
        <div class="tf-buttons">
          <button class="tf-btn" :disabled="busy" @click="emit('close')">取消</button>
          <button v-if="stale" class="tf-btn primary" @click="emit('refresh')">查看最新内容</button>
          <button v-else class="tf-btn" :class="dangerous ? 'danger' : 'primary'"
            :disabled="busy || (action === 'HANDOVER' && !candidates)" @click="submit">
            {{ busy ? '处理中…' : '确认' + label }}
          </button>
        </div>
      </div>
    </template>
  </el-dialog>
</template>

<style scoped>
.response { max-height: 60dvh; overflow: auto; padding: 3px; }
.response blockquote { font-size: var(--font-body); }
.choices { gap: 8px; }
.choices label { display: grid; grid-template-columns: auto minmax(0, 1fr); gap: 10px; align-items: start; padding: 12px; cursor: pointer; }
.choices label.selected { background: var(--surface-hover); border-color: var(--el-color-primary); }
.choices input { margin: 4px 0 0; accent-color: var(--el-color-primary); }
.choices strong { display: block; margin-bottom: 4px; }
</style>
