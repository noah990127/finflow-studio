<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import type { AgentWork, WorkspaceResource } from '../api/client'
import type { CatalogEntry } from '../domain/resourceCatalog'
import BusinessWorkspace from './BusinessWorkspace.vue'
import ResourceWorkbench from './ResourceWorkbench.vue'
const props=defineProps<{entry:CatalogEntry;projectId:string;works:AgentWork[]}>()
const emit=defineEmits<{changed:[];useAsInput:[resource:WorkspaceResource];deleteResource:[resource:WorkspaceResource];openSource:[source:any]}>()
const record=ref(''),view=ref(''),native=ref(true)
const records=computed(()=>[...new Map(props.entry.members.map(m=>[m.runId||m.resource.id,{id:m.runId||m.resource.id,date:m.date,status:m.runStatus,label:m.runId?'':m.viewLabel}])).values()])
const members=computed(()=>props.entry.members.filter(m=>(m.runId||m.resource.id)===record.value))
const selected=computed(()=>members.value.find(m=>m.viewLabel===view.value)??members.value[0])
const hasNative=computed(()=>!!(props.entry.object||props.entry.collection))
watch(()=>props.entry.key,()=>{record.value=records.value[0]?.id||'';view.value=members.value[0]?.viewLabel||'';native.value=hasNative.value},{immediate:true})
watch(records,()=>{if(!records.value.some(r=>r.id===record.value))record.value=records.value[0]?.id||''})
watch(record,()=>{if(!members.value.some(m=>m.viewLabel===view.value))view.value=members.value[0]?.viewLabel||''})
function label(r:{id:string;date:string;status?:string;label?:string},i:number){return `${r.label?r.label+' · ':i===0?'最近一次 · ':''}${new Date(r.date).toLocaleString('zh-CN',{month:'numeric',day:'numeric',hour:'2-digit',minute:'2-digit'})}${r.status&&r.status!=='SUCCEEDED'?' · 未完整完成':''} · 第 ${records.value.length-i} 次`}
</script>
<template>
 <section class="library-detail">
  <header><div><h1>{{entry.title}}</h1><p v-if="entry.workTitle">{{entry.workTitle}}</p></div><label v-if="hasNative&&entry.members.length">查看<select v-model="native"><option :value="true">{{entry.object?'已登记台账':'会议历史'}}</option><option :value="false">{{entry.collection?'关联原始资料':'工序历史资料'}}</option></select></label></header>
  <BusinessWorkspace embedded v-if="native&&hasNative" :key="entry.key" :project-id="projectId" :works="works" :initial-section="entry.object?'objects':'sources'" :initial-object-key="entry.object?.key" :initial-collection-key="entry.collection?.key"/>
  <template v-else>
   <div class="entry-controls"><label v-if="records.length>1">历史记录<select v-model="record" aria-label="资料历史记录"><option v-for="(r,i) in records" :key="r.id" :value="r.id">{{label(r,i)}}</option></select></label><label v-if="members.length>1">视图<select v-model="view" aria-label="资料视图"><option v-for="m in members" :key="m.resource.id" :value="m.viewLabel">{{m.viewLabel}}</option></select></label><small v-if="selected&&members.length===1">{{new Date(selected.date).toLocaleString('zh-CN')}} 更新</small></div>
   <ResourceWorkbench v-if="selected" :key="selected.resource.id+'-'+selected.resource.currentVersion" :resource="selected.resource" @resources-changed="emit('changed')" @use-as-input="emit('useAsInput',$event)" @delete-resource="emit('deleteResource',$event)" @open-source="emit('openSource',$event)"/>
   <p v-else class="empty">该次记录没有可展示的成果。</p>
  </template>
 </section>
</template>
<style scoped>
.library-detail > .resource-workbench:has(.office-editor-wrap, .inline-pdf) { height:max(480px,calc(100% - 150px)); }

.library-detail{height:100%;min-height:0;overflow:auto;background:white}.library-detail>header{padding:24px 28px 14px;display:flex;align-items:center;gap:20px;flex-wrap:wrap;border-bottom:1px solid #edf1f6}.library-detail>header>div{flex:1;min-width:0}h1{font-size:20px;color:#344b65;margin:0;overflow-wrap:anywhere}p,small{color:#8595a8;font-size:12px}header p{margin:8px 0 0}label{display:flex;align-items:center;gap:8px;font-size:12px;color:#74869b}select{font:inherit;color:#3c5570;max-width:100%;border:1px solid #dbe5ef;background:white;border-radius:6px;padding:7px}.entry-controls{display:flex;align-items:center;gap:18px;flex-wrap:wrap;padding:14px 28px}.empty{padding:28px}@media(max-width:700px){.library-detail>header,.entry-controls{padding:16px}label{max-width:100%;flex-wrap:wrap}select{min-width:0}}
</style>
