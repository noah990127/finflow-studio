<script setup lang="ts">
import { computed, defineAsyncComponent, nextTick, ref, watch } from 'vue'
import { ArrowUpRight, ClipboardCopy, Download, FileText } from 'lucide-vue-next'
import type { Brief } from './types'
import { dateTime, statusLabels } from './labels'
import { downloadReport, metrics, previewTotal, reportDocument, sectionTitle, snapshot } from './workReport'

const CanvasAction=defineAsyncComponent(()=>import('../components/CanvasAction.vue'))
const props=defineProps<{ brief:Brief; tenant:string; actor:string; projectId?:string }>()
function compose(){ return reportDocument(props.brief,props.tenant,location.href,'canvas') }
const emit=defineEmits<{ open:[id:string] }>()
const report=computed(()=>props.brief.report)
const reportScope=computed(()=>{
  const {filter,unitId,projectId,owner}=props.brief
  return JSON.stringify([filter,unitId,projectId,owner,report.value?.scope,report.value?.period])
})
const note=ref('')
const manual=ref('')
const field=ref<HTMLTextAreaElement>()
const expanded=ref<string[]>([])
watch(()=>props.brief, (next,previous)=>{
  note.value=manual.value=''
  if (next.report?.scope!==previous.report?.scope || next.filter!==previous.filter) expanded.value=[]
})

async function copy() {
  const brief=props.brief
  note.value=manual.value=''
  const text=reportDocument(brief,props.tenant,location.href)
  try {
    await navigator.clipboard.writeText(text)
    if (brief===props.brief) note.value='简报与引用链接已复制，请按授权范围使用。'
  } catch {
    if (brief!==props.brief) return
    note.value='浏览器未允许直接复制，请复制下方已选中文本。'
    manual.value=text
    await nextTick()
    field.value?.focus()
    field.value?.select()
  }
}
function download() {
  manual.value=''
  try {
    downloadReport(props.brief,props.tenant)
    note.value='已请求下载 HTML 文件。用浏览器打开可打印或另存为 PDF，请按授权范围保管。'
  } catch {
    note.value='浏览器无法下载，可以改用「复制简报」。'
  }
}
function toggle(key:string) {
  expanded.value=expanded.value.includes(key)?expanded.value.filter(v=>v!==key):[...expanded.value,key]
}
</script>

<template>
  <section v-if="report" class="work-report ux-surface" :aria-label="report.heading">
    <div class="mast">
      <div>
        <div class="ux-caption scope">{{ report.scope }}</div>
        <h3 class="ux-section-title"><FileText :size="17" aria-hidden="true"/>{{ report.heading }}</h3>
        <div class="ux-caption">{{ report.period }} · {{ report.zone }}</div>
      </div>
      <div class="commands">
        <CanvasAction :copy="{actor,tenant,projectId,kind:'REPORT_COPY',reportScope,compose}"/>
        <button type="button" class="copy" @click="copy"><ClipboardCopy :size="15" aria-hidden="true"/>复制简报</button>
        <button type="button" title="下载可打印的 HTML 报告" @click="download"><Download :size="15" aria-hidden="true"/>下载简报</button>
      </div>
    </div>
    <p v-if="note" role="status">{{ note }}</p>
    <textarea v-if="manual" ref="field" :value="manual" readonly rows="5" aria-label="简报与引用链接"/>
    <p class="highlight">{{ report.highlight }}</p>
    <dl aria-label="本期任务变化">
      <div v-for="[key,value] in metrics(report)" :key="key">
        <dt class="ux-caption">{{ key }}</dt>
        <dd :class="{accepted:key==='验收通过' && value}">{{ value }}</dd>
      </div>
    </dl>
    <p class="ux-caption">{{ snapshot(report) }}</p>
    <section v-for="section in report.sections" :key="section.kind" class="part" :data-group="section.kind">
      <div class="part-head">
        <h4>{{ sectionTitle(section,report) }}</h4>
        <span class="ux-caption">{{ previewTotal(section.total,section.items.length) }}</span>
      </div>
      <div v-for="row in section.items.slice(0,expanded.includes(section.kind) ? undefined : 2)" :key="row.id" class="entry">
        <div class="title">
          <button type="button" :title="'核对原任务 · '+row.title" @click="emit('open',row.id)">
            {{ row.title }} <ArrowUpRight :size="14" aria-hidden="true"/>
          </button>
          <span class="flag">{{ row.reason || statusLabels[row.status] || row.status }}</span>
        </div>
        <div class="meta ux-caption">
          <span>{{ row.owner }}</span>
          <span v-if="row.project">{{ row.project }}</span>
          <span>{{ row.priority }} · {{ row.progress }}%</span>
          <span v-if="row.due && section.kind!=='DONE'">截止 {{ row.due }}</span>
          <span v-else>更新 {{ row.change }}</span>
        </div>
        <p v-if="row.note" class="excerpt">{{ row.note }}</p>
        <p v-if="row.next" class="next"><b>下一步</b>{{ row.next }}</p>
      </div>
      <button v-if="section.items.length>2" type="button" class="toggle" :aria-expanded="expanded.includes(section.kind)"
          @click="toggle(section.kind)">
        {{ expanded.includes(section.kind) ? '收起' : '再看 '+(section.items.length-2)+' 项' }} · {{ section.title }}
      </button>
    </section>
    <details class="notes">
      <summary>统计口径 · {{ dateTime(brief.asOf) }}</summary>
      <p>{{ brief.method }}</p>
      <p>各事件分别按任务计数，同一任务可发生多类事件。近期交付按当前截止日排期，需协调和待验收也包含本期未更新的任务。</p>
    </details>
  </section>
