<script setup lang="ts">
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { useAssistantStore } from '../stores/assistant'
import { api, type GuidedPrompt } from '../api/client'

const props=defineProps<{taskId:string;hasSavedFiles?:boolean}>()
const emit=defineEmits<{talk:[]; finished:[]; resourcesChanged:[]}>()
type Field={kind:'text'|'file';name:string;label:string;workflowField?:string}
type State={pageAction?:string;pageDecision?:string;id:string;status:string;error?:string;preparationReady:boolean;browserRunning:boolean;
  program?:{hash:string;parameters:Field[]};python?:string;last?:{id:string;status:string;programHash:string;accepted?:boolean;submission?:string;completed?:number;actionStarted?:boolean;attachmentUncertain?:boolean;attachmentSelected?:boolean;error?:string}}
const origin=import.meta.env.VITE_MANUAL_RECORDER_ORIGIN||'http://127.0.0.1:5186'
const frame=ref<HTMLIFrameElement>(), prompt=shallowRef<GuidedPrompt>(), state=shallowRef<State>()
const downloaded=ref<Record<string,{id:string;name:string}>>({})
const failedDownload=ref(''), savingName=ref('')
const expectsDownload=computed(()=>{
  const steps=prompt.value?.saved?.program.steps
  return Array.isArray(steps) && steps.some(step=>step?.download)
})
const nonce=crypto.randomUUID()
const src=origin+'/guided?'+new URLSearchParams({parent:location.origin,nonce})
const busy=ref(false), error=ref(''), done=ref(false)
const values=ref<Record<string,string>>({}), uploads=new Map<string,File>()
const defaults=ref<Record<string,string>>({}), copied=ref('')
const labels:Record<string,string>={recipient:'收件人',subject:'主题',body:'正文'}
const fields=computed(()=>state.value?.program?.parameters??[])
const fileFields=computed(()=>fields.value.filter(f=>f.kind==='file'))
const code=computed(()=>state.value?.status)
const site=computed(()=>prompt.value?new URL(prompt.value.url).hostname:'')
const demo=computed(()=>!prompt.value?.saved)
const assistant=useAssistantStore()
const awaitingApproval=computed(()=>demo.value ? code.value==='DRAFT' : code.value==='REVIEW')
const preparingReplay=computed(()=>!demo.value && code.value==='CONFIGURED' && state.value?.last?.id!==props.taskId)
const needsAgent=computed(()=>awaitingApproval.value || preparingReplay.value)
const sameSession=computed(()=>!!prompt.value && prompt.value.sessionId===assistant.sessionId)
watch(needsAgent, pending => {
  if (pending && sameSession.value) assistant.open=true
})
let seq=0, closed=false, waiting=false
let timer:ReturnType<typeof setTimeout>|undefined
const connection=setTimeout(()=>{if(!prompt.value)error.value='暂时无法连接本机浏览器，请确认网页服务已启动。'},8000)
function send(action:string,data:Record<string,unknown>={}){
  waiting=true
  frame.value?.contentWindow?.postMessage({nonce,action,seq:++seq,data:{...data,stored:Object.keys(downloaded.value),failedDownload:failedDownload.value,taskId:props.taskId}},origin)
}
function act(action:string){
  if(busy.value)return
  error.value='';busy.value=true;clearTimeout(timer);send(action)
}
function poll(){
  clearTimeout(timer)
  if(!closed&&!done.value&&['LOGIN_OPEN','REPLAY_LOGIN','REPLAYING','RECORDING','REVIEW'].includes(code.value||'')){
    timer=setTimeout(()=>{if(!busy.value&&!waiting)send('status');else poll()},900)
  }
}
async function init(){
  try{
    const job=await api.guidedPrompt(props.taskId)
    const content={...job.formValues}
    if(job.body){
      const text=await (await fileFor(job.body)).text()
      if(!text.trim()||text.length>50000)throw Error('正文为空或超过 5 万字，请检查成果或改用附件。')
      content.body=text
    }
    defaults.value=content
    const program=job.saved?.program as {parameters?:Field[]}|undefined
    for(const f of program?.parameters??[]){
      if(f.workflowField && content[f.workflowField])values.value[f.name]=content[f.workflowField]
    }
    prompt.value=job
    if(!closed)send('init',job)
  }catch(e){error.value=(e as Error).message}
}
async function receive(e:MessageEvent){
  if(closed||e.origin!==origin||e.source!==frame.value?.contentWindow||e.data?.nonce!==nonce)return
  if(e.data.type==='ready'){clearTimeout(connection);await init();return}
  if(e.data.type!=='result'||e.data.seq!==seq)return
  waiting=false;busy.value=false
  if(e.data.error){
    error.value=e.data.error
    if(state.value?.pageAction==='start'){state.value={...state.value,pageAction:undefined};send('guide-error');return}
    poll();return
  }
  const item=e.data.value.downloaded
  if(item){
    savingName.value=item.file.name;busy.value=true
    try{
      const form=new FormData()
      form.append('file',item.file)
      const response=await fetch('/api/guided-browser/'+encodeURIComponent(props.taskId)+'/downloads/'+encodeURIComponent(item.id),{method:'POST',body:form,credentials:'same-origin'})
      if(!response.ok)throw Error('下载文件已接收，保存到项目资料失败（'+response.status+'）。')
      const saved=await response.json()
      downloaded.value[item.id]={id:saved.id,name:saved.name}
      failedDownload.value='';error.value=''
      emit('resourcesChanged')
      if(!closed)send('status')
    }catch(e){
      error.value=(e as Error).message;failedDownload.value=item.id
      if(!closed)send('status')
    }
    finally{savingName.value='';busy.value=false}
    return
  }
  state.value=e.data.value
  if(failedDownload.value)return
  const attempt=state.value?.last
  if(!demo.value && attempt?.id===props.taskId && ['FAILED','CANCELLED_BEFORE_ACTION','STOPPED'].includes(attempt.status)){
    await finish(false)
    return
  }
  if(demo.value && state.value?.pageAction==='start'  && state.value.preparationReady){await startDemo();return}
  if(demo.value && ['finish','reject'].includes(state.value?.pageAction||'')){act('stop');return}
  if(demo.value && state.value?.pageDecision==='reject'){await finish(false);return}
  if(code.value==='REJECTED'||code.value==='ACCEPTED')await finish(code.value==='ACCEPTED')
  else poll()
}
function download(file:GuidedPrompt['files'][number]){
  return '/api/files/'+encodeURIComponent(file.resourceId)+'/download?version='+file.version
}
async function fileFor(ref:GuidedPrompt['files'][number]){
  const response=await fetch(download(ref),{credentials:'same-origin'})
  if(!response.ok)throw Error('未能读取本轮文件 '+ref.name)
  const blob=await response.blob()
  if(blob.size>10*1024*1024)throw Error('单个附件最多 10 MB，请检查 '+ref.name)
  return new File([blob],ref.name,{type:blob.type})
}
async function startDemo(){
  const job=prompt.value
  if(!job||busy.value)return
  clearTimeout(timer);busy.value=true;error.value='';++seq;waiting=false
  try{
    const files:File[]=[]
    for(const ref of job.files)files.push(await fileFor(ref))
    if(!closed)send('record',{files,fields:{...defaults.value}})
  }catch(e){error.value=(e as Error).message;busy.value=false;send('guide-error')}
}
async function copy(key:string){
  try{
    await navigator.clipboard.writeText(defaults.value[key])
    copied.value=key;error.value=''
  }catch{error.value='无法访问剪贴板，请展开本轮内容并手动复制。'}
}
async function replay(){
  const job=prompt.value
  if(!job||busy.value||demo.value)return
  busy.value=true;error.value=''
  try{
    const files:Record<string,File>={}, params:Record<string,string>={}
    if(job.files.length && job.files.length!==fileFields.value.length)throw Error('本轮文件数量和示范不一致，请先核对资料。')
    for(const f of fields.value){
      if(f.kind==='text'){
        const v=values.value[f.name]??''
        if(!v.trim())throw Error('请填写'+f.label)
        params[f.name]=v
      }else{
        const ref=job.files[fileFields.value.indexOf(f)]
        if(ref){
          files[f.name]=await fileFor(ref)
        }else{
          const file=uploads.get(f.name)
          if(!file)throw Error('请选择'+f.label)
          files[f.name]=file
        }
      }
    }
    if(!closed)send('run',{params,files})
  }catch(e){error.value=(e as Error).message;busy.value=false}
}
function choose(name:string,event:Event){
  const file=(event.target as HTMLInputElement).files?.[0]
  if(file)uploads.set(name,file);else uploads.delete(name)
}
async function finish(accepted:boolean){
  if(busy.value||done.value||!state.value||(accepted && failedDownload.value))return
  const r=state.value
  busy.value=true;error.value=''
  try{
    if(!demo.value&&r.status==='REVIEW'){send('review',{accepted});return}
    if(accepted&&!demo.value&&(r.last?.id!==props.taskId||!r.last?.accepted||r.last.programHash!==prompt.value?.saved?.version.programHash))
      throw Error('本轮执行记录与已保存操作不一致，请核对。')
    if(accepted&&demo.value&&(!r.program||!r.python||r.status!=='DRAFT'))throw Error('操作还没有完整保存。')
    const a=r.last
    const attempt=!demo.value && a?.id===props.taskId && !accepted ? {
      id:a.id,programHash:a.programHash,status:a.status,submission:a.submission,
      actionStarted:a.actionStarted,attachmentSelected:a.attachmentSelected,attachmentUncertain:a.attachmentUncertain,
      completed:a.completed,error:a.error||r.error
    }:undefined
    await api.guidedDecision(props.taskId,{accepted,attempt,
      recording:demo.value&&accepted?{recordId:r.id,program:r.program,script:r.python,verified:false}:null,
      replayHash:demo.value?null:r.last?.programHash})
    done.value=true;emit('finished')
  }catch(e){error.value=(e as Error).message}
  finally{if(!waiting)busy.value=false}
}
window.addEventListener('message',receive)
onBeforeUnmount(()=>{closed=true;clearTimeout(connection);clearTimeout(timer);window.removeEventListener('message',receive)})
</script>

