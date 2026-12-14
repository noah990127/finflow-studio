<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { api, type ModelUsage } from '../api/client'

const props=defineProps<{project:string;session:string;run:string;live:boolean;turn?:boolean;stages?:{id:string;title:string}[]}>()
const rows=ref<ModelUsage[]>([]), state=ref<'loading'|'ready'|'error'>('loading')
const format=(value:number)=>value.toLocaleString()
const increase=ref(0)
const sum=(key:'calls'|'observed'|'input'|'output'|'cached'|'retries'|'retryObserved'|'retryTokens')=>rows.value.reduce((total,item)=>total+item[key],0)
const tokens=computed(()=>sum('input')+sum('output'))
const label=computed(()=>state.value==='error'?'读取失败':state.value==='loading'?'读取中':!sum('observed')&&!tokens.value?(rows.value.length && rows.value.every(r=>r.calls===0)?'已记录重放 0 tokens':props.live?'待回报':'暂无用量回报'):format(tokens.value))
watch(()=>[props.project,props.session,props.run,props.live] as const,([project,session,run,live],_,cleanup)=>{
  let active=true, timer:ReturnType<typeof setTimeout>|undefined
  rows.value=[];increase.value=0;state.value='loading'
  async function read(){
    let pending=false
    try {
      const turn=props.turn ? await api.turnUsage(project,session,run) : undefined
      const result=turn ? turn.rows : await api.runUsage(project,session,run)
      pending=!!turn?.active
      if(active){
        const previous=tokens.value, hadReading=state.value==='ready'
        rows.value=result;state.value='ready'
        if(hadReading && tokens.value>previous)increase.value=tokens.value-previous
      }
    } catch { if(active)state.value='error' }
    if(active && (live || pending))timer=setTimeout(read,pending && !live ? 1000 : 4000)
  }
  cleanup(()=>{active=false;clearTimeout(timer)})
  void read()
},{immediate:true})
</script>
<template>
  <details class="run-usage"><summary>本轮已知用量 · {{ label }}<template v-if="state==='ready' && (sum('observed') || tokens)"> tokens</template><small v-if="live && increase"> · 最近增加 {{format(increase)}}</small></summary>
    <template v-if="state==='ready' && rows.length">
      <p>输入 {{format(sum('input'))}} · 输出 {{format(sum('output'))}}</p>
      <p v-if="sum('cached')">输入中有 {{format(sum('cached'))}} 命中缓存，已计入总量。</p>
      <p v-if="turn">包含本轮对话与关联执行已回报的用量。用量不等于费用。</p>
      <p>完整用量回报 {{sum('observed')}} / {{sum('calls')}} 次 · 修复及重试 {{sum('retries')}} 次<span v-if="sum('retryObserved')">，已知 {{format(sum('retryTokens'))}} tokens</span><span v-else-if="sum('retries')">，用量未知</span></p>
      <ul><li v-for="r in rows" :key="JSON.stringify([r.stage,r.model])">{{stages?.find(s=>s.id===r.stage)?.title || (r.stage==='changes' ? '提取事项变化' : r.stage)}} · {{r.model}} · {{r.calls===0 ? '0 tokens（原生重放）' : r.observed || r.input+r.output ? format(r.input+r.output)+' tokens':'用量未知'}}</li></ul>
    </template><p v-else-if="state==='ready'">本轮尚无模型调用记录。历史或未接入的模型用量未知。</p>
  </details>
</template>
<style scoped>.run-usage{margin:6px 12px;color:#475569;font-size:12px;overflow-wrap:anywhere}.run-usage summary{cursor:pointer}.run-usage p,.run-usage ul{margin:6px 0}.run-usage ul{padding-left:18px}</style>