</template>

<style scoped>
.work-report { container-type:inline-size; min-width:0; overflow-wrap:anywhere; margin-block:12px; }
.mast,.part-head,.commands,.title,.meta,.mast h3 { display:flex; gap:6px 12px; align-items:center; flex-wrap:wrap; }
.mast,.part-head,.title { justify-content:space-between; }
.mast > div:first-child { flex:1 1 245px; min-width:0; }
.scope { color:#27599f; font-weight:600; }
.mast h3 { flex-wrap:nowrap; margin-block:6px; gap:6px; }
button { display:inline-flex; padding:0; border:0; background:transparent; cursor:pointer; min-height:36px;
  color:#205ab7; align-items:center; gap:6px; max-width:100%; text-align:left; overflow-wrap:anywhere; white-space:normal; }
button:focus-visible,summary:focus-visible { outline:2px solid #2869bb; outline-offset:2px; }
button:hover { text-decoration:underline; }
button svg, .mast h3 svg { flex:none; }
.commands { gap:8px; }
.commands button { border:1px solid #cbd8ed; padding:5px 10px; border-radius:8px; }
.commands :deep(.open-canvas) { background:#225fb6; border:1px solid #225fb6; border-radius:8px; padding:5px 10px; color:#fff; }
.commands :deep(.open-canvas:hover) { background:#174b91; }
.commands :deep(.canvas-issue) { flex-basis:100%; }
@container(max-width:390px) {
  .commands { gap:5px; }
  .commands button,.commands :deep(.open-canvas) { padding-inline:8px; }
  .commands button svg,.commands :deep(.open-canvas svg) { display:none; }
}
p { margin:6px 0; line-height:1.65; }
textarea { box-sizing:border-box; width:100%; border:1px solid #bfcee4; padding:8px; border-radius:8px; }
.highlight { margin-top:14px; padding:12px 14px; background:var(--surface-hover); border-left:3px solid #407fc6;
  border-radius:0 8px 8px 0; color:var(--text-strong); }
dl { display:grid; grid-template-columns:repeat(6,minmax(0,1fr)); margin:12px 0 8px; gap:10px; }
dl div { display:flex; flex-direction:column; min-width:0; }
dd { margin:1px 0 0; color:var(--text-strong); font-weight:600; font-size:var(--font-title); font-variant-numeric:tabular-nums; }
.accepted { color:#126e55; }
.part { margin-top:18px; --tint:#3866a5; --wash:#f0f5fb; }
.part[data-group=DONE] { --tint:#127054; --wash:#ecf8f1; }
.part[data-group=HELP] { --tint:#a33923; --wash:#fff1e9; }
.part[data-group=REVIEW] { --tint:#835408; --wash:#fff7e2; }
.part-head { border-bottom:1px solid #e4ebf3; padding-bottom:8px; }
h4 { margin:0; color:var(--text-strong); font-weight:600; }
h4::before { content:""; display:inline-block; height:10px; width:4px; background:var(--tint); border-radius:2px; margin-right:8px; }
.entry { padding-block:6px 8px; }
.entry + .entry { border-top:1px solid #edf1f6; }
.title { row-gap:0; }
.title button { flex:1 1 160px; min-width:0; font-weight:600; }
.flag { color:var(--tint); background:var(--wash); padding:2px 8px; border-radius:6px; }
.meta { gap:3px 10px; margin-top:2px; }
.meta span { max-width:100%; }
.next b { margin-right:8px; }
.excerpt,.next { margin:6px 0 0; }
.notes { margin-top:12px; }
summary { min-height:36px; padding-block:8px; color:#47638a; cursor:pointer; box-sizing:border-box; }
@container (max-width:550px) { dl { grid-template-columns:repeat(3,minmax(0,1fr)); } }
@container (max-width:290px) { dl { grid-template-columns:repeat(2,minmax(0,1fr)); } .commands button { padding-inline:6px; } }
</style>
