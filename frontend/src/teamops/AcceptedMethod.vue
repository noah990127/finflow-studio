<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { BookMarked } from 'lucide-vue-next'
import type { Directory, TaskDetail } from './types'
import { acceptedMethod, dismissMethod, methodDismissed, methodKey, prepareMethod } from './acceptedMethod'
import PromptLibrary from './PromptLibrary.vue'

const props = defineProps<{detail:TaskDetail; directory:Directory; actor:string; tenant:string}>()
const emit = defineEmits<{capture:[]}>()
const library = ref<InstanceType<typeof PromptLibrary>>()
const suggestion = computed(()=>acceptedMethod(props.detail,props.directory,props.tenant,props.actor))
const key = ref('')
const open = ref(false)
const saved = ref(false)
const summary = ref<HTMLElement>()
watch([()=>props.tenant,()=>props.actor,()=>props.detail.task.id],async ([tenant,actor,id],_,invalidate)=>{
  let current = true
  invalidate(()=>{ current=false })
  key.value=''
  saved.value=false
  const resolved = await methodKey(tenant,actor,id)
  if (!current) return
  key.value=resolved
  open.value=!methodDismissed(resolved)
},{immediate:true})
function dismiss() {
  dismissMethod(key.value)
  open.value=false
  summary.value?.focus({preventScroll:true})
}
function publish() {
  if (!prepareMethod(props.detail,props.directory,props.tenant,props.actor)) return
  dismissMethod(key.value)
  emit('capture')
}
</script>

<template>
  <section v-if="suggestion && key" class="accepted-method ux-surface" aria-label="复用已验收的做法">
    <button type="button" class="tf-link summary" ref="summary" :aria-expanded="open"
      @click="open ? dismiss() : open=true">
      <BookMarked :size="16" aria-hidden="true"/>
      {{ open ? '下次还要做这类工作？' : saved ? '已保存到我的流程' : '复用这次做法' }}
    </button>
    <template v-if="open">
      <p>按这次的验收记录整理了「{{ suggestion.recipe.title }}」，可先改步骤。没有带入原文、附件或授权。</p>
      <div class="tf-row">
        <button type="button" class="tf-btn" aria-haspopup="dialog"
          @click="library?.startRecipe(suggestion.recipe)">存为我的常用流程</button>
        <button v-if="suggestion.project" type="button" class="tf-link" @click="publish">整理为项目方法</button>
        <button type="button" class="tf-link muted" @click="dismiss">不再提示</button>
      </div>
    </template>
    <PromptLibrary :key="key" ref="library" inline-only recipe-only :actor="actor"
      @recipe-saved="saved=true; dismiss()"/>
  </section>
</template>

<style scoped>
.accepted-method { min-width:0; display:grid; gap:8px }
.accepted-method:has([aria-expanded=true]) { padding:12px 16px; border:1px solid var(--line); border-radius:10px; background:var(--surface-subtle) }
.accepted-method .summary { justify-self:start; gap:6px; font-weight:600 }
.accepted-method p { margin:0; overflow-wrap:anywhere }
.accepted-method :is(.tf-link,.tf-btn) { min-height:36px; max-width:100%; white-space:normal }
.accepted-method .muted { color:var(--text-muted) }
.accepted-method button:focus-visible { outline:2px solid #215fc8; outline-offset:2px }
</style>
