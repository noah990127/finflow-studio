<script setup lang="ts">
import { AlertCircle, Circle, LoaderCircle, Sparkles } from 'lucide-vue-next'
import AssistantRichText from './AssistantRichText.vue'
defineProps<{ role: 'user' | 'assistant'; author?: string; time?: string; content?: string; status?: string; active?: boolean; error?: boolean }>()
</script>

<template>
  <article class="agent-message assistant-history-turn" :data-role="role" :data-error="error || undefined">
    <div v-if="role === 'assistant'" class="assistant-agent-avatar"><Sparkles :size="13"/></div>
    <div class="assistant-turn-label">{{ author || (role === 'user' ? '你' : 'Agent') }}<time v-if="time">{{ time }}</time></div>
    <div v-if="status" class="assistant-run-state" role="status"><LoaderCircle v-if="active" :size="16" class="assistant-spinner"/><AlertCircle v-else-if="error" :size="16"/><Circle v-else :size="14"/><strong>{{ status }}</strong></div>
    <p v-if="role === 'user' && content" class="agent-message-input">{{ content }}</p>
    <AssistantRichText v-else-if="content" :content="content"/>
    <slot/>
    <footer v-if="$slots.actions"><slot name="actions"/></footer>
  </article>
</template>

<style scoped>
.agent-message{min-width:0;line-height:1.65;overflow-wrap:anywhere}
.agent-message[data-role="assistant"]{margin-bottom:20px}
.agent-message[data-error] .assistant-run-state{color:#ae453e}
.agent-message-input{white-space:pre-wrap}
.agent-message>footer{display:flex;align-items:center;gap:10px;margin-top:8px}
.agent-message>footer :deep(button){border:0;background:transparent;color:#2469b9;padding:3px 0;display:inline-flex;align-items:center;gap:5px;font:inherit;font-size:12px;cursor:pointer}
</style>
