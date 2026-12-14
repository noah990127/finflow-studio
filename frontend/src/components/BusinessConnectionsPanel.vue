<script setup lang="ts">
import { ref, watch } from 'vue'
import { businessRequest } from '../api/business'
type Connection={key:string;title:string;baseUrl:string;writeFields:string[];enabled:boolean}
type Operation={id:string;key:string;recordId:string;status:string;result:unknown;error:string;updatedAt:string}
const props=defineProps<{projectId:string}>()
const connections=ref<Connection[]>([]),operations=ref<Operation[]>([]),selected=ref(''),open=ref(false),busy=ref(false),error=ref('')
const title=ref(''),baseUrl=ref(''),token=ref(''),fields=ref(''),connectionKey=ref(crypto.randomUUID()),rotating=ref('')
const labels:Record<string,string>={PREPARED:'准备中',SUBMITTING:'提交中',VERIFIED:'已核验',CONFLICT:'目标有冲突',REJECTED:'操作被拒绝',UNKNOWN:'结果待核验'}
const req=<T,>(path:string,method='GET',body?:unknown)=>businessRequest<T>(props.projectId,'/connections'+path,method,body)
let generation=0
async function act(fn:()=>Promise<void>){busy.value=true;error.value='';try{await fn()}catch(e){error.value=e instanceof Error?e.message:'操作未完成'}finally{busy.value=false}}
async function load(){const g=++generation;const list=await req<Connection[]>('');if(g===generation)connections.value=list}
watch(()=>props.projectId,()=>{token.value='';selected.value='';operations.value=[];void act(load)},{immediate:true})
async function select(key:string){await act(async()=>{const g=++generation;const list=await req<Operation[]>(`/${key}/operations`);if(g===generation){selected.value=key;operations.value=list}})}
async function create(){await act(async()=>{await req('','POST',{key:connectionKey.value,title:title.value,baseUrl:baseUrl.value,token:baseUrl.value.startsWith('task-cli://')?'':token.value,writeFields:fields.value.split(',').map(x=>x.trim()).filter(Boolean)});token.value='';open.value=false;connectionKey.value=crypto.randomUUID();await load()})}
</script>
<template><section class="connections"><header><p>绑定业务接口，并查看实际写入和核验结果。</p><button @click="open=!open">添加连接</button></header><p v-if="error" role="alert" class="error">{{error}}</p>
 <form v-if="open" @submit.prevent="create"><p class="hint">请填写管理员提供的业务接口地址或任务连接地址（如 task-cli://wetask）。任务连接的授权由服务器管理。</p><label>名称<input v-model="title" required maxlength="200"/></label><label>业务接口根地址<input v-model="baseUrl" type="url" required placeholder="https://内部接口/指定项目"/></label><label v-if="!baseUrl.startsWith('task-cli://')">访问令牌<input v-model="token" type="password" autocomplete="new-password"/></label><label>允许修改的字段<input v-model="fields" placeholder="留空表示只读；多个字段用英文逗号分隔"/></label><button :disabled="busy">保存连接和操作范围</button></form>
 <p v-if="!connections.length" class="hint">尚未绑定外部系统。连接配置限定目标地址和可写字段，Agent 只能在此范围内组织调用。</p>
 <article v-for="c in connections" :key="c.key"><header><h3>{{c.title}}</h3><span>{{c.enabled?'已启用':'已停用'}}</span><button @click="select(c.key)">操作记录</button><button :disabled="busy" @click="act(async()=>{await req(`/${c.key}/enabled`,'PUT',{enabled:!c.enabled});await load()})">{{c.enabled?'停用':'启用'}}</button><button v-if="!c.baseUrl.startsWith('task-cli://')" @click="rotating=rotating===c.key?'':c.key;token=''">更新授权</button></header><p class="hint">{{c.baseUrl}} · {{c.writeFields.length?'可修改：'+c.writeFields.join('、'):'只读'}}</p>
 <form v-if="rotating===c.key" @submit.prevent="act(async()=>{await req(`/${c.key}/credential`,'PUT',{token});token='';rotating=''})"><label>新访问令牌<input v-model="token" type="password" autocomplete="new-password" required/></label><button :disabled="busy">更新凭据</button></form>
 <template v-if="selected===c.key"><p v-if="!operations.length" class="hint">尚无写入记录</p><div v-for="o in operations" :key="o.id" class="operation"><header><strong>{{o.recordId}}</strong><span>{{labels[o.status]||o.status}}</span><button v-if="['UNKNOWN','PREPARED','SUBMITTING'].includes(o.status)" :disabled="busy" @click="act(async()=>{await req(`/${c.key}/operations/${o.id}/verify`,'POST');operations=await req(`/${c.key}/operations`)})">仅核验结果</button></header><p v-if="o.error" class="error">{{o.error}}</p><details><summary>核验详情 · {{new Date(o.updatedAt).toLocaleString()}}</summary><pre>{{JSON.stringify(o.result,null,2)}}</pre></details></div></template>
 </article></section></template>
<style scoped>header{display:flex;align-items:center;flex-wrap:wrap;gap:10px}header p,h3{flex:1}h3{font-size:15px}button,input{font:inherit;color:inherit;border:1px solid #dce4ee;border-radius:6px;padding:7px 10px;background:white}button{cursor:pointer}button:disabled{opacity:.5}label{display:block;margin:12px 0;font-size:13px}input{display:block;box-sizing:border-box;width:100%;margin-top:6px}form{max-width:650px;padding:16px;background:#f7f9fc;border-radius:8px}.hint{color:#75859a;font-size:13px;line-height:1.7;overflow-wrap:anywhere}article{border-bottom:1px solid #e4eaf1;padding:12px 0}.operation{padding:12px;background:#f8fafc;margin:8px 0}.error{color:#a52e3c;font-size:13px}details{font-size:12px;margin-top:10px}pre{white-space:pre-wrap;overflow-wrap:anywhere}</style>
