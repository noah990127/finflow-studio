<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { ArrowUpRight, CalendarCheck, ChevronDown, ListChecks, Sparkles, FileText } from 'lucide-vue-next'
import { groups, groupOf, type Group } from './morning'
import type { SnapshotPurpose } from '../domain/dailyIntake'
import { dateTime } from './labels'
import { workPageSize, type WorkQueue, type DayAction, type DayChoice, type DayRow } from './dayFocus'
import { filters, type Filter } from './personal'
import TeamPager from './TeamPager.vue'

const props = defineProps<{
  day:{queue:WorkQueue; queues:{key:Filter;count:number}[]; page:number; total:number; filtered:boolean; switching:boolean;
    rows:DayRow[]; hidden:boolean; pending:boolean; closing:boolean; issue:string; count:number; more:boolean; hasDrafts:boolean; canClose:boolean; hasTeams:boolean}
  compact?:boolean; home?:boolean
}>()
const emit = defineEmits<{ queue:[key:WorkQueue,page?:number]; weekly:[]; choose:[item:DayChoice]; toggle:[]; all:[]; closing:[purpose?:SnapshotPurpose]; retry:[]; team:[] }>()
const expanded=ref(false)
const collapsible=computed(()=>props.compact && !props.day.hidden && props.day.rows.length>1)
watch(collapsible, value=>{if(!value) expanded.value=false})
const selected=ref<Group>()
// Use available height for real work. Never prefetch more than the authorized preview.
const broad = props.home ? window.matchMedia('(min-width:1060px) and (min-height:810px)') : undefined
const baseLimit=ref(broad?.matches ? 5 : 3)
const extra=ref(0)
const limit=computed(()=>baseLimit.value+extra.value)
const resize=()=>{baseLimit.value=broad?.matches ? 5 : 3}
broad?.addEventListener('change',resize)
onBeforeUnmount(()=>broad?.removeEventListener('change',resize))
const buckets=computed(()=>(Object.keys(groups) as Group[]).filter(key=>props.day.rows.some(row=>groupOf(row)===key)))
const filtered=computed(()=>selected.value ? props.day.rows.filter(row=>groupOf(row)===selected.value) : props.day.rows)
const folded=computed(()=>collapsible.value && !expanded.value)
const visible=computed(()=>props.day.filtered ? props.day.rows : filtered.value.slice(0,folded.value?1:limit.value))
function switchQueue(key:Filter) {
  emit('queue',props.day.queue===key?'FOCUS':key)
}
watch(()=>props.day.queue,()=>{extra.value=0;selected.value=undefined})
watch([folded,buckets],()=>{
  if(folded.value || selected.value && (buckets.value.length<2 || !buckets.value.includes(selected.value))){
    selected.value=undefined
    extra.value=0
  }
})
function pick(group:Group){
  selected.value=selected.value===group?undefined:group
  extra.value=0
}
function choose(row:DayRow,action:DayAction='open') {
  emit('choose',{key:row.key,version:row.version,action})
}
</script>

