<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import AssistantRichText from './AssistantRichText.vue'
const props = defineProps<{ content: string; busy: boolean; error?: string }>()
const emit = defineEmits<{ approve: []; cancel: [] }>()
const dialog = ref<HTMLDialogElement>()
const email = computed(() => /收件人|邮件|recipient/i.test(props.content))
onMounted(() => dialog.value?.showModal())
</script>

<template>
  <dialog ref="dialog" class="browser-approval-dialog" aria-labelledby="browser-approval-title" @cancel.prevent>
    <header>
      <h2 id="browser-approval-title">{{ email ? '确认发送邮件' : '确认本次提交' }}</h2>
      <p>{{ email ? '请核对下面的收件人、主题和正文。确认后才会发送。' : '请核对提交对象和内容。确认后才会执行。' }}</p>
    </header>
    <section class="approval-preview" aria-label="本次提交内容" tabindex="0"><AssistantRichText :content="content" /></section>
    <p v-if="error" class="approval-error" role="alert">{{ error }}</p>
    <footer>
      <button type="button" :disabled="busy" @click="emit('cancel')">取消本次任务</button>
      <button type="button" class="confirm-submit" :disabled="busy || !content.trim()" @click="emit('approve')">{{ busy ? '处理中…' : email ? '确认发送' : '确认提交' }}</button>
    </footer>
  </dialog>
</template>

<style scoped>
.browser-approval-dialog { font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif; box-sizing: border-box; width: min(620px, calc(100vw - 32px)); max-height: calc(100dvh - 48px); padding: 0; border: 1px solid #dce4ef; border-radius: 14px; color: #334155; background: white; box-shadow: 0 20px 70px #152b4d33; }
.browser-approval-dialog[open] { display: flex; flex-direction: column; }
.browser-approval-dialog::backdrop { background: #172b4d66; }
header { padding: 20px 24px 14px; flex-shrink: 0; }
h2 { margin: 0; font-size: 18px; }
p { margin: 8px 0 0; font-size: 13px; color: #64748b; line-height: 1.6; }
.approval-preview { min-height: 0; overflow: auto; padding: 16px 24px; border-block: 1px solid #e5eaf1; overflow-wrap: anywhere; line-height: 1.65; font-size: 14px; }
.approval-error { padding: 0 24px; color: #b42318; flex-shrink: 0; }
footer { display: flex; justify-content: flex-end; gap: 12px; padding: 16px 24px; flex-shrink: 0; background: white; }
button { padding: 9px 16px; border: 1px solid #dce4ef; border-radius: 7px; background: white; cursor: pointer; font-size: 14px; }
.confirm-submit { background: #256dcc; color: white; border-color: #256dcc; }
button:disabled { opacity: .5; cursor: wait; }
@media (max-width: 480px) { header, .approval-preview, footer { padding: 14px 16px; } footer button { flex: 1; padding-inline: 8px; } }
</style>
