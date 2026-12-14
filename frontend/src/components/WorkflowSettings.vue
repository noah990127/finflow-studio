<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { X } from 'lucide-vue-next'
import { api, type FixedWorkState, type WorkspaceResource } from '../api/client'

type Definition = NonNullable<FixedWorkState['definition']>
type Step = Definition['implementation']['steps'][number]
const props = defineProps<{
  project:string; session:string; definition:Definition; resources:WorkspaceResource[]
  selected:Record<string,string>; locked:boolean; resume:boolean
}>()
const emit = defineEmits<{close:[]; saved:[]; inputs:[Record<string,string>]}>()
const dialog=ref<HTMLDialogElement>()
const revisions=ref<Awaited<ReturnType<typeof api.workflowVersions>>>([])
const revision=ref(props.definition)
const busy=ref(false), error=ref('')
const inputs=ref({...props.selected})
const selectedStep=ref(props.definition.implementation.steps[0]?.id || '')
const step=computed(()=>revision.value.implementation.steps.find(s=>s.id===selectedStep.value))
const current=computed(()=>revision.value.id===props.definition.id)
const draft=ref(''), confirm=ref(false)
const files=computed(()=>props.resources.filter(r=>['DATA_FILE','OFFICE_FILE','KNOWLEDGE_FILE','DELIVERABLE'].includes(r.resourceType)))
function label(file:WorkspaceResource) {
  const repeated=files.value.some(f=>f.name===file.name && f.id!==file.id)
  return repeated ? file.name+' · '+new Date(file.updatedAt).toLocaleString() : file.name
}
function tool(s:Step) {
  if(s.kind==='TOOL') try { return JSON.parse(s.code) } catch { return null }
}
const sources=computed(()=>{
  const allowed=new Map<string,string>(), protectedIds=new Set<string>()
  for(const s of props.definition.implementation.steps){
    const call=tool(s)
    for(const i of s.inputs) if(i.resourceId){
      if(i.previousOutput || (call?.tool==='table.update' && i.alias===call.arguments.input)) protectedIds.add(i.resourceId)
      else allowed.set(i.resourceId,files.value.find(r=>r.id===i.resourceId)?.name || i.alias)
    }
  }
  return [...allowed].filter(([id])=>!protectedIds.has(id))
})
const changes=computed(()=>{
  const prior=new Map(revision.value.implementation.steps.map(s=>[s.id,s]))
  const lines:string[]=[]
  for(const s of props.definition.implementation.steps){
    const old=prior.get(s.id)
    if(!old) lines.push('新增 '+s.title)
    else if(JSON.stringify(old)!==JSON.stringify(s)){
      const fields=[]
      if(old.code!==s.code)fields.push(s.kind==='PROMPT'?'处理要求':tool(s)?.tool==='browser.guided'?'网页示范':'处理逻辑')
      if(JSON.stringify(old.inputs)!==JSON.stringify(s.inputs))fields.push('输入资料')
      if(old.outputName!==s.outputName)fields.push('输出文件')
      lines.push('修改 '+s.title+'（'+(fields.join('、')||'步骤信息')+'）')
    }
    prior.delete(s.id)
  }
  for(const s of prior.values()) lines.push('移除 '+s.title)
  return lines.join('、') || '技术步骤相同'
})
function pick(s:Step){
  selectedStep.value=s.id
  draft.value=s.kind==='PROMPT' ? s.code : ''
  confirm.value=false
}
async function loadVersion(id:string){
  if(busy.value)return
  busy.value=true;error.value=''
  try{
    revision.value=id===props.definition.id ? props.definition : await api.fixedWorkDefinition(props.project,props.session,id)
    pick(revision.value.implementation.steps[0]!)
  } catch(e){error.value=(e as Error).message}
  finally{busy.value=false}
}
async function save(){
  if(props.locked || busy.value || !step.value)return
  if(!confirm.value){confirm.value=true;return}
  busy.value=true;error.value=''
  try{
    const impl:Definition['implementation']=JSON.parse(JSON.stringify(revision.value.implementation))
    if(current.value){
      const target=impl.steps.find(s=>s.id===selectedStep.value)!
      const call=tool(target)
      if(call?.tool==='browser.guided'){
        call.arguments.slot=crypto.randomUUID()
        target.code=JSON.stringify(call)
      } else if(target.kind==='PROMPT') target.code=draft.value
      else return
    }
    await api.reviseWorkflow(props.project,props.session,props.definition.version,impl)
    emit('saved')
  }catch(e){error.value=(e as Error).message}
  finally{busy.value=false;confirm.value=false}
}
onMounted(async()=>{
  dialog.value?.showModal()
  pick(props.definition.implementation.steps[0]!)
  try{revisions.value=await api.workflowVersions(props.project,props.session)}
  catch(e){error.value=(e as Error).message}
})
</script>

