<script setup lang="ts">
import { ref, watch, onBeforeUnmount } from 'vue'
import { get, post } from './api'
import { message } from './formSupport'
import type { Task } from './types'
type Support = { facts: string; gap: string; next: string; draft: string; stageVersion: number; engine: string }
const props = defineProps<{ tenant: string; task: Task; revision: number }>()
const open = ref(false)
const advice = ref<Support>()
const error = ref('')
const busy = ref(false)
const model = ref(false)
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
  const turn = ++ticket
  if (!open.value) return
  error.value = ''
  copied.value = false
  busy.value = true
  try {
    if (!useModel) model.value = (await get<{model:boolean}>(props.tenant, '/execution/config')).model
    if (turn !== ticket) return
    const v = await post<Support>(props.tenant, '/execution/assist', {
      taskId: props.task.id, version: props.task.version, stageVersion: advice.value?.stageVersion || 0, useModel,
    })
    if (turn === ticket) {
      if (advice.value?.draft) previousDraft.value = advice.value.draft
      advice.value = v
      checkedRevision.value = props.revision
    }
  } catch (e) { if (turn === ticket) error.value = message(e) }
  finally { if (turn === ticket) busy.value = false }
}
watch([() => props.tenant, () => props.task.id], () => {
  previousDraft.value = ''
  advice.value = undefined
  void load()
})
watch(() => props.task.version, () => {
  if (advice.value?.draft) previousDraft.value = advice.value.draft
  advice.value = undefined
  busy.value = false
  void load()
})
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
          <button class="tf-link" :disabled="busy" @click="load()">更新核对</button>
        </div>
        <p class="tf-hint">{{ advice.engine }} · {{ advice.facts }}</p>
        <p v-if="advice.gap">{{ advice.gap }}</p>
        <p>建议下一步 · {{ advice.next }}</p>
        <template v-if="advice.draft">
          <label class="tf-field">成果初稿（仅本人当前可见）<textarea v-model="advice.draft" rows="7" @input="copied = false" /></label>
          <button class="tf-link" @click="copy">{{ copied ? '已复制' : '复制初稿' }}</button>
        </template>
        <template v-else-if="model">
          <p class="tf-meta">将去标识后的任务标题、标准、已核验阶段和最近一次进展或提交说明交给指定模型。不会发送附件或自动提交。</p>
          <button class="tf-btn" :disabled="busy" @click="load(true)">允许模型核对并起草</button>
        </template>
      </template>
      <label class="tf-field" v-if="previousDraft">上次初稿（尚未提交）<textarea v-model="previousDraft" rows="5" /></label>
      <span v-if="busy" role="status">正在核对…</span>
      <p v-if="error" class="tf-error" role="alert">{{ error }} <button class="tf-link" @click="load()">重新核对</button></p>
    </div>
  </details>
</template>
