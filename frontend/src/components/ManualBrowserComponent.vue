<script setup lang="ts">
import { computed, onBeforeUnmount, ref, shallowRef } from 'vue'
import { api, type GuidedPrompt } from '../api/client'

const props=defineProps<{taskId:string}>()
const emit=defineEmits<{finished:[]; resourcesChanged:[]}>()
type Field={kind:'text'|'file';name:string;label:string;workflowField?:string}
type State={pageAction?:string;pageDecision?:string;id:string;status:string;error?:string;preparationReady:boolean;browserRunning:boolean;
  program?:{hash:string;parameters:Field[]};python?:string;last?:{id:string;status:string;programHash:string;accepted?:boolean}}
const origin=import.meta.env.VITE_MANUAL_RECORDER_ORIGIN||'http://127.0.0.1:5186'
const frame=ref<HTMLIFrameElement>(), prompt=shallowRef<GuidedPrompt>(), state=shallowRef<State>()
const downloaded=ref<Record<string,{id:string;name:string}>>({})
const failedDownload=ref('')
const nonce=crypto.randomUUID()
const src=origin+'/guided?'+new URLSearchParams({parent:location.origin,nonce})
const busy=ref(false), error=ref(''), done=ref(false), feedback=ref(''), rejecting=ref(false)
const values=ref<Record<string,string>>({}), uploads=new Map<string,File>()
const defaults=ref<Record<string,string>>({}), copied=ref('')
const labels:Record<string,string>={recipient:'收件人',subject:'主题',body:'正文'}
const fields=computed(()=>state.value?.program?.parameters??[])
const fileFields=computed(()=>fields.value.filter(f=>f.kind==='file'))
const code=computed(()=>state.value?.status)
const site=computed(()=>prompt.value?new URL(prompt.value.url).hostname:'')
const demo=computed(()=>!prompt.value?.saved)
const reviewing=computed(()=>demo.value ? code.value==='DRAFT' : ['REVIEW','ACCEPTED','REJECTED'].includes(code.value||''))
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
    busy.value=true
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
    finally{busy.value=false}
    return
  }
  state.value=e.data.value
  if(failedDownload.value)return
  if(demo.value && state.value?.pageAction==='start' && state.value.preparationReady){await startDemo();return}
  if(demo.value && ['accept','reject'].includes(state.value?.pageAction||'')){act('stop');return}
  if(demo.value && state.value?.pageDecision==='reject'){await finish(false);return}
  if(demo.value && code.value==='DRAFT' && state.value?.pageDecision){
    await finish(state.value.pageDecision==='accept');return
  }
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
    if(!demo.value&&r.status==='REVIEW'){send('review',{accepted,feedback:feedback.value});return}
    if(accepted&&!demo.value&&(r.last?.id!==props.taskId||!r.last?.accepted||r.last.programHash!==prompt.value?.saved?.version.programHash))
      throw Error('本轮执行记录与已保存操作不一致，请核对。')
    if(accepted&&demo.value&&(!r.program||!r.python||r.status!=='DRAFT'))throw Error('操作还没有完整保存。')
    await api.guidedDecision(props.taskId,{accepted,feedback:feedback.value,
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
  <section class="web-assist" aria-label="网页办理" aria-live="polite">
    <iframe hidden ref="frame" :src="src" title="网页连接" />
    <div v-if="Object.keys(downloaded).length" class="files">已保存到项目资料
      <a v-for="f in downloaded" :key="f.id" :href="'/api/files/'+encodeURIComponent(f.id)+'/download?version=1'" :download="f.name">{{ f.name }}</a>
    </div>
    <button v-if="failedDownload" :disabled="busy" @click="failedDownload='';act('status')">重新保存文件</button>
    <p v-if="done">已收到确认，正在更新工作进度…</p>
    <template v-else-if="prompt && state">
      <strong>{{ prompt.title }}</strong>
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
            <label v-for="(value,key) in defaults" :key="key">{{ labels[key] }}<textarea readonly :value="value"/></label>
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
      <template v-else-if="reviewing">
        <p>{{ demo?'这次操作已经记录。请确认网页上的实际办理结果。':'请查看网页上的实际结果，确认是否符合要求。' }}</p>
        <template v-if="rejecting || code==='REJECTED'">
          <textarea v-model="feedback" placeholder="哪里需要调整？（选填）" />
          <button :disabled="busy" @click="finish(false)">不通过，停止本次办理</button>
        </template>
        <template v-else>
          <button :disabled="busy || !!failedDownload" @click="finish(true)">结果正确，继续</button>
          <button class="secondary" :disabled="busy" @click="rejecting=true">结果不对</button>
        </template>
      </template>
      <template v-else-if="!demo && code==='CONFIGURED' && state.last?.id!==taskId">
        <p>请核对本轮内容。操作会在你确认登录后执行一次。</p>
        <template v-for="f in fields" :key="f.name">
          <label v-if="f.kind==='text'">{{ f.label }}<textarea v-if="/正文|说明|备注/.test(f.label)" v-model="values[f.name]"/><input v-else v-model="values[f.name]"/></label>
          <label v-else-if="!prompt.files.length">{{ f.label }}<input type="file" @change="choose(f.name,$event)"/></label>
          <p v-else>{{ f.label }} · {{ prompt.files[fileFields.indexOf(f)]?.name }}</p>
        </template>
        <button :disabled="busy" @click="replay">打开网页继续</button>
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
    <p v-if="error" role="alert">{{ error }}</p>
  </section>
</template>

<style scoped>
.web-assist{padding:16px 20px;margin:12px 0;background:#f4f8ff;border:1px solid #dce8f9;border-radius:10px;line-height:1.6;overflow-wrap:anywhere}
.web-assist summary{cursor:pointer;color:#416186;font-size:13px;margin-top:4px}.web-assist p,.files{margin:6px 0 10px;font-size:14px;color:#475f7b}.files a{margin-left:12px;color:#205eb9}
.web-assist button{border:0;border-radius:7px;padding:9px 16px;background:#2468ce;color:white;cursor:pointer;margin:4px 10px 0 0}
.web-assist button:disabled{opacity:.55;cursor:wait}.web-assist .secondary{background:white;color:#28558b;border:1px solid #c5d5e9}
.web-assist label{display:block;margin:8px 0;font-size:14px}.web-assist input,.web-assist textarea{display:block;width:100%;padding:8px;border:1px solid #c5d5e9;border-radius:6px;font:inherit;background:white;box-sizing:border-box}
.web-assist [role=alert]{color:#a04422}
</style>
