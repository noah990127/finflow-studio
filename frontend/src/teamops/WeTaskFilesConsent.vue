<script setup lang="ts">
import { ref, watch } from 'vue'
import { get } from './api'

const props = defineProps<{ tenant:string; taskId:string; revision:number; count:number; disabled:boolean }>()
type Destination = { projectKey?:string; externalId?:string; version?:number; proof?:string; pending?:boolean }
const destination = ref<Destination>()
const consent = ref(false)
const failed = ref(false)
const retry = ref(0)
watch(() => [props.tenant, props.taskId, props.revision, retry.value], async (_, __, cancel) => {
  let current=true
  cancel(() => { current=false })
  destination.value=undefined
  failed.value=consent.value=false
  try {
    const data=await get<Destination>(props.tenant,'/wetask-workspace/tasks/'+encodeURIComponent(props.taskId)+'/files-target')
    if (current) destination.value=data
  } catch {
    if (current) failed.value=true
  }
}, { immediate:true })
defineExpose({ selection: () => consent.value && destination.value?.proof ? { weTaskDestination:destination.value.proof } : {} })
</script>
<template>
  <label v-if="destination?.proof" class="file-grant">
    <input type="checkbox" v-model="consent" :disabled="disabled"/>
    <span>同时提交 {{ count }} 份成果到 WeTask 项目 {{ destination.projectKey }} 的工单 {{ destination.externalId }}（第 {{ destination.version }} 版）。工单可见者可下载，仅限本次。</span>
  </label>
  <p v-else-if="failed || destination?.pending" class="ux-caption" role="status">
    {{ failed ? '未能核对 WeTask 目标。' : '请先核对 WeTask 建单和进度回执。' }}当前只向工作台提交文件。
    <button class="team-link" type="button" :disabled="disabled" @click="retry++">重新核对</button>
  </p>
</template>
<style scoped>
.file-grant { display:flex; align-items:flex-start; gap:8px; overflow-wrap:anywhere; font-size:var(--font-body,14px); line-height:1.5 }
.file-grant input { width:16px; height:16px; flex:none; margin:3px 0 }
</style>
