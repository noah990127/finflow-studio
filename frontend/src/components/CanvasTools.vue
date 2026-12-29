<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { History, Sparkles } from 'lucide-vue-next'
import { api, request } from '../api/client'
import {compareCanvasFigures,figureSummary} from '../domain/agentCrewRun'
import type { Passage, DraftEdit } from '../domain/assistantCanvas'

type Source={id:string;version:number}
type Evidence={sources:Source[];available:Array<Source & {name:string}>}
type Answer={text:string;evidence?:string}
const props=defineProps<{id:string;version:number;body:string;passage?:Passage;dirty:boolean;disabled:boolean}>()
const emit=defineEmits<{edit:[change:DraftEdit];restore:[body:string];clear:[]}>()
const root='/api/assistant/canvases/'+encodeURIComponent(props.id)
const sources=ref<Evidence>(), source=ref(''), evidenceError=ref('')
const opened=ref<'history'|'review'|'suggestion'>(), chosen=ref(1), previous=ref('')
const error=ref(''), busy=ref(false), suggestion=ref<Answer>(), edit=ref<DraftEdit>()
const review=ref(false)
const changes=computed(()=>!review.value && edit.value ? compareCanvasFigures(edit.value.selection.text,edit.value.text):undefined)
const ready=computed(()=>!busy.value && !props.disabled && !!props.passage && props.passage.text.length<=8000)
const chosenSource=computed(()=>sources.value?.available.find(r=>r.id===source.value))
const nameOf=(ref:Source)=>sources.value?.available.find(c=>c.id===ref.id)?.name || '原资料'
const keyOf=(ref:Source)=>ref.id+'/'+ref.version
let generation=0
function dismiss(){
  generation++
  busy.value=false
  error.value=''
  suggestion.value=edit.value=undefined
  previous.value=''
  opened.value=undefined
  source.value=''
}
watch(()=>[props.body,props.version],dismiss)
onBeforeUnmount(dismiss)
onMounted(async()=>{
  try{ sources.value=await request<Evidence>(root+'/evidence') }
  catch{ evidenceError.value='资料暂时不可用，可关闭后重新打开。' }
})
async function historical(){
  dismiss()
  opened.value='history'
  busy.value=true
  const token=generation
  try {
    const old=await api.nativeDocument('deliverables',props.id,chosen.value)
    if (token===generation) previous.value=old.content
  }catch(e){ if(token===generation) error.value=e instanceof Error?e.message:'读取失败' }
  finally{ if(token===generation)busy.value=false }
}
async function ask(action:'POLISH'|'EXPAND'|'CHECK'){
  if (!ready.value || !props.passage) return
  const choice=chosenSource.value
  if (source.value && !choice) return
  dismiss()
  review.value=action==='CHECK'
  opened.value='suggestion'
  busy.value=true
  const selection=props.passage
  const token=generation, original=props.body
  try{
    const answer=await request<Answer>(root+'/suggest',{method:'POST',body:JSON.stringify({
      version:props.version,action,text:selection.text,confirmed:true,
      source:review.value && choice?{id:choice.id,version:choice.version}:undefined,
    })},105000)
    if (token!==generation || props.body!==original) return
    suggestion.value=answer
    edit.value={selection,original,text:answer.text}
  }catch(e){ if (token===generation) error.value=e instanceof Error?e.message:'未收到建议，请稍后重试。' }
  finally{ if (token===generation) busy.value=false }
}
function toggleReview(){
  const was=opened.value
  dismiss()
  if (was!=='review') opened.value='review'
}
</script>

