<script setup lang="ts">
import { computed, onBeforeUnmount, ref } from 'vue'
import { get, post } from './api'
import { message } from './formSupport'
import { edits, workflows, validMinutes, type Sample } from './impact'

const props=defineProps<{ tenant:string; taskId:string }>()
const path='/impact/tasks/'+encodeURIComponent(props.taskId)
const expanded=ref(false), busy=ref(false), removing=ref(false)
const saved=ref<Sample>()
const workflow=ref(''), changes=ref(''), manual=ref(''), assisted=ref('')
const issue=ref(''), note=ref('')
const valid=computed(()=>workflow.value && changes.value && validMinutes(manual.value,1) && validMinutes(assisted.value,0))
let closed=false
onBeforeUnmount(()=>{closed=true})
async function sync(action:'read'|'save'|'remove') {
  if (busy.value || (action==='save' && !valid.value)) return
  busy.value=true
  issue.value=note.value=''
  try {
    const next=action==='read' ? await get<Sample>(props.tenant,path) :
      await post<Sample>(props.tenant,path,{confirmed:true,version:saved.value?.version,remove:action==='remove',
        ...(action==='save'?{workflow:workflow.value,manual:Number(manual.value),assisted:Number(assisted.value),changes:changes.value}:{})})
    if (closed) return
    saved.value=next
    workflow.value=next.workflow??''
    changes.value=next.changes??''
    manual.value=String(next.manual??'')
    assisted.value=String(next.assisted??'')
    if (action!=='read') {
      note.value=action==='save'?'已记录，再次打开可修改或撤回。':'已撤回，汇总将不再包含这条记录。'
      expanded.value=false
    }
  } catch (e) {
    issue.value=message(e)
  } finally { busy.value=removing.value=false }
}
function toggle() {
  if (busy.value) return
  expanded.value=!expanded.value
  saved.value=undefined
  issue.value=note.value=''
  removing.value=false
  if (expanded.value) void sync('read')
}
</script>

<template>
  <section class="impact-entry" aria-label="AI 协作反馈">
    <button type="button" class="tf-link" :aria-expanded="expanded" :disabled="busy" @click="toggle">
      {{ expanded?'收起反馈':'这次用 AI 省时了吗？' }}
    </button>
    <span v-if="note" role="status" class="ux-caption">{{ note }}</span>
    <div v-if="expanded" class="tf-stack">
      <p class="tf-hint">自愿记录。每类流程满 3 名负责人后，管理者只能看到汇总。缺少实际对照时请跳过。</p>
      <p v-if="busy" role="status">{{ saved?'正在保存…':'正在读取…' }}</p>
      <p v-if="issue" class="tf-error" role="alert">{{ issue }} <button type="button" class="tf-link" :disabled="busy" @click="sync('read')">重新读取</button></p>
      <template v-if="saved">
        <label class="tf-field">AI 参与的流程
          <select v-model="workflow" :disabled="busy"><option value="">请选择</option><option v-for="(label,key) in workflows" :key="key" :value="key">{{ label }}</option></select>
        </label>
        <label class="tf-field">同类工作纯人工用时（分钟）
          <input v-model="manual" inputmode="numeric" maxlength="5" :disabled="busy" placeholder="1 到 10080" />
        </label>
        <label class="tf-field">本次人工用时（分钟，含核对、返工）
          <input v-model="assisted" inputmode="numeric" maxlength="5" :disabled="busy" placeholder="0 到 10080，不含机器等待" />
        </label>
        <label class="tf-field">对 AI 初稿做了多少修改
          <select v-model="changes" :disabled="busy"><option value="">请选择</option><option v-for="(label,key) in edits" :key="key" :value="key">{{ label }}</option></select>
        </label>
        <div class="tf-row" v-if="removing">
          <span>撤回这条记录？</span>
          <button type="button" class="tf-link" :disabled="busy" @click="removing=false">保留</button>
          <button type="button" class="tf-btn" :disabled="busy" @click="sync('remove')">确认撤回</button>
        </div>
        <div class="tf-row" v-else>
          <button type="button" class="tf-btn primary" :disabled="busy || !valid" @click="sync('save')">保存反馈</button>
          <button v-if="saved.workflow" type="button" class="tf-link" :disabled="busy" @click="removing=true">撤回记录</button>
        </div>
      </template>
    </div>
  </section>
</template>
<style scoped>
.impact-entry { overflow-wrap:anywhere; min-width:0 }
.impact-entry select,.impact-entry input { width:100%; min-width:0; max-width:100%; box-sizing:border-box }
.impact-entry p { margin:0 }
</style>
