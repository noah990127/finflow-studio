<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { fileHistoryKey } from '../domain/resourceCatalog'
import { RefreshCw } from 'lucide-vue-next'
import { businessRequest, type BusinessObject, type SourceCollection, type SourceRevision, type Automation } from '../api/business'
import type { AgentWork, WorkspaceResource } from '../api/client'
import BusinessConnectionsPanel from './BusinessConnectionsPanel.vue'
import PresentationView from './presentations/PresentationView.vue'
const props=defineProps<{projectId:string;works:AgentWork[];initialSection?:'objects'|'sources'|'automation'|'connections';initialObjectKey?:string;initialCollectionKey?:string;embedded?:boolean;legacyConnections?:WorkspaceResource[]}>()
const emit=defineEmits<{openResource:[resource:WorkspaceResource]}>()
const section=ref<'objects'|'sources'|'automation'|'connections'>(props.initialSection||'objects'), busy=ref(false), error=ref('')
const objects=ref<BusinessObject[]>([]),collections=ref<SourceCollection[]>([]),automations=ref<Automation[]>([])
const objectKey=ref(''),selected=ref<BusinessObject>(),version=ref(0),viewId=ref('')
const collectionKey=ref(''),revisions=ref<SourceRevision[]>([]),revision=ref<SourceRevision>()
const sourceForm=ref(false),title=ref(''),content=ref(''),sourceUrl=ref(''),date=ref(''),itemKey=ref('')
const sourceRevisionKey=ref(crypto.randomUUID())
const scheduleForm=ref(false),sessionId=ref(''),interval=ref(60)
let generation=0
const request=<T,>(path:string,method='GET',body?:unknown)=>businessRequest<T>(props.projectId,path,method,body)
async function action(fn:()=>Promise<void>){busy.value=true;error.value='';try{await fn()}catch(e){error.value=e instanceof Error?e.message:'操作未完成'}finally{busy.value=false}}
async function refresh(){const token=++generation;const [o,c,a]=await Promise.all([request<BusinessObject[]>('/objects'),request<SourceCollection[]>('/collections'),request<Automation[]>('/automations')]);if(token!==generation)return;objects.value=o;collections.value=c;automations.value=a;if(!selected.value&&o.length===1){selected.value=o[0];objectKey.value=o[0]!.key;version.value=o[0]!.version;viewId.value=o[0]!.schema.views[0]?.id||''}}
watch(()=>props.projectId,()=>{generation++;selected.value=undefined;revision.value=undefined;revisions.value=[];objectKey.value='';collectionKey.value='';sourceForm.value=false;scheduleForm.value=false;void action(async()=>{await refresh();if(props.initialObjectKey)await openObject(props.initialObjectKey);if(props.initialCollectionKey)await openCollection(props.initialCollectionKey)})},{immediate:true})
async function openObject(key:string,v?:number){await action(async()=>{const token=++generation;const o=await request<BusinessObject>(`/objects/${encodeURIComponent(key)}${v===undefined?'':`?version=${v}`}`);if(token!==generation)return;selected.value=o;objectKey.value=key;version.value=o.version;if(!o.schema.views.some(x=>x.id===viewId.value))viewId.value=o.schema.views[0]?.id||''})}
const currentMax=computed(()=>objects.value.find(o=>o.key===objectKey.value)?.version??0)
const viewUrl=computed(()=>selected.value&&viewId.value?`/api/projects/${encodeURIComponent(props.projectId)}/business/objects/${encodeURIComponent(objectKey.value)}/views/${encodeURIComponent(viewId.value)}?version=${version.value}`:'')
const fileHistory = computed(() => selected.value && collections.value.find(c => c.key === fileHistoryKey(selected.value!)))
const fromLedger = computed(() => !!selected.value && props.initialSection === 'objects')
async function openCollection(key:string){await action(async()=>{const token=++generation;const rows=await request<SourceRevision[]>(`/collections/${encodeURIComponent(key)}/revisions`);if(token!==generation)return;section.value='sources';sourceForm.value=false;collectionKey.value=key;revisions.value=rows;revision.value=rows[0]})}
function newSource(old?:SourceRevision){sourceForm.value=true;sourceRevisionKey.value=crypto.randomUUID();itemKey.value=old?.itemKey||crypto.randomUUID();title.value=old?.title||'';content.value=old?.content||'';sourceUrl.value=old?.sourceUrl||'';date.value=new Date(old?.happenedAt||Date.now()).toLocaleDateString('sv-SE');}
async function saveSource(){await action(async()=>{await request(`/collections/${encodeURIComponent(collectionKey.value)}/revisions`,'POST',{itemKey:itemKey.value,revision:sourceRevisionKey.value,title:title.value,content:content.value,sourceUrl:sourceUrl.value,happenedAt:new Date(date.value+'T12:00:00').toISOString()});sourceForm.value=false;await refresh();revisions.value=await request(`/collections/${encodeURIComponent(collectionKey.value)}/revisions`);revision.value=revisions.value[0]})}
async function saveSchedule(){await action(async()=>{const work=props.works.find(w=>w.sessionId===sessionId.value);if(!work)throw new Error('请选择工序');const r=await fetch(`/api/projects/${props.projectId}/works/${sessionId.value}/implementation`,{credentials:'same-origin'});if(!r.ok)throw new Error('无法读取工序定义');const state=await r.json();if(!state.definition)throw new Error('请先发布固定工序');await request('/automations','POST',{sessionId:sessionId.value,definitionId:state.definition.id,title:work.title||work.goal,intervalMinutes:Number(interval.value),enabled:true});scheduleForm.value=false;await refresh()})}
async function evidence(id:string){await action(async()=>{const token=++generation;const item=await request<SourceRevision>(`/revisions/${id}`);if(token!==generation)return;revision.value=item;collectionKey.value='';revisions.value=[];section.value='sources';sourceForm.value=false})}
</script>
<template>
 <section class="business-workspace ux-surface">
  <header v-if="!embedded"><h1>{{section==='connections'?'连接管理':'业务资料'}}</h1><button type="button" title="刷新" aria-label="刷新业务资料" :disabled="busy" @click="action(refresh)"><RefreshCw :size="16"/></button></header>
  <nav v-if="!embedded" aria-label="业务资料分类"><button v-for="s in ([['objects','业务对象'],['sources','资料历史'],['automation','自动执行'],['connections','外部连接']] as const)" :key="s[0]" :aria-current="section===s[0]?'page':undefined" @click="section=s[0]">{{s[1]}}</button></nav>
  <p v-if="error" role="alert" class="error">{{error}}</p><p v-if="busy" role="status" class="muted">正在处理…</p>
  <template v-if="section==='objects'">
   <p v-if="!objects.length" class="empty">暂无业务对象。让 Agent 创建需要持续维护的台账，记录、历史和图表将集中展示在这里。</p>
   <div class="layout" :class="{single:objects.length===1||embedded}" v-else><aside v-if="objects.length>1&&!embedded"><button v-for="o in objects" :key="o.id" @click="openObject(o.key)" :class="{active:objectKey===o.key}"><strong>{{o.title}}</strong><small>{{o.rows.length}} 条记录 · 第 {{o.version}} 版</small></button></aside>
    <article v-if="selected"><header><h2 v-if="!embedded">{{selected.title}}</h2><select aria-label="对象版本" :value="version" @change="openObject(objectKey,Number(($event.target as HTMLSelectElement).value))"><option v-for="v in Array.from({length:currentMax+1},(_,i)=>currentMax-i)" :key="v" :value="v">第 {{v}} 版{{v===currentMax?' · 当前':''}}</option></select><select v-if="selected.schema.views.length" v-model="viewId" aria-label="业务对象视图"><option v-for="v in selected.schema.views" :key="v.id" :value="v.id">{{v.title}}</option></select></header>
     <p class="muted">{{selected.actor ? `由 ${selected.actor} 更新 · ` : ''}}{{new Date(selected.updatedAt).toLocaleString()}}</p>
     <PresentationView v-if="viewUrl" :url="viewUrl" name="business.view.json"/>
     <div v-else class="table-scroll"><table><thead><tr><th v-for="f in selected.schema.fields" :key="f.key">{{f.label}}</th></tr></thead><tbody><tr v-for="row in selected.rows" :key="String(row.id)"><td v-for="f in selected.schema.fields" :key="f.key">{{row[f.key]??'—'}}</td></tr></tbody></table></div>
     <button v-if="fileHistory" type="button" :disabled="busy" @click="openCollection(fileHistory.key)">查看原始资料（{{fileHistory.count}}）</button>
     <details v-if="selected.evidence.length"><summary>本次变更依据 · {{selected.evidence.length}}</summary><button v-for="(id,i) in selected.evidence" :key="id" @click="evidence(id)">查看资料 {{i+1}}</button></details>
    </article><p v-else class="empty">选择一个业务对象查看当前状态及历史。</p>
   </div>
  </template>
  <template v-else-if="section==='sources'">
   <header>
    <button v-if="fromLedger" type="button" @click="section='objects'">返回台账</button>
    <select v-else-if="!embedded" :value="collectionKey" aria-label="资料历史" @change="openCollection(($event.target as HTMLSelectElement).value)">
     <option value="" disabled>选择资料</option>
     <option v-for="c in collections" :key="c.key" :value="c.key">{{c.title}} · {{c.count}} 份</option>
    </select>
    <button v-if="collectionKey && !fromLedger" @click="newSource()">追加资料</button>
   </header>
   <form v-if="sourceForm" @submit.prevent="saveSource"><h2>保存资料新版本</h2><label>标题<input v-model="title" required maxlength="200"/></label><label>发生日期<input v-model="date" required type="date"/></label><label>原文网址<input v-model="sourceUrl" type="url" placeholder="可选"/></label><label>内容<textarea v-model="content" required rows="10" maxlength="200000"/></label><footer><button :disabled="busy">保存并保留历史</button><button type="button" @click="sourceForm=false">取消</button></footer></form>
   <div v-else class="layout" :class="{single: !revisions.length}"><aside v-if="revisions.length"><button v-for="r in revisions" :key="r.id" @click="revision=r" :class="{active:revision?.id===r.id}"><strong>{{r.title}}</strong><small>{{new Date(r.happenedAt).toLocaleDateString()}} · {{new Date(r.receivedAt).toLocaleString()}} 收录</small></button></aside><article v-if="revision"><header><h2>{{revision.title}}</h2><button v-if="!fromLedger && revisions.some(r=>r.id===revision?.id)" @click="newSource(revision)">修订此稿</button></header><a v-if="revision.sourceUrl" :href="revision.sourceUrl" target="_blank" rel="noopener noreferrer">查看原文</a><p class="source-content">{{revision.content}}</p></article><p v-else class="empty">暂无资料记录。</p></div>
  </template>
  <template v-else-if="section==='connections'"><section v-if="legacyConnections?.length"><h2>数据连接</h2><button v-for="r in legacyConnections" :key="r.id" @click="emit('openResource',r)">{{r.name}}</button></section><BusinessConnectionsPanel :project-id="projectId"/></template>
  <template v-else>
   <header><p class="muted">按已发布版本定期执行。新增版本需要重新绑定；失败后暂停，不自动重复提交。</p><button @click="scheduleForm=!scheduleForm">设置自动执行</button></header>
   <form v-if="scheduleForm" @submit.prevent="saveSchedule"><label>已发布工序<select v-model="sessionId" required><option value="" disabled>选择工序</option><option v-for="w in works" :key="w.sessionId" :value="w.sessionId">{{w.title||w.goal}}</option></select></label><label>间隔（分钟）<input v-model="interval" type="number" min="1" max="10080" required/></label><p class="muted">开启后即进入执行队列。工序中已授权的写入步骤也会执行；等待确认的操作仍需处理。</p><button :disabled="busy">开启自动执行</button></form>
   <article v-for="a in automations" :key="a.id" class="schedule"><header><h2>{{a.title}}</h2><span>{{a.enabled?'已开启':'已暂停'}}</span><button v-if="a.enabled" :disabled="busy" @click="action(async()=>{await request(`/automations/${a.id}/pause`,'POST');await refresh()})">暂停</button></header><p>每 {{a.intervalMinutes}} 分钟检查<span v-if="a.enabled"> · 下次 {{new Date(a.nextAt).toLocaleString()}}</span></p><p v-if="a.error" class="error">{{a.error}}</p></article>
   <p v-if="!automations.length" class="empty">尚未配置自动执行。网站获取和更新需要先在工序中绑定经过验证的操作组件。</p>
  </template>
 </section>
