<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { Globe, X } from 'lucide-vue-next'
import { api, type ManualBrowserVersion, type ManualBrowserComponentPayload } from '../api/client'
const props=defineProps<{projectId:string;sessionId:string;stageId:string;stageTitle:string}>()
const emit=defineEmits<{saved:[]}>()
const origin=import.meta.env.VITE_MANUAL_RECORDER_ORIGIN||'http://127.0.0.1:5186'
const versions=ref<ManualBrowserVersion[]>([]), error=ref(''), open=ref(false), loading=ref(false), frame=ref<HTMLIFrameElement>()
const nonce=ref(''), selected=ref<ManualBrowserVersion>(), restore=ref<Record<string,unknown>>(), bridgeReady=ref(false)
let revision=0
const url=computed(()=>origin+'/?'+new URLSearchParams({studio:'1',workflowId:props.sessionId,stepId:props.stageId,title:props.stageTitle,parentOrigin:location.origin,nonce:nonce.value,...(selected.value?{recordId:selected.value.recorderId}:{})}))
async function load(){
  const key=++revision; loading.value=true; error.value=''
  try { const data=await api.manualBrowserVersions(props.projectId,props.sessionId,props.stageId); if(key===revision)versions.value=data }
  catch(e){if(key===revision)error.value=e instanceof Error?e.message:'读取网页组件失败'}
  finally{if(key===revision)loading.value=false}
}
function close(){open.value=false;bridgeReady.value=false;restore.value=undefined;nonce.value=''}
watch(()=>[props.projectId,props.sessionId,props.stageId],()=>{close();versions.value=[];void load()},{immediate:true})
async function show(item?:ManualBrowserVersion){
  error.value='';selected.value=item;restore.value=undefined
  const refKey=revision
  try{if(item)restore.value=(await api.manualBrowserVersion(props.projectId,props.sessionId,props.stageId,item.id)).program}
  catch(e){error.value=e instanceof Error?e.message:'技术组件无法读取';return}
  if(refKey!==revision)return
  nonce.value=crypto.randomUUID();bridgeReady.value=false;open.value=true
}
async function receive(event:MessageEvent){
  if(!open.value||event.origin!==origin||event.source!==frame.value?.contentWindow)return
  const m=event.data
  if(!m||m.nonce!==nonce.value||m.workflowId!==props.sessionId||m.stepId!==props.stageId)return
  if(m.type==='nexus-manual-ready'){
    bridgeReady.value=true
    if(restore.value)frame.value?.contentWindow?.postMessage({type:'nexus-manual-restore',nonce:nonce.value,workflowId:props.sessionId,stepId:props.stageId,program:JSON.parse(JSON.stringify(restore.value))},origin)
    return
  }
  if(m.type!=='nexus-manual-save')return
  const key=revision, activeNonce=nonce.value
  try{
    await api.saveManualBrowserVersion(props.projectId,props.sessionId,props.stageId,m.payload as ManualBrowserComponentPayload)
    if(key!==revision||activeNonce!==nonce.value)return
    emit('saved');await load()
    frame.value?.contentWindow?.postMessage({type:'nexus-manual-saved',nonce:activeNonce,workflowId:props.sessionId,stepId:props.stageId},origin)
  }catch(e){if(key===revision){error.value=e instanceof Error?e.message:'组件保存失败';frame.value?.contentWindow?.postMessage({type:'nexus-manual-save-error',nonce:activeNonce,workflowId:props.sessionId,stepId:props.stageId},origin)}}
}
window.addEventListener('message',receive)
onBeforeUnmount(()=>{window.removeEventListener('message',receive);close()})
</script>
<template>
  <details class="manual-component">
    <summary><Globe :size="15"/> <span>技术组件 · 网页固定脚本</span><small>{{ versions.length?versions.length+' 个版本':'未录制' }}</small></summary>
    <p v-if="loading">读取技术组件中…</p>
    <p v-if="error" role="alert" class="manual-error">{{ error }}</p>
    <div v-for="v in versions" :key="v.id" class="manual-version">
      <div><strong>{{ v.title }}</strong><small>{{ v.stepCount }} 步 · {{ v.status==='VERIFIED'?'人工验收通过':'已录制，待验收' }}</small></div>
      <button class="text-button" @click="show(v)">打开 / 执行</button>
      <a v-for="a in v.artifacts.filter(x=>x.part==='script')" :key="a.resourceId" :href="'/api/files/'+a.resourceId+'/download?version='+a.version">脚本</a>
    </div>
    <button class="text-button" @click="show()">＋ 录制网页操作</button>
    <p class="muted">只绑定当前工序，不改变原工作流。登录和业务验收由人工完成。</p>
  </details>
  <Teleport to="body">
    <div v-if="open" class="manual-overlay" role="dialog" aria-modal="true" aria-label="网页操作技术组件">
      <section class="manual-dialog">
        <header><div><strong>网页操作技术组件</strong><small>{{ stageTitle }}</small></div><button class="text-button" @click="close" aria-label="关闭录制面板"><X :size="20"/></button></header>
        <p v-if="error" class="manual-error" role="alert">{{ error }}；录制仍保留在本机。</p>
        <p v-if="!bridgeReady" class="manual-hint">正在连接本机录制服务。如果未打开，请启动独立录制服务后重试。</p>
        <iframe ref="frame" :src="url" title="人工录制与重放" class="manual-frame"/>
      </section>
    </div>
  </Teleport>
</template>
<style scoped>
.manual-component{border:1px solid #dbe4ee;border-radius:9px;padding:12px 16px;margin:14px 0;color:#344960}.manual-component summary{cursor:pointer;display:flex;gap:8px;align-items:center;font-weight:600}.manual-component summary small{margin-left:auto;font-weight:400;color:#64748b}.manual-component p{margin:10px 0;font-size:13px}.manual-version{display:flex;gap:14px;align-items:center;padding:12px 0;border-bottom:1px solid #e7edf4}.manual-version>div{flex:1;min-width:0;overflow-wrap:anywhere}.manual-version small,.manual-dialog header small{display:block;color:#64748b;font-size:12px;margin-top:4px}.manual-version a{font-size:13px;color:#2368ce}.manual-error{padding:9px;color:#a14b22;background:#fff3e8}.manual-overlay{position:fixed;inset:0;background:#13233866;z-index:4000;display:grid;place-items:center;padding:20px}.manual-dialog{background:white;border-radius:12px;width:min(1120px,100%);height:min(860px,100%);display:flex;flex-direction:column;overflow:hidden}.manual-dialog header{border-bottom:1px solid #dbe4ee;padding:14px 20px;display:flex;align-items:center;justify-content:space-between}.manual-hint{font-size:13px;color:#64748b;padding:8px 20px}.manual-frame{flex:1;width:100%;min-height:0;border:0}.muted{color:#64748b}
</style>