<template>
  <section v-if="day.hidden ? day.hasDrafts || day.hasTeams || day.count || day.issue : day.rows.length || day.issue || day.count || home && (day.hasTeams || day.switching)"
      class="personal-day ux-surface" :class="{compact,home,filtered:day.filtered}" :aria-label="home?'我的工作':'今天先做'" :aria-busy="day.pending">
    <div class="day-head">
      <h2 class="ux-section-title">
        <button v-if="collapsible" class="fold" type="button" :aria-expanded="expanded"
          :title="expanded?'收起其他待办':'展开优先待办'" @click="expanded=!expanded">
          今天先做<ChevronDown :size="15" aria-hidden="true"/>
        </button>
        <template v-else><ListChecks v-if="home" :size="20" aria-hidden="true"/>{{home?'我的工作':'今天先做'}}</template>
      </h2>
      <button v-if="home && !day.filtered && !day.hidden && day.canClose && day.rows.length" type="button" class="link finish"
        :disabled="day.pending" title="核对最新待办，生成个人计划草稿，不会派单" @click="emit('closing','plan')">
        <CalendarCheck :size="15" aria-hidden="true"/>用待办排计划
      </button>
      <button v-if="!day.filtered && !day.hidden && day.canClose && day.rows.length" type="button" class="link finish" :disabled="day.pending"
        title="核对团队待办、可用工单、纪要和协调事项，仅整理到个人草稿" @click="emit('closing')">
        <Sparkles :size="15" aria-hidden="true"/>{{day.closing?'核对中…':'AI 帮我收尾'}}
      </button>
      <button v-if="home && !day.hidden && day.hasTeams" type="button" class="link finish" :disabled="day.pending"
        aria-haspopup="dialog" @click="emit('weekly')"><FileText :size="15" aria-hidden="true"/>我的周报</button>
      <button type="button" class="quiet" :aria-expanded="!day.hidden" @click="emit('toggle')">{{day.hidden?'显示详情':'隐藏详情'}}</button>
      <button v-if="!home && (day.issue || day.count>visible.length)" type="button" class="link all" @click="emit('all')">全部待办<ArrowUpRight :size="15" aria-hidden="true"/></button>
    </div>
    <template v-if="!day.hidden">
      <p v-if="day.issue" role="status">{{day.issue}} <button type="button" class="link" @click="emit('retry')">重试</button></p>
      <div v-if="home && day.queues.length" class="buckets queues" role="group" aria-label="按团队任务状态筛选">
        <button v-if="day.filtered" class="link" type="button" :disabled="day.pending" @click="emit('queue','FOCUS')">返回重点</button>
        <button v-for="item in day.queues" :key="item.key" type="button" :disabled="day.pending"
          :title="item.key==='ALL'?'跨团队查看与我相关的全部任务':undefined" :aria-pressed="day.queue===item.key" @click="switchQueue(item.key)">
          {{ item.key==='ALL'?'本人任务':filters[item.key] }}<span>{{item.count}}</span>
        </button>
      </div>
      <p v-if="home && day.switching" class="state" role="status">正在读取任务…</p>
      <p v-else-if="home && !day.issue && !day.rows.length" class="state" role="status">
        {{day.filtered?'这组任务已处理完。':day.count?'其余事项可在顶部待办中查看。':'暂时没有需要你处理的工作。'}}
        <button v-if="day.filtered" class="link" type="button" @click="emit('queue','FOCUS')">回到我的工作</button>
      </p>
      <div v-if="!home && !folded && buckets.length>1" role="group" aria-label="筛选今天的重点，再点一次看全部" class="buckets">
        <button v-for="group in buckets" :key="group" type="button" :aria-pressed="group===selected"
          @click="pick(group)">{{groups[group]}}<span>{{day.rows.filter(row=>groupOf(row)===group).length}}</span></button>
      </div>
      <article v-for="(row,index) in visible" :key="row.key" :class="{urgent:row.overdue || row.rank===0}">
        <div v-if="home" class="status-line ux-caption" :class="{waiting:row.waiting}">
          <b>{{ row.why }}</b>
          <span v-if="row.due" :class="{urgent:row.overdue}">{{row.overdue?'已逾期':'截止'}} {{dateTime(row.due)}}</span>
        </div>
        <button type="button" class="subject" :disabled="day.pending" @click="choose(row)">
          <strong>{{row.title}}</strong>
          <span class="meta ux-caption">
            <span class="source">{{row.source}}</span>
            <b v-if="!home" :class="{ urgent:row.overdue || row.rank===0 }">{{row.why}}</b>
            <span v-if="!home && row.due" :class="{urgent:row.overdue}">{{row.overdue?'已逾期':'截止'}} {{dateTime(row.due)}}</span>
            <span v-if="row.progress!=null && row.progress>0" class="progress"><progress v-if="home" max="100" :value="row.progress" aria-label="任务进度"/>{{ row.progress }}%</span>
          </span>
        </button>
        <div class="day-actions">
          <button type="button" :class="index===0?'primary':'link'" :disabled="day.pending"
              @click="choose(row,row.shortcuts && row.rank!==0 && !row.revision ? 'progress':'open')">
            {{row.shortcuts && row.rank!==0 && !row.revision?'更新进展':home && row.claim?'查看并认领':row.action}}
          </button>
          <template v-if="row.shortcuts && row.rank!==0">
            <button v-if="home && row.revision" type="button" class="link" :disabled="day.pending" @click="choose(row,'progress')">更新进展</button>
            <button v-if="home" type="button" class="link submit" :disabled="day.pending" @click="choose(row,'submit')">提交验收</button>
            <button type="button" class="link" :disabled="day.pending" @click="choose(row,'assist')">
              <Sparkles :size="15" aria-hidden="true"/>AI 帮我准备
            </button>
            <button v-if="home || index===0" type="button" class="quiet" :disabled="day.pending" @click="choose(row,'block')">反馈困难</button>
          </template>
        </div>
      </article>
      <TeamPager v-if="day.filtered && !day.switching" :page="day.page" :size="workPageSize" :total="day.total" @change="emit('queue',day.queue,$event)"/>
      <div v-if="!day.filtered && !folded && (filtered.length>baseLimit || day.more)" class="more">
        <button v-if="filtered.length>limit" class="link" type="button" @click="extra+=6">再看 {{ Math.min(6,filtered.length-limit) }} 项</button>
        <button v-if="extra" class="quiet" type="button" @click="extra=0">收起</button>
        <span v-if="day.more" class="ux-caption">仅列优先项</span>
        <button v-if="day.more && day.hasTeams" class="link" type="button" @click="emit('team')">团队全览</button>
      </div>
    </template>
  </section>
</template>