</template>
<style scoped>
.business-workspace{padding:28px;max-width:1400px;margin:auto;color:#30445f}header{display:flex;align-items:center;gap:12px;flex-wrap:wrap}h1{font-size:20px;flex:1}h2{font-size:16px;flex:1;overflow-wrap:anywhere}button,select,input,textarea{font:inherit;color:inherit}button{border:1px solid #dde5ef;border-radius:6px;background:white;padding:7px 10px;cursor:pointer;display:inline-flex;align-items:center;gap:4px}button:disabled{opacity:.5;cursor:wait}nav{display:flex;gap:16px;border-bottom:1px solid #e4eaf1;margin-bottom:22px}nav button{border:0;border-radius:0;padding:12px 0}nav button[aria-current]{color:#286dce;border-bottom:2px solid #286dce}.muted,small{color:#75859a;font-size:12px}.error{color:#a52e3c;background:#fff4f4;padding:10px;border-radius:6px}.empty{padding:30px 0;color:#75859a;line-height:1.8}.layout{display:grid;grid-template-columns:220px minmax(0,1fr);gap:22px;margin-top:16px}.layout.single{grid-template-columns:minmax(0,1fr)}aside{border-right:1px solid #e6ebf1;padding-right:14px;max-height:700px;overflow:auto}aside button{display:block;border:0;width:100%;text-align:left;padding:12px;margin-bottom:6px}aside strong,aside small{display:block;overflow-wrap:anywhere}aside small{margin-top:6px}aside button.active{background:#edf4fe}article{min-width:0}input,select,textarea{border:1px solid #dce4ee;border-radius:6px;padding:8px;max-width:100%;box-sizing:border-box}textarea,input{width:100%}form{margin:18px 0;padding:18px;background:#f8fafc;border-radius:8px;max-width:720px}label{display:block;margin-bottom:12px;font-size:13px}label input,label select,label textarea{display:block;margin-top:6px}footer{display:flex;gap:10px}.source-content{white-space:pre-wrap;line-height:1.85;overflow-wrap:anywhere}.table-scroll{overflow:auto}td,th{text-align:left;padding:10px;border-bottom:1px solid #edf1f5;font-size:13px}.schedule{border-bottom:1px solid #edf1f5;padding:12px 0}details{margin:15px 0;font-size:13px}details button{margin:8px}@media(max-width:800px){.business-workspace{padding:16px}.layout{grid-template-columns:1fr}aside{max-height:200px;border-right:0;border-bottom:1px solid #e6ebf1}.layout article{min-width:0}}
</style>