<template>
  <aside class="canvas-tools ux-surface" aria-label="画布工具">
    <div class="tools">
      <template v-if="passage && !opened">
        <span v-if="passage.text.length>8000" role="alert">请选取 8000 字以内的片段。</span>
        <template v-else>
          <span class="ux-caption"><Sparkles :size="14"/> 将选中 {{ passage.text.length }} 字发给工作台模型</span>
          <button type="button" :disabled="!ready" @click="ask('POLISH')">改专业点</button>
          <button type="button" :disabled="!ready" @click="ask('EXPAND')">扩写</button>
          <button type="button" :disabled="!ready" @click="toggleReview">核对数据</button>
        </template>
        <button type="button" @click="emit('clear')">取消选区</button>
      </template>
      <span v-else-if="!opened" class="ux-caption">选中文字请 AI 修改，双击预览文字可直接编辑。</span>
      <button v-if="!opened" type="button" class="history" :disabled="disabled" @click="historical">
        <History :size="15"/>原文与版本
      </button>
      <button v-else type="button" class="history" @click="dismiss">收起</button>
    </div>
    <template v-if="opened==='review' && passage">
      <p>核对这 {{ passage.text.length }} 字。选择资料后会同时发送指定版本的已解析片段。</p>
      <div class="tools">
        <select aria-label="选择核对依据" v-model="source">
          <option value="">仅检查选区内的一致性</option>
          <option v-for="item in sources?.available" :value="item.id" :key="keyOf(item)">
            {{ sources?.sources.some(s=>keyOf(s)===keyOf(item))?'原资料 · ':'' }}{{ item.name }} · 第 {{ item.version }} 版
          </option>
        </select>
        <button type="button" :disabled="!ready" @click="ask('CHECK')">开始核对</button>
      </div>
    </template>
    <template v-if="opened==='history'">
      <div class="tools">
        <label>查看第 <input type="number" aria-label="查看版本" min="1" :max="version" v-model.number="chosen"
          :disabled="busy" @input="previous=''" /> 版，共 {{ version }} 版</label>
        <button type="button" :disabled="busy || !Number.isInteger(chosen) || chosen<1 || chosen>version" @click="historical">查看</button>
        <button v-if="!busy && !error && previous && chosen<version" type="button" :disabled="dirty || disabled"
          @click="emit('restore',previous);dismiss()">恢复到草稿</button>
      </div>
      <p v-if="dirty" class="ux-caption">请先保存当前修改，再恢复旧版。</p>
      <p v-if="sources?.sources.length">本次 AI 协作所用的资料
        <a v-for="item in sources.sources" :key="keyOf(item)" :href="'/api/files/'+encodeURIComponent(item.id)+'/download?version='+item.version" download>
          {{ nameOf(item) }} · 第 {{ item.version }} 版
        </a>
      </p>
      <pre v-if="previous">{{ previous }}</pre>
    </template>
    <p v-if="evidenceError && (opened==='history'||opened==='review')" role="alert">{{ evidenceError }}</p>
    <p v-if="busy" role="status">{{ opened==='history'?'读取历史版本…':'正在处理选区，修改草稿将忽略这次建议…' }}</p>
    <p v-if="error" role="alert">{{ error }}</p>
    <section v-if="suggestion && edit" aria-label="AI 建议">
      <strong>{{ review?'核对意见':'建议稿' }}</strong>
      <pre>{{ suggestion.text }}</pre>
      <p v-if="changes" role="alert">
        数字有变化，请先核对。
        <span v-if="changes.added.length">新增 {{ figureSummary(changes.added) }}。</span>
        <span v-if="changes.omitted.length">未保留 {{ figureSummary(changes.omitted) }}。</span>
        <span v-if="changes.repeated.length">出现次数变化 {{ figureSummary(changes.repeated) }}。</span>
        <span v-if="changes.reordered">数字顺序已变化，请对照原文核对每个数字对应的项目。</span>
      </p>
      <details v-if="suggestion.evidence"><summary>实际核对的资料片段</summary><pre>{{ suggestion.evidence }}</pre></details>
      <details><summary>所选原文</summary><pre>{{ edit.selection.text }}</pre></details>
      <button v-if="!review" type="button" :disabled="disabled" @click="emit('edit',edit);dismiss()">替换选区</button>
      <button type="button" @click="dismiss">保留原文</button>
    </section>
  </aside>
</template>
<style scoped>
.canvas-tools{padding:0 12px;background:#f2f7fc;border-bottom:1px solid #d8dee4;line-height:1.5;overflow:auto;overflow-wrap:anywhere;max-height:39%;flex:none}
.tools{display:flex;align-items:center;gap:4px 8px;flex-wrap:wrap}
.tools span{display:inline-flex;align-items:center;gap:4px}
button,select,input{min-height:36px;max-width:100%;box-sizing:border-box;font:inherit;color:#1e5599;border:0;background:transparent;cursor:pointer}
button:hover{background:#e1edf9}
button:disabled{opacity:.5;cursor:default}
.history{margin-left:auto}
input{width:5em;border:1px solid #c2cfdb}
select,input{background:white}
summary{min-height:36px;cursor:pointer}
pre{white-space:pre-wrap;font:inherit;max-height:23vh;overflow:auto}
a{display:inline-block;padding:6px}
p,pre{margin:6px 0}
[role=alert]{color:#963417}
</style>