<template>
  <dialog ref="dialog" class="ux-surface workflow-settings" aria-labelledby="workflow-settings-title" @cancel.prevent="!busy && emit('close')">
    <header>
      <h2 id="workflow-settings-title" class="ux-section-title">工序与版本</h2>
      <button aria-label="关闭" title="关闭" :disabled="busy" @click="emit('close')"><X :size="17"/></button>
    </header>
    <section v-if="sources.length && !locked && !resume">
      <h3>本轮输入</h3>
      <label v-for="[id,name] in sources" :key="id">{{ name }}
        <select v-model="inputs[id]">
          <option :value="undefined">使用默认资料</option>
          <option v-for="file in files.filter(f=>f.id!==id)" :key="file.id" :value="file.id">{{ label(file) }}</option>
        </select>
      </label>
      <button class="primary" :disabled="busy" @click="emit('inputs',Object.fromEntries(Object.entries(inputs).filter(([,id])=>id)))">应用到本轮</button>
      <p class="ux-caption">返回后点击执行。下次仍使用默认资料。</p>
    </section>
    <section>
      <label>工作流版本
        <select :disabled="busy" :value="revision.id" @change="loadVersion(($event.target as HTMLSelectElement).value)">
          <option v-for="v in revisions" :key="v.id" :value="v.id">第 {{ v.version }} 版{{ v.id===definition.id?'（当前）':'' }} · {{ new Date(v.createdAt).toLocaleString() }} · {{ v.verified?'已验证':'待验证' }}</option>
        </select>
      </label>
      <p v-if="!current">从此版本到当前版本的变化为 {{ changes }}。</p>
      <label>执行步骤
        <select :value="selectedStep" :disabled="busy" @change="pick(revision.implementation.steps[($event.target as HTMLSelectElement).selectedIndex]!)">
          <option v-for="(s,i) in revision.implementation.steps" :key="s.id" :value="s.id">{{ i+1 }}. {{ s.title }} · {{ s.outputName }}</option>
        </select>
      </label>
      <template v-if="step">
        <p v-if="locked">正在执行，仅可查看。</p>
        <label v-if="step.kind==='PROMPT'">处理要求
          <textarea v-model="draft" rows="6" :readonly="locked || !current" @input="confirm=false"/>
        </label>
        <p v-else-if="tool(step)?.tool==='browser.guided'">重新示范会生成新版本。下次执行到这一步时，请在网页上重新操作一次。</p>
        <details v-if="!current && step.kind==='PROMPT'"><summary>对照当前版本的处理要求</summary>
          <pre>{{ definition.implementation.steps.find(s=>s.id===step?.id)?.code || '此步骤已移除' }}</pre>
        </details>
        <details><summary>查看技术定义</summary><pre>{{ step.code }}</pre></details>
        <template v-if="!locked && (!current || step.kind==='PROMPT' || tool(step)?.tool==='browser.guided')">
          <p v-if="confirm" role="status">将保存为第 {{ definition.version+1 }} 版。历史记录保留，使用当前模型配置，分享和定时任务需重新检查。保存后不会自动执行。</p>
          <button class="primary" :disabled="busy || (current && step.kind==='PROMPT' && (!draft.trim() || draft===step.code))" @click="save">
            {{ confirm?'确认保存新版本':!current?'恢复此版本':step.kind==='PROMPT'?'保存修改':'重新示范这一步' }}
          </button>
        </template>
      </template>
      <p v-if="error" role="alert">{{ error }}</p>
    </section>
  </dialog>
</template>

<style scoped>
.workflow-settings {width:min(560px,94vw);max-height:88dvh;overflow:auto;box-sizing:border-box;margin:auto;padding:0 22px;border:0;border-radius:12px;color:var(--text-body);box-shadow:0 18px 65px #132a4929}
.workflow-settings::backdrop {background:#10294442}
header {display:flex;align-items:center;justify-content:space-between;position:sticky;top:0;background:white;padding:14px 0}
h2,h3,p {margin:0;overflow-wrap:anywhere}
h3 {font-size:var(--font-body)}
section {display:grid;grid-template-columns:minmax(0,1fr);gap:12px;padding:18px 0;border-top:1px solid #dce5ef}
label {display:grid;gap:6px;min-width:0;overflow-wrap:anywhere}
select,textarea {width:100%;min-width:0;padding:7px;border:1px solid #cad6e4;border-radius:6px;background:white;color:var(--text-strong);box-sizing:border-box}
button,summary {cursor:pointer}
button {border:0;border-radius:6px;display:flex;align-items:center;padding:8px;background:var(--surface-subtle)}
.primary {justify-self:start;padding-inline:14px;background:#2466bd;color:white}
button:disabled {opacity:.55;cursor:default}
pre {white-space:pre-wrap;overflow-wrap:anywhere;max-height:25dvh;overflow:auto;background:var(--surface-subtle);padding:12px}
[role=alert] {color:#b42318}
</style>
