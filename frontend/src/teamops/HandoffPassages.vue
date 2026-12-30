<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import type { Activity, Task } from './types'
import { recentCorrection } from './taskDetailFlow'
import { appendPassages, handoffPassages } from './taskActionDraft'

const props=defineProps<{
  task:Task; history:Activity[]; actor:string; action:string; text:string; limit:number; disabled:boolean
}>()
const emit=defineEmits<{insert:[text:string]}>()
const passages=computed(()=>handoffPassages(props.action,props.task,props.history,props.actor))
const ai=computed(()=>props.action==='AI_FOLLOW_UP')
const picked=ref<string[]>([]), issue=ref(''), query=ref(''), message=ref('')
// Offer just the latest verified-scope return. The user still reviews the quote
// and explicitly starts the run. Never add a passage in the background.
const correction=computed(()=>ai.value && !picked.value.length
  ? recentCorrection(props.task.status,passages.value,props.text) : undefined)
const panel=ref<HTMLDetailsElement>()
const shown=computed(()=>passages.value.filter(p=>picked.value.includes(p.id) || ('v'+p.version+' '+p.label+' '+p.quote).includes(query.value.trim())))
watch([()=>props.task.id,()=>props.task.version,()=>props.actor,()=>props.action,()=>props.disabled],()=>{
  picked.value=[]
  issue.value=query.value=message.value=''
})
watch(picked,()=>{issue.value=''}, {flush:'sync'})
function insert(){
  if(props.disabled || !picked.value.length) return
  try {
    const next=appendPassages(props.text,passages.value,picked.value,props.limit,ai.value)
    emit('insert',next)
    message.value='已加入 '+picked.value.length+' 段，确认前可直接修改或删除。'
    picked.value=[]
    query.value=''
    if(panel.value) panel.value.open=false
  } catch(error) {
    issue.value=error instanceof Error ? error.message:'本次添加未完成'
    if(panel.value) panel.value.open=true
  }
}
</script>

<template>
  <div v-if="passages.length" class="excerpts">
    <div v-if="correction">
      <p>最近退回 · v{{correction.version}}　{{correction.quote}}</p>
      <button type="button" :disabled="disabled" @click="picked=[correction.id]; insert()">把这段意见带入 AI 草稿</button>
    </div>
    <details ref="panel">
      <summary>{{ai?'引用交接记录让 AI 跟进':'引用任务记录'}} · {{passages.length}} 段可选</summary>
      <p class="ux-caption">{{ai?'只追加到协作任务。开始协作后，模型会收到任务基本信息和你保留的摘录。':'只追加到当前草稿。提交后，任务可见者都可以阅读。'}}不带入私人对话和附件。省略号表示截断，请先核对敏感信息。</p>
      <input v-if="passages.length>6" v-model="query" type="search" aria-label="查找任务段落" placeholder="按版本、类别或原文查找" />
      <div class="choices">
        <label v-for="item in shown" :key="item.id">
          <input v-model="picked" type="checkbox" :value="item.id" :disabled="disabled"/>
          <span><strong>v{{item.version}} · {{item.label}}</strong><br/>{{item.quote}}</span>
        </label>
        <p v-if="!shown.length">没有匹配的段落。</p>
      </div>
      <button type="button" :disabled="disabled || !picked.length" @click="insert">加入草稿（{{picked.length}}）</button>
      <button v-if="picked.length" type="button" @click="picked=[]">清除选择</button>
    </details>
    <p v-if="issue" role="alert">{{issue}}</p>
    <p v-if="message" role="status" class="ux-caption">{{message}}</p>
  </div>
</template>

<style scoped>
.excerpts{min-width:0;overflow-wrap:anywhere;font-size:14px;line-height:1.5}
summary,button{color:#2057a4;padding:7px 0;cursor:pointer}
button{margin-right:12px;background:transparent;border:0;font:inherit;min-height:36px}
button:disabled{cursor:default;opacity:.55}
.choices{max-height:min(34vh,280px);overflow:auto}
.choices label{display:flex;gap:8px;padding:8px 0;align-items:baseline;cursor:pointer}
.choices input{flex:none;width:16px;height:16px}
input[type=search]{box-sizing:border-box;max-width:100%;font:inherit;min-height:36px}
[role=alert]{color:#973114}
</style>
