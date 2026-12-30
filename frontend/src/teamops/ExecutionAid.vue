<script setup lang="ts">
import { computed, ref, watch, onBeforeUnmount } from 'vue'
import { get, post } from './api'
import { message } from './formSupport'
import { aidTargets, sameBasis, type AidAction, type AidDraft } from './taskDetailFlow'
import type { Task } from './types'
type Support = { facts: string; gap: string; next: string; draft: string; stageVersion: number; engine: string }
const props = defineProps<{ tenant: string; task: Task; actor: string; revision: number; disabled: boolean; blocked: boolean }>()
const emit = defineEmits<{ prepare: [draft: AidDraft] }>()
const targets = computed(() => aidTargets(props.task, props.actor, props.blocked))
const open = ref(false)
const advice = ref<Support>()
const error = ref('')
const busy = ref(false)
const model = ref(false)
const generated = ref(false)
const copied = ref(false)
const previousDraft = ref('')
const checkedRevision = ref(0)
function toggle(event: Event) {
  open.value = (event.target as HTMLDetailsElement).open
  if (open.value && !advice.value && !busy.value) void load()
}
let ticket = 0
onBeforeUnmount(() => ticket++)
async function load(useModel = false) {
  if (!open.value || busy.value || props.disabled) return
  const turn = ++ticket
  const revision = props.revision
  error.value = ''
  copied.value = false
  busy.value = true
  try {
    if (!useModel) {
      const config = await get<{model:boolean}>(props.tenant, '/execution/config')
      if (turn !== ticket) return
      model.value = config.model
    }
    const v = await post<Support>(props.tenant, '/execution/assist', {
      taskId: props.task.id, version: props.task.version, stageVersion: advice.value?.stageVersion || 0, useModel,
    })
    if (turn === ticket) {
      if (advice.value?.draft) previousDraft.value = advice.value.draft
      advice.value = v
      generated.value = useModel
      checkedRevision.value = revision
    }
  } catch (e) { if (turn === ticket) error.value = message(e) }
  finally { if (turn === ticket) busy.value = false }
}
// The parent keys this component by identity, tenant and task. Drafts stay
// in memory while the user switches editor tabs. A version change disarms them.
watch(() => props.task.version, () => {
  ticket++
  if (advice.value?.draft) previousDraft.value = advice.value.draft
  advice.value = undefined
  error.value = ''
  busy.value = false
  void load()
})
watch(() => props.disabled, disabled => {
  if (!disabled && open.value && !busy.value && !advice.value && !error.value) void load()
})
async function prepare(action: AidAction) {
  const current = advice.value
  if (!current?.draft.trim() || current.draft.includes('\0') || current.draft.length > 2000 || !targets.value.includes(action)
    || props.disabled || busy.value || !open.value) return
  const turn = ++ticket
  const { id, version } = props.task
  const revision = props.revision
  busy.value = true
  error.value = ''
  try {
    // A stage can change without a new task version. Recheck locally without
    // sending this edited draft anywhere or incurring another model call.
    const check = await post<Support>(props.tenant, '/execution/assist', {
      taskId: id, version, stageVersion: current.stageVersion, useModel: false,
    })
    if (turn !== ticket || !open.value || props.disabled || !targets.value.includes(action)) return
    if (!sameBasis(current, check)) {
      error.value = '任务依据有变化，请重新核对。原稿会保留在本页。'
      return
    }
    checkedRevision.value = revision
    emit('prepare', { id, version, action, text: current.draft })
  } catch (e) { if (turn === ticket) error.value = message(e) }
  finally { if (turn === ticket) busy.value = false }
}
async function copy() {
  try { await navigator.clipboard.writeText(advice.value!.draft); copied.value = true }
  catch { error.value = '请直接选中初稿文字复制' }
}
</script>
<template>
  <details @toggle="toggle">
    <summary>核对依据与起草成果</summary>
    <div class="tf-stack">
      <template v-if="advice">
        <div class="tf-row tf-between">
          <span class="tf-meta">{{ checkedRevision !== revision ? '团队记录有更新，可重新核对阶段' : '按读取时的任务与阶段记录核对' }}</span>
          <button class="tf-link" :disabled="busy || disabled" @click="load()">更新核对</button>
        </div>
        <p class="tf-hint">{{ advice.engine }} · {{ advice.facts }}</p>
        <p v-if="advice.gap">{{ advice.gap }}</p>
        <p>建议下一步 · {{ advice.next }}</p>
        <template v-if="generated || advice.draft">
          <label class="tf-field">成果初稿（仅本人当前可见）<textarea v-model="advice.draft" rows="7" :readonly="busy" @input="copied = false" /></label>
          <p v-if="targets.length" class="tf-meta">
            {{ advice.draft.includes('\0') ? '请先移除空字符。' : advice.draft.length > 2000 ? '说明最多 2000 字，请先精简初稿。' : '带入后可继续编辑。请核对事实和进度，确认后才会同步到团队。' }}
          </p>
          <div class="tf-row">
            <button v-for="target in targets" :key="target" type="button" class="tf-btn"
              :disabled="busy || disabled || !advice.draft.trim() || advice.draft.includes('\0') || advice.draft.length > 2000" @click="prepare(target)">
              {{ target === 'SUBMIT' ? '带入提交说明' : '带入进展草稿' }}
            </button>
            <button class="tf-link" type="button" @click="copy">{{ copied ? '已复制' : '复制初稿' }}</button>
          </div>
        </template>
        <template v-else-if="model">
          <p class="tf-meta">将去标识后的任务标题、标准、已核验阶段和最近一次进展或提交说明交给指定模型。不会发送附件或自动提交。</p>
          <button class="tf-btn" :disabled="busy || disabled" @click="load(true)">允许模型核对并起草</button>
        </template>
      </template>
      <label class="tf-field" v-if="previousDraft">上次初稿（旧依据，仅供对照）<textarea v-model="previousDraft" rows="5" /></label>
      <span v-if="busy" role="status">正在核对…</span>
      <p v-if="error" class="tf-error" role="alert">{{ error }} <button class="tf-link" :disabled="busy || disabled" @click="load()">重新核对</button></p>
    </div>
  </details>
</template>
