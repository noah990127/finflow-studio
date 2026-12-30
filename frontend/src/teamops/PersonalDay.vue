<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ArrowUpRight, ChevronDown, Sparkles } from 'lucide-vue-next'
import { dateTime } from './labels'
import type { DayAction, DayChoice, DayRow } from './dayFocus'

const props = defineProps<{
  day:{rows:DayRow[]; hidden:boolean; pending:boolean; closing:boolean; issue:string; count:number}
  compact?:boolean
}>()
const emit = defineEmits<{ choose:[item:DayChoice]; toggle:[]; all:[]; closing:[] }>()
const expanded=ref(false)
const collapsible=computed(()=>props.compact && !props.day.hidden && props.day.rows.length>1)
watch(collapsible, value=>{if(!value) expanded.value=false})
const visible = computed(()=>props.day.rows.slice(0,collapsible.value && !expanded.value ? 1 : 3))
function choose(row:DayRow,action:DayAction='open') {
  emit('choose',{key:row.key,version:row.version,action})
}
</script>

<template>
  <section v-if="day.hidden ? day.count || day.issue : day.rows.length || day.issue"
      class="personal-day ux-surface" :class="{compact}" aria-label="今天先做" :aria-busy="day.pending">
    <div class="day-head">
      <h2 class="ux-section-title">
        <button v-if="collapsible" class="fold" type="button" :aria-expanded="expanded"
          :title="expanded?'收起其他待办':'展开优先待办'" @click="expanded=!expanded">
          今天先做<ChevronDown :size="15" aria-hidden="true"/>
        </button>
        <template v-else>今天先做</template>
      </h2>
      <button v-if="!day.hidden && visible.length" type="button" class="link finish" :disabled="day.pending"
        title="核对个人各团队待办与可用工单，整理到私人草稿，确认前不发送" @click="emit('closing')">
        <Sparkles :size="15" aria-hidden="true"/>{{day.closing?'核对中…':'AI 帮我收尾'}}
      </button>
      <button type="button" class="quiet" :aria-expanded="!day.hidden" @click="emit('toggle')">{{day.hidden?'显示详情':'隐藏详情'}}</button>
      <button v-if="day.issue || day.rows.length>visible.length || day.count>visible.length" type="button" class="link all" @click="emit('all')">全部待办<ArrowUpRight :size="15" aria-hidden="true"/></button>
    </div>
    <p v-if="day.issue" role="status">{{day.issue}}</p>
    <template v-if="!day.hidden">
      <article v-for="(row,index) in visible" :key="row.key">
        <button type="button" class="subject" :disabled="day.pending" @click="choose(row)">
          <strong>{{row.title}}</strong>
          <span class="meta ux-caption">
            <span class="source">{{row.source}}</span>
            <b :class="{ urgent:row.overdue || row.rank===0 }">{{row.why}}</b>
            <span v-if="row.due" :class="{urgent:row.overdue}">{{row.overdue?'已逾期':'截止'}} {{dateTime(row.due)}}</span>
            <span v-if="row.progress!=null && row.progress>0">{{ row.progress }}%</span>
          </span>
        </button>
        <div class="day-actions">
          <button type="button" :class="index===0?'primary':'link'" :disabled="day.pending"
              @click="choose(row,row.shortcuts && row.rank!==0 ? 'progress':'open')">
            {{row.shortcuts && row.rank!==0?'更新进展':row.action}}
          </button>
          <template v-if="row.shortcuts && row.rank!==0">
            <button type="button" class="link" :disabled="day.pending" @click="choose(row,'assist')">
              <Sparkles :size="15" aria-hidden="true"/>AI 帮我准备
            </button>
            <button v-if="index===0" type="button" class="quiet" :disabled="day.pending" @click="choose(row,'block')">反馈困难</button>
          </template>
        </div>
      </article>
    </template>
  </section>
</template>

<style scoped>
.personal-day{container-type:inline-size;min-width:0;max-width:100%;margin:0 0 16px;background:var(--el-bg-color,#fff);border:1px solid var(--el-border-color-light,#dfe6ee);border-radius:12px;padding:8px 16px;box-sizing:border-box;color:var(--el-text-color-primary,#1e3149);text-align:left}
.day-head,.meta,.day-actions,button{display:flex;align-items:center;gap:8px;flex-wrap:wrap}
.day-head h2{margin:0 auto 0 0}
.day-head .fold{font:inherit;padding:0}
.fold[aria-expanded=true] svg{transform:rotate(180deg)}
article{display:grid;grid-template-columns:minmax(0,1fr) auto;gap:12px;align-items:center;border-top:1px solid var(--el-border-color-lighter,#edf0f5);padding:10px 0}
button{cursor:pointer;min-height:36px;background:none;border:0;padding:4px;border-radius:7px;color:inherit;text-align:left}
button:disabled{opacity:.6;cursor:wait}
button:focus-visible{outline:2px solid var(--el-color-primary,#2567c5);outline-offset:2px}
button:hover:not(:disabled){background:var(--el-fill-color-light,#f5f8fc)}
.subject{display:grid;gap:3px;min-width:0;overflow-wrap:anywhere;padding:0}
.subject strong{font-weight:600;display:-webkit-box;-webkit-line-clamp:2;-webkit-box-orient:vertical;overflow:hidden}
.meta,.source,.quiet{color:var(--el-text-color-regular,#4a6078)}
.source{white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
.link,.meta b{color:#215cad}
.meta .urgent,.personal-day p{color:#99470f}
button.primary{background:#215cad;color:white;padding:5px 12px}
button.primary:not(:disabled):hover{background:#164787}
 .source{max-width:100%}
.meta{row-gap:2px}
.finish{gap:4px}
.compact article{padding-block:6px}
@container (max-width:690px){
  article{grid-template-columns:minmax(0,1fr);gap:4px}
  .day-actions,.day-head{gap:4px}
  .day-actions button{padding-inline:4px}
  .day-actions button.primary{padding-inline:8px}
  article+article{display:flex;align-items:start}
  article+article .subject{flex:1}
  article+article .day-actions{flex-direction:column;align-items:end;gap:0}
  article+article .day-actions svg{display:none}
  .day-head h2{flex:1 0 auto}
}
@container (max-width:360px){
  .day-head:has(.all) h2{flex-basis:100%}
  .day-head{justify-content:space-between}
  .day-head button{padding-inline:1px}
  .day-head .finish{gap:2px}
  article{padding-block:8px}
}
</style>
