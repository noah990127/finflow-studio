<script setup lang="ts">
import { computed } from 'vue'
import { ArrowUpRight, Sparkles } from 'lucide-vue-next'
import { dateTime } from './labels'
import type { DayAction, DayChoice, DayRow } from './dayFocus'

const props = defineProps<{
  day:{rows:DayRow[]; hidden:boolean; pending:boolean; issue:string; count:number}
  compact?:boolean
}>()
const emit = defineEmits<{ choose:[item:DayChoice]; toggle:[]; all:[] }>()
const visible = computed(()=>props.day.rows.slice(0,props.compact ? 1 : 3))
function choose(row:DayRow,action:DayAction='open') {
  emit('choose',{key:row.key,version:row.version,action})
}
</script>

<template>
  <section v-if="day.hidden ? day.count || day.issue : day.rows.length || day.issue"
      class="personal-day ux-surface" aria-label="今天先做" :aria-busy="day.pending">
    <div class="day-head">
      <h2 class="ux-section-title">今天先做</h2>
      <button type="button" class="quiet" :aria-expanded="!day.hidden" @click="emit('toggle')">{{day.hidden?'显示详情':'隐藏详情'}}</button>
      <button type="button" class="link" @click="emit('all')">全部待办<ArrowUpRight :size="15" aria-hidden="true"/></button>
    </div>
    <p v-if="day.issue" role="status">{{day.issue}}</p>
    <template v-if="!day.hidden">
      <article v-for="(row,index) in visible" :key="row.key">
        <button type="button" class="subject" :disabled="day.pending" @click="choose(row)">
          <span class="meta ux-caption">
            <b :class="{ urgent:row.overdue || row.rank===0 }">{{row.why}}</b>
            <span v-if="row.due" :class="{urgent:row.overdue}">{{row.overdue?'已逾期':'截止'}} {{dateTime(row.due)}}</span>
            <span v-if="row.progress!=null && row.progress>0">{{ row.progress }}%</span>
          </span>
          <strong>{{row.title}}</strong>
          <span class="source ux-caption">{{row.source}}</span>
        </button>
        <div class="day-actions">
          <button type="button" :class="index===0?'primary':'link'" :disabled="day.pending"
              @click="choose(row,row.shortcuts && row.rank!==0 ? 'progress':'open')">
            {{row.shortcuts && row.rank!==0?'更新进展':row.action}}
          </button>
          <template v-if="row.shortcuts && index===0 && row.rank!==0">
            <button type="button" class="link" :disabled="day.pending" @click="choose(row,'assist')">
              <Sparkles :size="15" aria-hidden="true"/>AI 帮我准备
            </button>
            <button type="button" class="quiet" :disabled="day.pending" @click="choose(row,'block')">反馈困难</button>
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
article{display:grid;grid-template-columns:minmax(0,1fr) auto;gap:12px;align-items:center;border-top:1px solid var(--el-border-color-lighter,#edf0f5);padding:12px 0}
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
@container (max-width:690px){article{grid-template-columns:minmax(0,1fr);gap:6px}.day-actions{gap:4px}.day-head{gap:4px}}
</style>
