<script setup lang="ts">
import { onBeforeUnmount, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { message } from './formSupport'

const props = defineProps<{
  title: string
  submitLabel: string
  disabled?: boolean
  successLabel?: string
  review: () => string
  save: () => Promise<void>
}>()
const emit = defineEmits<{ close: [], saved: [] }>()
const busy = ref(false)
const error = ref('')

let active = true
onBeforeUnmount(() => { active = false })

async function submit() {
  if (busy.value || props.disabled) return
  busy.value = true
  error.value = ''
  try {
    const summary = props.review()
    if (summary) {
      try {
        await ElMessageBox.confirm(summary, '确认' + props.title, {
          confirmButtonText: '确认' + props.submitLabel,
          cancelButtonText: '返回修改',
          closeOnClickModal: false,
        })
      } catch { return }
    }
    if (!active) return
    await props.save()
    if (!active) return
    ElMessage.success({ message: props.successLabel || '已保存', duration: 1400, grouping: true })
    emit('saved')
  } catch (e) {
    error.value = message(e)
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <el-dialog :model-value="true" :title="title" width="min(610px, 94vw)" align-center
    :close-on-click-modal="false" :show-close="!busy" :close-on-press-escape="!busy"
    @close="emit('close')">
    <form class="org-editor ux-surface" @submit.prevent="submit">
      <fieldset :disabled="busy"><slot /></fieldset>
      <div v-if="error" class="org-error" role="alert">{{ error }}</div>
      <footer>
        <button class="team-btn" type="button" :disabled="busy" @click="emit('close')">取消</button>
        <button class="team-btn primary" :disabled="busy || disabled">{{ submitLabel }}</button>
      </footer>
    </form>
  </el-dialog>
</template>

<style scoped>
.org-editor { color: var(--text-body); overflow-wrap: anywhere; }
fieldset { border: 0; margin: 0; padding: 4px; min-width: 0; max-height: 62dvh; overflow: auto; display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 16px; }
fieldset:disabled { pointer-events: none; opacity: .7; }
fieldset :deep(label) { display: grid; align-content: start; gap: 6px; min-width: 0; font-size: var(--font-body, 14px); }
fieldset :deep(.team-input) { width: 100%; max-width: 100%; box-sizing: border-box; }
fieldset :deep(textarea) { resize: vertical; }
fieldset :deep(.full) { grid-column: 1 / -1; min-width: 0; }
fieldset :deep(.check) { display: flex; align-items: center; gap: 6px; }
fieldset :deep(.el-select) { min-width: 0; width: 100%; }
fieldset :deep(.el-select__wrapper) { min-height: 36px; border-radius: 7px; }
.org-error { color: #ae352b; padding: 10px 4px 0; }
footer { display: flex; justify-content: flex-end; gap: 8px; padding: 16px 4px 0; margin-top: 8px; border-top: 1px solid var(--line); }
@media (max-width: 540px) {
  fieldset { grid-template-columns: minmax(0, 1fr); }
}
</style>
