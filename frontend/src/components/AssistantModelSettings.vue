<script setup lang="ts">
import { computed, nextTick, ref, watch } from 'vue'
import { LoaderCircle, Settings2, X } from 'lucide-vue-next'
import { api, type AgentModelSettings } from '../api/client'
const props=defineProps<{sessionId:string;disabled:boolean;members?:boolean}>()
const emit=defineEmits<{members:[];records:[]}>()
const saved=ref<AgentModelSettings>({mode:'DEFAULT',baseUrl:'',model:'',hasKey:false})
const dialog=ref<HTMLDialogElement|null>(null),mode=ref<'DEFAULT'|'CODEX'|'OPENCODE'>('DEFAULT'),busy=ref(false),loading=ref(false),ready=ref(false),error=ref('')
const label=computed(()=>!ready.value?'运行方式':saved.value.mode==='OPENCODE'?'OpenCode CLI':saved.value.mode==='CODEX'?'Codex CLI':'跟随工作台')
async function load(id:string){const value=await api.getAgentModel(id);if(id!==props.sessionId)return; saved.value=value;mode.value=value.mode==='OPENCODE'||value.mode==='CODEX'?value.mode:'DEFAULT';ready.value=true}
watch(()=>props.sessionId,async id=>{dialog.value?.close();ready.value=false;error.value='';if(!id)return;loading.value=true;try{await load(id)}catch{if(id===props.sessionId)error.value='运行方式暂时无法读取，请重试'}finally{if(id===props.sessionId)loading.value=false}},{immediate:true})
watch(()=>props.disabled,value=>{if(value&&!busy.value)dialog.value?.close()})
async function open(){if(!props.sessionId||props.disabled||loading.value)return;const id=props.sessionId;loading.value=true;error.value='';try{await load(id)}catch{ready.value=false;error.value='运行方式暂时无法读取，请重试'}finally{if(id===props.sessionId)loading.value=false}if(id!==props.sessionId||props.disabled)return;await nextTick();dialog.value?.showModal()}
async function save(){if(props.disabled||busy.value||!ready.value)return;const id=props.sessionId;busy.value=true;error.value='';try{const value=await api.saveAgentModel(id,{mode:mode.value});if(id!==props.sessionId)return;saved.value=value;dialog.value?.close()}catch(e){if(id===props.sessionId)error.value=e instanceof Error?e.message:'设置未保存'}finally{busy.value=false}}
</script>
<template>
 <button class="agent-model-trigger" type="button" :disabled="disabled||loading||!sessionId" title="选择 Agent 运行方式" @click="open"><Settings2 :size="13"/><span>{{loading?'读取设置':label}}</span></button>
 <dialog ref="dialog" class="agent-model-dialog" aria-labelledby="agent-model-title" @cancel.prevent="!busy&&dialog?.close()">
  <form @submit.prevent="save"><header><h2 id="agent-model-title">Agent 运行方式</h2><button class="icon-button" type="button" title="关闭运行设置" :disabled="busy" @click="dialog?.close()"><X :size="18"/></button></header>
   <div class="agent-model-scope">当前工作对话 · 下次提交生效</div>
   <fieldset :disabled="busy||!ready"><div class="agent-model-modes"><label><input v-model="mode" type="radio" value="DEFAULT" name="agent-runtime"/>跟随工作台</label><label><input v-model="mode" type="radio" value="CODEX" name="agent-runtime"/>Codex CLI</label><label><input v-model="mode" type="radio" value="OPENCODE" name="agent-runtime"/>OpenCode CLI</label></div></fieldset>
   <p class="agent-model-notice">个人与团队默认共用工作台 Agent。单独选择运行方式只影响当前个人对话。</p><p v-if="mode!=='DEFAULT'" class="agent-model-notice">{{mode==='CODEX'?'使用服务端已登录的 Codex 及其模型配置。':'使用服务端已配置的 OpenCode 及其模型；未配置时会提示，不会自动改用其他方式。'}}</p>
   <section v-if="members" class="member-settings ux-surface">
    <p>在输入框键入 @，可以请一位或多位 AI 成员协作。成员使用管理员配置的文本模型。</p>
    <button type="button" :disabled="busy" @click="dialog?.close();emit('members')">AI 成员</button>
    <button type="button" :disabled="busy" @click="dialog?.close();emit('records')">协作记录</button>
   </section>
   <p v-if="error" class="agent-model-error" role="alert">{{error}}</p><footer><span class="agent-model-spacer"></span><button class="primary-button" type="submit" :disabled="busy||!ready"><LoaderCircle v-if="busy" :size="14" class="assistant-spinner"/>{{busy?'保存中…':'保存'}}</button></footer>
  </form>
 </dialog>
</template>
<style scoped>
.member-settings { border-top: 1px solid #dde3e9; margin-top: 16px; color: #43566c; }
.member-settings p { margin: 12px 0 6px; }
.member-settings button { color: #215fc8; background: transparent; margin-right: 20px; font: inherit; border: 0; padding: 0; min-height: 36px; cursor: pointer; }
.agent-model-trigger { display: inline-flex; align-items: center; gap: 6px; max-width: 100%; padding: 5px 0; border: 0; background: transparent; color: #52616c; font: inherit; font-size: 12px; cursor: pointer; }
.agent-model-trigger span { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.agent-model-trigger:disabled { opacity: .55; cursor: default; }
.agent-model-dialog { width: min(440px, calc(100vw - 32px)); box-sizing: border-box; max-height: calc(100dvh - 40px); overflow: auto; border: 1px solid #d6dce0; border-radius: 8px; padding: 22px; color: #27333c; background: white; box-shadow: 0 16px 56px #0002; }
.agent-model-dialog::backdrop { background: #15212e66; }
header, footer { display: flex; align-items: center; gap: 10px; }
header { justify-content: space-between; }
h2 { margin: 0; font-size: 17px; }
.agent-model-scope { color: #73808a; font-size: 12px; margin: 5px 0 18px; }
fieldset { border: 0; padding: 0; margin: 0; min-width: 0; }
.agent-model-modes { display: flex; flex-wrap: wrap; gap: 22px; font-size: 13px; margin-bottom: 18px; }
.agent-model-modes label { display: flex; align-items: center; gap: 6px; }
.agent-model-field { display: grid; gap: 7px; font-size: 13px; margin-top: 15px; }
.agent-model-field input { min-width: 0; width: 100%; box-sizing: border-box; border: 1px solid #cdd5da; border-radius: 5px; padding: 9px 10px; font: inherit; background: #fff; color: #27333c; }
.agent-model-field input:focus { outline: 2px solid #88b9b0; outline-offset: 1px; }
.agent-model-notice { font-size: 12px; line-height: 1.6; color: #697780; }
.agent-model-error, .agent-model-success { font-size: 13px; line-height: 1.6; overflow-wrap: anywhere; }
.agent-model-error { color: #b42332; }
.agent-model-success { color: #16704b; display: flex; gap: 6px; align-items: center; }
footer { margin-top: 22px; }
.agent-model-spacer { flex: 1; }
</style>