<style scoped>
.personal-day{container-type:inline-size;min-width:0;max-width:100%;margin:0 0 16px;background:var(--el-bg-color,#fff);border:1px solid var(--el-border-color-light,#dfe6ee);border-radius:12px;padding:8px 16px;box-sizing:border-box;color:var(--el-text-color-primary,#1e3149);text-align:left}
.day-head,.meta,.day-actions,button{display:flex;align-items:center;gap:8px;flex-wrap:wrap}
.buckets,.more,.personal-day p{display:flex;align-items:center;gap:6px;flex-wrap:wrap;margin:0}
.more{justify-content:flex-end}
.buckets{gap:2px;padding-bottom:4px}
.buckets button{gap:4px;padding-inline:6px;color:var(--el-text-color-regular,#4a6078)}
.buckets button[aria-pressed=true]{color:var(--el-color-primary,#215cad);background:var(--el-color-primary-light-9,#eef5ff);font-weight:600}
.buckets span{font-variant-numeric:tabular-nums}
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
/* On the home screen reserve a full line for state and deadline. The
   project sidebar keeps its compact inline layout. */
.home .day-head { gap:4px 6px; padding-bottom:8px; }
.home .day-head button { padding-inline:3px; }
.home .day-head .quiet { color:#596d86; }
.home .state { color:#5e7088; padding:8px 0; }
.home .status-line.waiting b { color:#556680; background:#f1f4f7; }
.home .buckets.queues { justify-content:flex-start; gap:4px; }
.home .queues button { min-height:34px; }
.home .queues button:first-child.link { background:transparent; color:#2055aa; }
.home .queues button:first-child.link:hover { background:#eef5ff; }
.home .day-actions .submit { font-weight:600; }
.home h2 { display:flex; align-items:center; gap:8px; color:var(--text-strong); }
.home h2 svg { color:#215fc8; }
.home .buckets { gap:6px; padding-bottom:12px }
.home .buckets button { padding-inline:10px; border-radius:8px; background:var(--surface-subtle) }
.home .buckets button[aria-pressed=true] { background:#e5efff; color:#154eaf; }
.home .buckets span { color:#215fc8; font-weight:600; }
.home article { display:grid; grid-template-columns:minmax(0,1fr) auto; gap:6px 10px; align-items:center; padding:16px 0; }
.home .subject { gap:6px; }
.home .subject strong { color:var(--text-strong); font-size:var(--font-section); }
.home .day-actions { gap:4px; justify-content:flex-end; }
.home .day-actions button { padding-inline:6px; }
.home button.primary { padding-inline:12px; }
.home .day-actions:has(button+button) { grid-column:1/-1; flex-direction:row; align-items:center; justify-content:flex-start; }
.home .day-actions svg { display:block; }
.status-line { display:flex; gap:4px 10px; flex-wrap:wrap; align-items:center; grid-column:1/-1; }
.status-line b { font-weight:500; color:#2058ab; background:#eef5ff; border-radius:5px; padding:2px 7px; }
.urgent .status-line b { background:#fff1e3; color:#a5450c; }
.status-line .urgent { color:#b63125; }
.progress { display:inline-flex; align-items:center; gap:6px; color:#215cad; }
progress { width:64px; height:5px; border:0; border-radius:4px; overflow:hidden; accent-color:#215fc8; }
progress::-webkit-progress-bar { background:#e7edf6; }
progress::-webkit-progress-value { background:#3778d9; }
@container(max-width:510px) {
  .home .day-head h2 { flex:1 0 100%; }
  .home .day-head { justify-content:flex-start; gap:0 4px; }
  .home .day-head .quiet { margin-left:auto; }
  .home .day-head .all { order:-1; }
  .home .day-head:has(.all) h2 { order:-2; flex:1 0 56%; }
  .home .day-head .quiet { order:-1; }
  .home .day-head h2 { order:-2; flex:1 0 56%; }
  .home .day-head .finish { gap:3px; }
  .home .buckets.queues button { padding-inline:5px; }
  .home article { padding-block:10px; }
  .home .subject strong { font-size:var(--font-body); }
  .home .day-actions button { padding-inline:2px; }
  .home button.primary { padding-inline:8px; }
}
@container (max-width:360px){
  .buckets{justify-content:space-between}
  .buckets button{gap:3px;padding-inline:2px}
  .day-head:has(.all) h2{flex-basis:100%}
  .day-head{justify-content:space-between}
  .day-head button{padding-inline:1px}
  .day-head .finish{gap:2px}
  article{padding-block:8px}
}
@container(max-width:385px) {
  .home .day-actions:has(.submit) { display:grid; grid-template-columns:max-content max-content; column-gap:14px; }
  .home .day-actions button { justify-content:flex-start; }
  .home .day-actions button.primary { justify-content:center; }
  .home .day-head .finish { padding-inline:1px; }
  .home .day-head .finish svg { display:none; }
}
</style>