<template>
  <section class="web-assist ux-surface" aria-label="网页办理" aria-live="polite">
    <iframe hidden ref="frame" :src="src" title="网页连接" />
    <p v-if="savingName" role="status">已从网页下载，正在保存到项目资料：{{ savingName }}</p>
    <p v-else-if="!failedDownload && !hasSavedFiles && !Object.keys(downloaded).length && expectsDownload && (code==='REPLAYING' || awaitingApproval)" role="status">{{ awaitingApproval ? '本次尚无文件保存到项目资料，请核对下载结果。' : '正在等待网页下载文件…' }}</p>
    <button v-if="failedDownload" :disabled="busy" @click="failedDownload='';act('status')">重新保存文件</button>
    <p v-if="done">已收到确认，正在更新工作进度…</p>
    <template v-else-if="prompt && state">
      <h3 class="ux-section-title">{{ prompt.title }}</h3>
      <details><summary>查看办理要求</summary><p>{{ prompt.goal }}</p></details>
      <div v-if="prompt.files.length" class="files">本轮资料
        <a v-for="f in prompt.files" :key="f.resourceId" :href="download(f)" :download="f.name">{{ f.name }}</a>
      </div>
      <div v-if="demo && ['LOGIN_OPEN','RECORDING'].includes(code||'')">
        <p v-if="prompt.files.length">示范时，请在 {{ site }} 点击添加附件。本轮文件会自动选中，无需下载。提交前请核对文件名。</p>
        <template v-if="Object.keys(defaults).length">
          <p>网页内可直接选择内容。需要时也可以手动复制。</p>
          <button v-for="(_,key) in defaults" :key="key" class="secondary" @click="copy(String(key))">{{ copied===key?'已复制':'复制' }}{{ labels[key] }}</button>
          <details><summary>查看本轮内容</summary>
            <div v-for="(value,key) in defaults" :key="key">{{ labels[key] }}<pre>{{ value }}</pre></div>
          </details>
        </template>
      </div>
      <template v-if="demo && ['NEW','READY'].includes(code||'')">
        <p>打开 {{ site }} 后先登录。在第一次业务操作前，点网页右下角的「开始示范」。<span v-if="prompt.files.length">点击添加附件会带入上面的文件。</span></p>
        <button :disabled="busy" @click="act('login')">打开网页</button>
      </template>
      <template v-else-if="code==='LOGIN_OPEN'">
        <p>登录不录制。先点网页右下角「开始示范」，看到「示范中」再开始操作。</p>
        <button :disabled="busy || !state.preparationReady" @click="startDemo">{{ prompt.files.length?'开始示范并带入附件':'开始示范' }}</button>
      </template>
      <template v-else-if="code==='RECORDING'">
        <p>在网页右下角查看填写记录。请只提交一次，看到网站结果后再点「结束示范」。</p>
        <button :disabled="busy" @click="act('stop')">结束示范</button>
      </template>
      <template v-else-if="needsAgent">
        <button v-if="!sameSession || !assistant.open" @click="emit('talk')">在 Agent 中继续</button>
        <p v-else>请在右侧 Agent 中继续。</p>
        <Teleport v-if="sameSession" to="#agent-browser-controls">
          <section class="web-assist ux-surface" :aria-label="awaitingApproval ? '网页办理验收' : '本轮网页输入'">
            <strong>{{ prompt.title }}</strong>
            <template v-if="awaitingApproval">
              <p>请根据网站上的办理记录决定是否通过。确认不会再次提交，需要调整时可在下方说明。</p>
              <button :disabled="busy || !!failedDownload" @click="finish(true)">{{ demo ? '通过并保存示范' : '通过并继续' }}</button>
              <button class="secondary" :disabled="busy" @click="finish(false)">不通过，停止</button>
            </template>
            <template v-else>
              <p>请核对本轮内容。操作会在你确认登录后执行一次。</p>
              <template v-for="f in fields" :key="f.name">
                <label v-if="f.kind==='text'">{{ f.label }}<textarea v-if="/正文|说明|备注/.test(f.label)" v-model="values[f.name]"/><input v-else v-model="values[f.name]"/></label>
                <label v-else-if="!prompt.files.length">{{ f.label }}<input type="file" @change="choose(f.name,$event)"/></label>
                <p v-else>{{ f.label }} · {{ prompt.files[fileFields.indexOf(f)]?.name }}</p>
              </template>
              <button :disabled="busy" @click="replay">打开网页继续</button>
            </template>
            <p v-if="error" role="alert">{{ error }}</p>
          </section>
        </Teleport>
      </template>
      <template v-else-if="code==='REPLAY_LOGIN'">
        <p>登录后在网页右下角确认办理一次，请勿手动提交。</p>
        <button :disabled="busy" @click="act('login-ready')">已登录，确认办理一次</button>
      </template>
      <p v-else-if="code==='REPLAYING'">正在网页中办理，请勿重复操作。</p>
      <template v-else>
        <p>这一步无法继续。请先查看网站上的实际结果，避免重复提交。</p>
        <button class="secondary" :disabled="busy" @click="finish(false)">保留进度并停止</button>
      </template>
      <p v-if="state.error" role="alert">{{ state.error }}</p>
    </template>
    <p v-else-if="!error">正在准备网页操作…</p>
    <p v-if="error && !(needsAgent && sameSession && assistant.open)" role="alert">{{ error }}</p>
  </section>
