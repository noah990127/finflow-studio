<script setup lang="ts">
import { computed, defineAsyncComponent, nextTick, ref, shallowRef } from 'vue'
import { ClipboardCopy, FileText, Sparkles } from 'lucide-vue-next'
import DOMPurify from 'dompurify'
import { agentMarkdown } from './agentText'
import { answerDraft, editableAnswer } from './teamCanvas'
import type { Turn } from './teamAgent'
import type { Brief } from './types'
import { post } from './api'
import WorkReportCard from './WorkReportCard.vue'

const CanvasAction=defineAsyncComponent(()=>import('../components/CanvasAction.vue'))
const props=defineProps<{ turn:Turn; actor:string; tenant:string; projectId?:string; scope:Record<string,string> }>()
function compose(){ return answerDraft(props.turn) }
const emit=defineEmits<{ open:[id:string] }>()
const report=shallowRef<Brief>()
const reading=ref(false)
const error=ref('')
const manual=ref(false)
const message=ref('')
const copyField=ref<HTMLTextAreaElement>()
const headings={ answer:'工作助手', ask:'需要你补充', partial:'部分结果', draft:'待核对的草稿' }
const rich=computed(()=>DOMPurify.sanitize(agentMarkdown(props.turn.text),{
  ALLOWED_TAGS:['h1','h2','h3','h4','h5','h6','p','strong','em','blockquote','pre','code','ul','ol','li','hr','br',
    'table','thead','tbody','tr','th','td','del'],
  ALLOWED_ATTR:[], ALLOW_DATA_ATTR:false, ALLOW_ARIA_ATTR:false,
}))
async function copy() {
  manual.value=false
  try {
    await navigator.clipboard.writeText(props.turn.text)
    message.value='已复制回答正文。'
  } catch {
    manual.value=true
    message.value='请复制下方已选中文本。'
    await nextTick()
    copyField.value?.focus()
    copyField.value?.select()
  }
}
async function weekly() {
  if (report.value) { report.value=undefined; return }
  const {unitId,projectId,owner,mine}=props.scope
  reading.value=true
  error.value=''
  try {
    // Recheck access and re-read the current snapshot on every expansion.
    // No detail rows, transfer URLs or notes are added to model history.
    const brief=await post<Brief>(props.tenant,'/brief',{q:'周报',unitId,projectId,owner,mine:mine==='true'})
    if (!brief.report) throw new Error('服务尚未返回结构化周报，请重新查询或联系管理员升级。')
    report.value=brief
  } catch(e) { error.value=(e as Error).message }
  finally { reading.value=false }
}
</script>

<template>
  <div class="result ux-surface" :data-kind="turn.type">
    <div class="intro">
      <strong><Sparkles :size="16" aria-hidden="true"/>{{ headings[turn.type] }}</strong>
      <span v-if="turn.evidence.length" class="ux-caption">依据 {{ turn.evidence.length }} 组</span>
      <CanvasAction v-if="editableAnswer(turn)" :copy="{actor,tenant,projectId,kind:'ANSWER_COPY',compose}"/>
      <button type="button" @click="copy" title="复制回答正文"><ClipboardCopy :size="15" aria-hidden="true"/>复制回答</button>
    </div>
    <p v-if="message" class="ux-caption" role="status">{{ message }}</p>
    <textarea v-if="manual" ref="copyField" aria-label="回答正文" readonly rows="4" :value="turn.text"/>
    <div class="reply" v-html="rich"/>
    <template v-if="turn.evidence.some(e=>e.reportFilter==='WEEK')">
      <button type="button" @click="weekly" :disabled="reading" :aria-expanded="!!report">
        <FileText :size="16" aria-hidden="true"/>{{ reading ? '核对当前权限与进展…' : report ? '收起报告' : '查看最新七日周报' }}
      </button>
      <p v-if="error" role="alert">{{ error }}</p>
      <WorkReportCard v-if="report" :actor="actor" :project-id="projectId" :brief="report" :tenant="tenant" @open="emit('open',$event)"/>
    </template>
  </div>
</template>

<style scoped>
.result { min-width:0; margin-top:12px; overflow-wrap:anywhere; }
.intro,.intro strong,.result button { display:flex; align-items:center; flex-wrap:wrap; gap:6px; }
.intro strong { color:#1d559c; }
.result[data-kind=partial] .intro strong,.result[data-kind=ask] .intro strong { color:#935119; }
.result button { min-height:36px; padding:0; cursor:pointer; text-align:left; background:transparent; color:#235eb3; border:0; }
.result button:disabled { cursor:wait; }
.intro :deep(button:first-of-type) { margin-left:auto; }
textarea { width:100%; box-sizing:border-box; }
.reply { font-size:var(--font-body); line-height:1.7; overflow-wrap:anywhere; }
.reply :deep(:is(h1,h2,h3,h4,h5,h6)) { font-size:var(--font-section); color:var(--text-strong); line-height:1.4; font-weight:600; margin:16px 0 6px; }
.reply :deep(:is(p,ul,ol,blockquote)) { margin:6px 0; }
.reply :deep(:first-child) { margin-top:0; }
.reply :deep(:is(ul,ol)) { padding-left:1.6em; }
.reply :deep(li) { margin-block:4px; }
.reply :deep(li::marker) { color:#2b69bc; }
.reply :deep(blockquote) { padding:8px 12px; background:var(--surface-subtle); border-left:3px solid #b5cce9; }
.reply :deep(strong) { color:var(--text-strong); }
.reply :deep(hr) { border:0; border-top:1px solid #e1e9f4; margin-block:12px; }
.reply :deep(code) { color:#214568; background:var(--surface-subtle); padding:2px 4px; border-radius:4px; }
.reply :deep(pre) { white-space:pre-wrap; background:var(--surface-subtle); padding:12px; }
.reply :deep(table) { border-collapse:collapse; margin-block:10px; max-width:100%; overflow-x:auto; display:block; }
.reply :deep(:is(th,td)) { padding:8px 10px; text-align:left; border-bottom:1px solid #dfe7f2; min-width:5em; }
.reply :deep(th) { background:var(--surface-subtle); color:var(--text-strong); }
</style>
