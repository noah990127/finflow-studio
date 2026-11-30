<script setup lang="ts">
import { ref, computed, onMounted, onBeforeUnmount, watch } from 'vue'
import { useDraft } from '../composables/useDraft'
import { pendingRequest, clearPendingRequest } from '../domain/localDraft'
import { Paperclip } from 'lucide-vue-next'
import AgentComposer from './AgentComposer.vue'
import { useAssistantStore } from '../stores/assistant'
import { workSharing, type WorkShareState } from '../api/workSharing'
import { api, type AgentWork } from '../api/client'
const props=defineProps<{work:AgentWork;projectId:string;shared?:WorkShareState; fixed?:boolean; inputGuide?:string}>()
const emit=defineEmits<{changed:[];attach:[]}>()
const assistant=useAssistantStore(), input=ref(''), busy=ref(false), error=ref(''), reply=ref('')
const composer=ref<InstanceType<typeof AgentComposer>>()
let requestId='', submitted=''
useDraft(() => `work:${props.projectId}:${props.work.sessionId}:${props.shared?.id || 'owner'}`, input)
const hint=computed(()=>props.work.stages.find(s=>s.status==='WAITING_INPUT'&&s.question)?.question || props.inputGuide || '')
const active=computed(()=>['QUEUED','RUNNING','WAITING_INPUT','CANCEL_REQUESTED'].includes(props.shared?.fixed.runs[0]?.status||'') || !props.shared && assistant.canInterrupt)
async function send(){
 const text=input.value.trim();if(!text||busy.value||active.value && !props.shared)return
 const session=props.work.sessionId;busy.value=true;error.value='';reply.value=''
 try{
  if(props.shared){if(submitted!==text||!requestId){requestId=pendingRequest(`conversation:${props.work.sessionId}`,text);submitted=text} const result=await workSharing.converse(props.shared.id,text,requestId);if(props.work.sessionId!==session)return;clearPendingRequest(`conversation:${session}`);requestId='';if(result.status==='FAILED')throw new Error(result.reply);reply.value=result.reply}
  else{await assistant.ensureSession(props.projectId);
   if(!assistant.sessions.some(s=>s.id===session))assistant.sessions=(await api.listAssistantSessions()).filter(s=>s.projectId===props.projectId);
   if(props.work.sessionId!==session)return;
   if(assistant.sessionId!==session)await assistant.switchSession(session);
   if(assistant.sessionId!==session)throw new Error('当前工作对话暂时无法打开，请刷新后重试');
   assistant.open=true;await assistant.send(props.projectId,text);if(assistant.error)throw new Error(assistant.error);reply.value='需求已提交，处理进度和回复见右侧对话。'}
  if(props.work.sessionId===session){if(input.value.trim()===text)input.value='';emit('changed')}
 }catch(e){if(props.work.sessionId===session)error.value=e instanceof Error?e.message:'提交失败，请重试'}finally{busy.value=false}
}
function focus(){composer.value?.focus()}
watch(()=>props.work.sessionId,()=>{reply.value='';error.value='';requestId=''})
onMounted(()=>{ window.addEventListener('finflow:focus-work-input',focus) })
onBeforeUnmount(()=>window.removeEventListener('finflow:focus-work-input',focus))
</script>
<template><section class="work-application-input" aria-label="本次需求"><details v-if="hint" class="input-help"><summary>填写说明</summary><p class="input-guide">{{hint}}</p></details><AgentComposer ref="composer" v-model="input" allow-while-running :disabled="busy||active && !shared||shared?.outdated" :mode-label="shared?.permission==='VIEW' ? '当前可以查看和提问' : undefined" placeholder="补充需求，或说明要调整的内容…" @send="send"><template #tools><button v-if="!shared" type="button" @click="emit('attach')"><Paperclip :size="14"/>添加资料</button></template></AgentComposer><p v-if="busy||active" class="input-note" role="status">正在处理本轮需求，完成后更新成果。</p><p v-if="reply" class="input-reply" role="status">{{reply}}</p><p v-if="error" role="alert">{{error}}</p></section></template>
<style scoped>
.work-application-input{margin:18px 0 22px;padding:0;background:transparent}
.input-help{margin:0 0 8px;font-size:12px;color:#718094}.input-help summary{cursor:pointer;width:fit-content}.input-guide{font-size:12px;line-height:1.7;margin:8px 0;white-space:pre-wrap}
.input-note{font-size:11px;color:#8391a3;margin:6px 0 0}.input-reply{font-size:13px;line-height:1.7;color:#355472;white-space:pre-wrap}.work-application-input [role=alert]{color:#b54b50;font-size:13px}
.work-application-input :deep(.agent-composer){padding:0;border:0;background:transparent}
.work-application-input :deep(textarea){background:#fafbfd;border:1px solid #e2e7ee;border-radius:10px;padding:12px 48px 12px 14px;min-height:60px;font-size:13px;line-height:1.6}
.work-application-input :deep(textarea:focus){outline:none;border-color:#7ca6d7;box-shadow:inset 0 0 0 1px #7ca6d7;background:#fff}
.work-application-input :deep(.assistant-composer-box){position:relative}
.work-application-input :deep(.send-button){position:absolute;top:auto;right:10px;bottom:10px;border:0;border-radius:7px;background:#296dcc;color:white;width:30px;height:30px}
.work-application-input :deep(.agent-composer-tools){margin-top:4px}
.work-application-input :deep(.agent-composer-tools button){font-size:11px;padding:3px 0;height:26px}
</style>
