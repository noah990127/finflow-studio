<script setup lang="ts" generic="T">
import { ref, shallowRef, watch } from 'vue'
import { get } from './api'
import { message } from './formSupport'
import type { Page } from './impact'

// Routed only from an open impact panel. Discard old pages on identity changes,
// refresh and failed reads instead of keeping results from a previous permission scope.
const props=defineProps<{ tenant:string; actor:string; scopeKey:string; source?:string; initial?:Page<T> }>()
const data=shallowRef<Page<T>>()
const busy=ref(false), issue=ref(''), page=ref(1)
let generation=0
async function load(n:number) {
  if (n<1) return
  const id=++generation
  page.value=n
  data.value=undefined
  busy.value=true
  issue.value=''
  try {
    const result=props.source
      ? await get<Page<T>>(props.tenant,'/impact/returns',{source:props.source,page:n})
      : await get<Page<T>>(props.tenant,'/impact/flows',{page:n})
    if (id===generation) data.value=result
  } catch (e) {
    if (id===generation) issue.value=message(e)
  } finally {
    if (id===generation) busy.value=false
  }
}
watch([()=>props.tenant,()=>props.actor,()=>props.scopeKey,()=>props.source,()=>props.initial],(_now,_prior,onCleanup)=>{
  onCleanup(()=>{ generation++ })
  page.value=1
  busy.value=false
  issue.value=''
  data.value=props.initial
  if (!props.initial) void load(1)
},{immediate:true})
</script>
<template>
  <p v-if="busy" role="status">正在读取…</p>
  <p v-if="issue" role="alert">{{ issue }} <button type="button" class="team-link" @click="load(page)">重试</button></p>
  <template v-if="data">
    <slot v-for="item in data.items" :item="item" />
    <p v-if="!data.items.length">当前范围暂无记录。</p>
    <div v-if="data.more || page>1" class="paging">
      <button type="button" class="team-link" :disabled="page===1" @click="load(page-1)">上一页</button>
      <span>第 {{ page }} 页</span>
      <button type="button" class="team-link" :disabled="!data.more" @click="load(page+1)">下一页</button>
    </div>
  </template>
</template>
<style scoped>
.paging { display:flex; align-items:center; justify-content:space-between; flex-wrap:wrap; gap:8px }
button { min-height:36px }
</style>
