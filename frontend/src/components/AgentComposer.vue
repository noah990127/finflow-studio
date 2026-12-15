<script setup lang="ts">
import { nextTick, onMounted, ref, watch } from 'vue'
import { ArrowUp, LoaderCircle, Square } from 'lucide-vue-next'
import { createComposerKeyboard } from '../domain/composerKeyboard'
const props = withDefaults(defineProps<{ modelValue: string; placeholder?: string; disabled?: boolean; running?: boolean; allowWhileRunning?: boolean; stopping?: boolean; readonly?: boolean; readonlyText?: string; maxLength?: number; contextLabel?: string; modeLabel?: string; mentionable?: boolean }>(), { maxLength: 60000, placeholder: '向 Agent 交代任务或继续追问', readonlyText: '当前工作流仅可查看' })
const emit = defineEmits<{ 'update:modelValue': [value: string]; send: []; stop: []; mention: [] }>()
const input = ref<HTMLTextAreaElement | null>(null)
function send() { if (!props.disabled && (!props.running || props.allowWhileRunning) && !props.stopping && !props.readonly && props.modelValue.trim()) emit('send') }
const keyboard = createComposerKeyboard(send)
function onInput(event: Event) {
  const field = event.target as HTMLTextAreaElement
  const typed = event as InputEvent
  if (props.mentionable && !typed.isComposing && typed.inputType === 'insertText'
    && (typed.data === '@' || typed.data === '＠') && field.selectionStart === field.value.length
    && /(?:^|\s)[@＠]$/.test(field.value)) {
    // Only deliberate standalone mentions. Do not intercept email addresses, pasted material or IME composition.
    field.value = field.value.slice(0, -1)
    emit('update:modelValue', field.value)
    emit('mention')
    return
  }
  emit('update:modelValue', field.value)
}
function resize() { if (input.value) { input.value.style.height = 'auto'; input.value.style.height = `${Math.min(160, Math.max(60, input.value.scrollHeight))}px` } }
watch(() => props.modelValue, () => nextTick(resize))
onMounted(resize)
defineExpose({ focus: () => input.value?.focus() })
</script>

<template>
  <div v-if="readonly" class="agent-composer-readonly">{{ readonlyText }}</div>
  <form v-else class="agent-composer assistant-composer" @submit.prevent="send">
    <div v-if="contextLabel" class="assistant-context-chip"><span></span>{{ contextLabel }}</div>
    <div v-if="$slots.attachments" class="agent-composer-attachments"><slot name="attachments"/></div>
    <div class="assistant-composer-box">
      <textarea ref="input" :value="modelValue" :maxlength="maxLength" rows="1" aria-label="向 Agent 发送消息" :placeholder="placeholder" :disabled="disabled && !running" @input="onInput" @keydown="keyboard.keydown" @compositionstart="keyboard.compositionStart" @compositionend="keyboard.compositionEnd" @blur="keyboard.blur"/>
      <button v-if="stopping || running && (!allowWhileRunning || !modelValue.trim())" class="send-button stop" type="button" :disabled="stopping" title="中止执行" aria-label="中止执行" @click="emit('stop')"><LoaderCircle v-if="stopping" :size="16" class="assistant-spinner"/><Square v-else :size="15"/></button><button v-else type="submit" class="send-button" title="发送" aria-label="发送" :disabled="disabled || !modelValue.trim()"><ArrowUp :size="18"/></button>
    </div>
    <div v-if="$slots.tools" class="agent-composer-tools"><slot name="tools"/></div>
    <p v-if="modeLabel"><span>{{ modeLabel }}</span></p>
  </form>
</template>

<style scoped>
.agent-composer{margin:0;flex-shrink:0;overflow:hidden}
.agent-composer textarea{box-sizing:border-box;display:block;width:100%;resize:none;font:inherit}
.agent-composer-tools{display:flex;align-items:center;gap:6px;min-width:0}
.agent-composer-tools :deep(button){display:inline-flex;align-items:center;justify-content:center;gap:4px;min-width:30px;height:30px;padding:5px;border:0;border-radius:5px;background:transparent;color:#66788a;cursor:pointer}
.agent-composer button:disabled{opacity:.4;cursor:default}
.agent-composer-readonly{padding:16px;color:#7b8996;font-size:12px;border-top:1px solid #eef1f4}
.agent-composer-attachments{max-height:160px;overflow:auto}
.agent-composer-attachments :deep(button){font:inherit;font-size:12px;border:0;background:transparent;color:#2469b9;padding:5px;text-align:left;cursor:pointer}
</style>