</template>

<style scoped>
.web-assist {
  min-width: 0;
  padding: 16px;
  margin: 12px 0;
  background: var(--blue-050);
  border: 1px solid var(--line);
  border-radius: 8px;
  overflow-wrap: anywhere;
}
.web-assist pre { white-space:pre-wrap; font:inherit; }
.web-assist details { margin-top: 8px; }
.web-assist summary { cursor: pointer; color: var(--blue-700); }
.web-assist p, .files { margin: 8px 0; }
.files a { margin-inline-start: 12px; color: var(--blue-700); }
.web-assist button {
  max-width: 100%;
  min-height: 36px;
  margin: 4px 8px 0 0;
  padding: 6px 12px;
  border: 1px solid transparent;
  border-radius: 6px;
  background: var(--blue-600);
  color: white;
  cursor: pointer;
}
.web-assist button:disabled { opacity: .55; cursor: wait; }
.web-assist .secondary { background: var(--surface); color: var(--blue-700); border-color: var(--line); }
.web-assist label { display: block; margin: 8px 0; }
.web-assist input, .web-assist textarea {
  display: block;
  width: 100%;
  box-sizing: border-box;
  padding: 8px;
  border: 1px solid var(--line);
  border-radius: 6px;
  background: var(--surface);
}
.web-assist [role=alert] { color: #a04422; }
</style>
