<script setup lang="ts">
import { computed, nextTick, onMounted, ref, watch } from 'vue'
import { ArrowDown } from 'lucide-vue-next'
const props = defineProps<{ updateKey?: unknown; resetKey?: string }>()
const body = ref<HTMLElement | null>(null), following = ref(true), unread = ref(false)
function scroll() { const el = body.value; if (!el) return; following.value = el.scrollHeight - el.scrollTop - el.clientHeight < 56; if (following.value) unread.value = false }
async function latest(force = false) { if (force) following.value = true; if (!following.value) { unread.value = true; return }; await nextTick(); if (body.value && following.value) body.value.scrollTop = body.value.scrollHeight; unread.value = false }
const updateSignature = computed(() => JSON.stringify(props.updateKey))
watch(updateSignature, () => latest(), { flush: 'post' })
watch(() => props.resetKey, () => latest(true), { flush: 'post' })
onMounted(() => latest(true))
defineExpose({ latest })
</script>

<template>
  <div class="agent-conversation-frame"><div ref="body" class="agent-conversation" role="log" aria-label="Agent 对话" @scroll.passive="scroll" @wheel.passive="event => { if (event.deltaY < 0) following = false }"><slot/></div><button v-if="unread && !following" class="agent-latest" title="回到最新" @click="latest(true)"><ArrowDown :size="14"/>新消息</button></div>
</template>

<style scoped>
.agent-conversation-frame{flex:1;min-height:0;position:relative;display:flex;flex-direction:column;overflow:hidden}
.agent-conversation{flex:1;min-height:0;overflow:auto;padding:22px 18px 34px;overscroll-behavior:contain;scrollbar-gutter:stable}
.agent-latest{position:absolute;bottom:8px;left:50%;transform:translateX(-50%);display:flex;gap:5px;align-items:center;border:1px solid #dce4ec;background:#fff;border-radius:6px;padding:6px 10px;font:inherit;font-size:12px;color:#42688d;cursor:pointer;box-shadow:0 2px 8px #22334412}
@media(max-width:780px){.agent-conversation{padding-inline:14px}}
</style>
