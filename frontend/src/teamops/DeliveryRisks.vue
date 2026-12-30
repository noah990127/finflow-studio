<script setup lang="ts">
import {computed,ref,shallowRef,watch} from 'vue'
import {get} from './api'
import {dateTime} from './labels'
import {contact,coordination,coordinationDraft,type Blocker,type Blockers} from './deliveryRisks'
import type {TaskIntent} from './workload'
import TeamPager from './TeamPager.vue'
import CanvasAction from '../components/CanvasAction.vue'

const props=defineProps<{
  tenant:string; actor:string; person:(id:string)=>string; initial:Blockers; asOf:string; analyze?:()=>void
}>()
const emit=defineEmits<{open:[id:string];act:[intent:TaskIntent];refresh:[]}>()
const page=ref(1), retry=ref(0)
const fetched=shallowRef<Blockers>()
const failed=ref(false)
const rows=computed(()=>page.value===1 ? props.initial : fetched.value)
const head=computed(()=>props.initial.items[0])
watch([()=>props.initial,page,retry],async ([initial,n],_,invalidate)=>{
  fetched.value=undefined
  failed.value=false
  if(n===1) return
  if(n>Math.ceil(initial.total/5)){page.value=1;return}
  let stale=false
  invalidate(()=>{stale=true})
  try{
    const result=await get<Blockers>(props.tenant,'/today/follow-up',{kind:'BLOCKERS',page:n})
    if(stale) return
    if(!result.items.length || result.total!==initial.total) { page.value=1; emit('refresh'); return }
    fetched.value=result
  }catch{ if(!stale) failed.value=true }
})
function follow(row:Blocker){
  const {intent}=coordination(row,props.actor)
  if(intent) emit('act',intent)
  else emit('open',row.id)
}
function compose(){
  if(!rows.value) throw new Error('请等待最新数据。')
  return coordinationDraft(rows.value,page.value,props.asOf,props.person,props.tenant,location.href)
}
</script>

<template>
  <details v-show="head" class="dependency-risks ux-surface">
    <summary v-if="head">
      <b>交付要协调 · {{ initial.total }}</b>
      <span>{{ head.title }} · {{ head.reason }}，影响 {{ head.waiting }} 项</span>
    </summary>
    <div class="risk-actions">
      <span class="ux-caption">管理范围内，后续已逾期或 14 天内到期。每组列最早一项，组间不累加。</span>
      <button v-if="analyze && page===1" type="button" class="team-link" @click="analyze()">请 AI 分析优先顺序</button>
      <span v-show="rows?.items.length"><CanvasAction :copy="{tenant,actor,kind:'REPORT_COPY',reportScope:'dependencies',compose}"/></span>
    </div>
    <p v-if="failed" role="alert">读取失败 <button type="button" class="team-link" @click="retry++">重试</button></p>
    <p v-else-if="!rows" role="status">正在核对前置关系…</p>
    <template v-else>
      <article v-for="row in rows.items" :key="row.id">
        <div class="risk-actions">
          <strong>{{ row.reason }} · 影响 {{ row.waiting }} 项</strong>
          <button type="button" class="team-link" @click="follow(row)">{{ coordination(row,actor).label }}</button>
        </div>
        <button class="source" type="button" @click="emit('open',row.id)">前置 · {{ row.title }}</button>
        <span class="ux-caption">{{ contact(row,person) }} · 截止 {{ dateTime(row.dueAt) }}</span>
        <button class="source" type="button" @click="emit('open',row.firstId)">最早受影响 · {{ row.firstTitle }}</button>
        <span class="ux-caption">截止 {{ dateTime(row.firstDue) }}</span>
      </article>
      <TeamPager :page="page" :total="rows.total" :size="5" @change="page=$event"/>
    </template>
  </details>
</template>

<style scoped>
.dependency-risks{min-width:0;border-top:1px solid var(--line,#dbe3ed);overflow-wrap:anywhere;padding:8px 0}
.dependency-risks summary{cursor:pointer;min-height:36px;line-height:1.5;padding:6px 0}
.dependency-risks summary b{color:#934309;margin-right:8px}
.risk-actions{display:flex;flex-wrap:wrap;align-items:center;gap:4px 12px}
.risk-actions>:first-child{margin-right:auto}
.dependency-risks article{display:grid;grid-template-columns:minmax(0,1fr);padding:10px 0;border-top:1px solid var(--line,#dbe3ed)}
.source{border:none;background:none;padding:4px 0;text-align:left;min-height:36px;color:#245d9c;white-space:normal;overflow-wrap:anywhere;cursor:pointer}
.dependency-risks :is(button,summary):focus-visible{outline:2px solid #215fc8;outline-offset:2px}
</style>
