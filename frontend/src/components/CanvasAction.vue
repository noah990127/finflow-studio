<script setup lang="ts">
import { nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { PanelsTopLeft, X } from 'lucide-vue-next'
import { api, request } from '../api/client'
import { startingProject } from '../domain/personalStart'
import type { TeamCopy } from '../teamops/teamCanvas'
import NativeDocument from './NativeDocument.vue'

const props = defineProps<{sessionId?:string; messageId?:string; answerRunId?:string; runId?:string; copy?:TeamCopy}>()
type Canvas={resourceId:string;projectId:string;name:string;origin:string}
const canvas=ref<Canvas>(), panel=ref<HTMLDialogElement>()
const busy=ref(false), issue=ref(''), dirty=ref(false)
const recoverable=ref(true), saving=ref(false)
let seq=0
const destination=ref('')
// Keep the exact resource, never a second copy of a report's text. The live
// board may recompute its statistics while the private draft is open.
const pending=ref<Canvas>()
const openedScope=ref('')
const loaded=ref(false)
const scope=()=>props.copy?.reportScope ?? ''
onBeforeUnmount(()=>{seq++})
watch([()=>props.sessionId,()=>props.messageId,()=>props.answerRunId,()=>props.runId,
  ()=>props.copy?.tenant,()=>props.copy?.actor,()=>props.copy?.projectId,()=>props.copy?.kind],()=>{
  seq++
  panel.value?.close()
  canvas.value=pending.value=undefined
  issue.value=''
  busy.value=dirty.value=false
})
watch(scope,()=>{pending.value=undefined})
// The selected text stays client-side. The editor resolves it against its
// own current version after authorization and local draft recovery.
const initialSelection=ref('')
defineExpose({openSelection:(text:string)=>open(false,text)})
async function open(resume=false,text=''){
  if (busy.value || panel.value?.open) return
  const mine=++seq
  initialSelection.value=text
  issue.value=''
  busy.value=true
  try{
    let result:Canvas
    openedScope.value=scope()
    if(resume){
      const draft=pending.value
      if (!draft || !props.copy || props.copy.kind!=='REPORT_COPY') return
      const project=(await api.listProjects()).find(p=>p.status==='ACTIVE' && p.id===draft.projectId)
      if (mine!==seq || pending.value!==draft) return
      if (!project) throw new Error('原副本所在的个人项目已不可用，请检查访问权限。')
      destination.value=project.name
      // NativeDocument checks the current user's access against the server
      // before looking up this resource's tab-local draft.
      result=draft
    }else if(props.copy){
      const {actor,tenant,projectId,kind,compose}=props.copy
      // Snapshot at click time. A refresh of the underlying board must not
      // change the text, destination or an open editor.
      const content=compose()
      const projects=(await api.listProjects()).filter(p=>p.status==='ACTIVE')
      if (mine!==seq) return
      const target=projectId?projects.find(p=>p.id===projectId):startingProject(actor,projects)
      if (projectId && !target) throw new Error('个人项目已变化，请刷新后重试。')
      destination.value=target?.name || '个人空间'
      result=await request<Canvas>('/api/assistant/canvases/personal-copy',{method:'POST',
        body:JSON.stringify({actor,tenant,kind,projectId:target?.id || '',content,confirmed:true})})
    } else {
      result=await request<Canvas>('/api/assistant/canvases',{method:'POST',body:JSON.stringify(props)})
    }
    if (mine!==seq) return
    loaded.value=false
    canvas.value=result
    dirty.value=false
    await nextTick()
    if (mine===seq) panel.value?.showModal()
  }catch(e){
    if (mine===seq) issue.value=e instanceof Error ? e.message:'画布打开失败，请重试。'
  }finally{ if (mine===seq) busy.value=false }
}
function closed(){
  initialSelection.value=''
  const projectId=canvas.value?.projectId
  if (props.copy?.kind==='REPORT_COPY' && canvas.value && loaded.value && openedScope.value===scope()) {
    if (dirty.value && recoverable.value) pending.value=canvas.value
    else if (pending.value?.resourceId===canvas.value.resourceId) pending.value=undefined
  }
  canvas.value=undefined
  if (projectId) window.dispatchEvent(new CustomEvent('finflow:assistant-action',{
    detail:{type:'REFRESH_WORKSPACE',projectId,refreshWorkspace:true},
  }))
}
function close(){
  if (saving.value) return
  if (dirty.value && !window.confirm(recoverable.value
    ?'修改尚未保存到项目。确认关闭？可以在本标签页重新打开同一份副本恢复暂存内容。'
    :'草稿暂存失败，关闭会丢失本地修改。建议取消并下载草稿。仍要关闭？')) return
  panel.value?.close()
}
</script>

<template>
  <button v-if="pending" class="open-canvas" type="button" :disabled="busy" @click="open(true)"
          title="打开上次未保存的私人副本，与最新统计分开">继续上次草稿</button>
  <button type="button" :title="copy?'在个人工作台保存可编辑副本，不发给团队':'在当前个人项目创建或打开可编辑的成果副本'" class="open-canvas"
          :disabled="busy || (!copy && !sessionId)" @click="open()"><PanelsTopLeft :size="16" aria-hidden="true"/>{{ busy?'正在打开…':pending?(copy?.reportScope==='dependencies'?'编辑最新简报':'编辑最新周报'):copy?'编辑副本':'在画布中编辑' }}</button>
  <p v-if="issue" class="canvas-issue" role="alert">{{ issue }}</p>
  <Teleport to="body">
    <dialog ref="panel" class="canvas-dialog ux-surface" aria-label="成果画布" @keydown.esc.stop @cancel.prevent="close" @close="closed">
      <template v-if="canvas">
        <header>
          <div>
            <h2 class="ux-section-title">{{ canvas.name }}</h2>
            <p v-if="copy" class="ux-caption">私人副本 · 保存在「{{ destination }}」的输出件中。原回答、任务和团队数据保持不变。</p>
            <p v-else class="ux-caption">来自{{ canvas.origin==='CREW'?'AI 成员最终正文':'个人对话' }} · 私人副本 · 原回答和已交付文件保持不变</p>
          </div>
          <button type="button" class="close-canvas" aria-label="关闭画布" :disabled="saving" @click="close"><X :size="18"/></button>
        </header>
        <NativeDocument :key="canvas.resourceId" canvas :resource-id="canvas.resourceId" :project-id="canvas.projectId"
          kind="deliverables" :initial-selection="initialSelection" @state="loaded=$event.version>0; dirty=$event.dirty; recoverable=$event.recoverable; saving=$event.saving" />
      </template>
    </dialog>
  </Teleport>
</template>

<style scoped>
.open-canvas,.close-canvas{display:inline-flex;align-items:center;justify-content:center;gap:6px;padding:4px 8px;min-height:36px;font:inherit;font-size:var(--font-control,14px);color:#215fa3;border:0;background:transparent;cursor:pointer}
.open-canvas:hover,.close-canvas:hover{background:#eef5fc;border-radius:6px}
.canvas-issue{color:#9b352f;overflow-wrap:anywhere}
.canvas-dialog{position:fixed;inset:0 0 0 auto;margin:0;box-sizing:border-box;overflow:hidden;padding:0;border:0;width:min(1100px,92vw);height:100dvh;max-height:none;max-width:100vw;box-shadow:-6px 0 20px #1232;background:white}
.canvas-dialog[open]{display:flex;flex-direction:column}
.canvas-dialog::backdrop{background:#1d2f4344}
.canvas-dialog header{display:flex;justify-content:space-between;align-items:center;gap:8px;padding:14px 20px;border-bottom:1px solid var(--line,#dbe3ed);overflow-wrap:anywhere}
.canvas-dialog header div{min-width:0}
.canvas-dialog header h2,.canvas-dialog header p{margin:0}
.canvas-dialog header h2{display:-webkit-box;-webkit-line-clamp:2;-webkit-box-orient:vertical;overflow:hidden}
.close-canvas{min-width:36px;flex:none}
@media(max-width:760px){.canvas-dialog{width:100vw}.canvas-dialog header{padding:10px 12px}}
</style>
