<script setup lang="ts">
import { computed, ref, watch, nextTick } from 'vue'
import { Search, Plus, ChevronDown, ChevronRight, FolderOpen, Table2, ChartNoAxesCombined, FileText, FileStack, Settings2, RefreshCw, ArrowUp, ArrowDown, X } from 'lucide-vue-next'
import { api, type WorkspaceResource, type AgentWork, type FixedWorkState } from '../api/client'
import { businessRequest, type BusinessObject, type SourceCollection } from '../api/business'
import { buildCatalog, catalogSubtitle, unfiled, readableName, ruleIdentity, type Catalog, type CatalogEntry, type Category, type CatalogOutput, type CatalogCategory } from '../domain/resourceCatalog'
const props=defineProps<{projectId:string;resources:WorkspaceResource[];works:AgentWork[];internal:Set<string>;activeKey?:string}>()
const emit=defineEmits<{open:[entry:CatalogEntry];updated:[entries:CatalogEntry[]];resource:[resource:WorkspaceResource];add:[];connections:[];manage:[]}>()
const outputs=ref<CatalogOutput[]>()
const search=ref(''),closed=ref<string[]>([]),states=ref<Record<string,FixedWorkState>>({}),catalog=ref<Catalog>({version:0,rules:[],categories:[unfiled]}),objects=ref<BusinessObject[]>([]),collections=ref<SourceCollection[]>([]),error=ref(''),loading=ref(false)
const editing=ref<CatalogEntry>(),draftTitle=ref(''),draftCategory=ref<Category>('UNFILED'),mergeKey=ref(''),saving=ref(false),advanced=ref(false)
const draftBase=ref<Catalog>()
const managing=ref(false),categoryDraft=ref<CatalogCategory[]>([])
const categories=computed(()=>catalog.value.categories)
const visibleCategories=computed(()=>categories.value.filter(c=>c.id!=='UNFILED'||categories.value.length===1||library.value.entries.some(e=>e.category==='UNFILED')))
function manageCategories(){error.value='';draftBase.value=catalog.value;categoryDraft.value=categories.value.filter(c=>c.id!=='UNFILED').map(c=>({...c}));managing.value=true}
function addCategory(){categoryDraft.value.push({id:'category_'+crypto.randomUUID(),title:''});void nextTick(()=>document.querySelector<HTMLInputElement>('.category-editor:last-child input')?.focus())}
function moveCategory(index:number,offset:number){const next=index+offset;if(next<0||next>=categoryDraft.value.length)return;const item=categoryDraft.value.splice(index,1)[0]!;categoryDraft.value.splice(next,0,item)}
const removedCount=computed(()=>library.value.entries.filter(e=>e.category!=='UNFILED'&&!categoryDraft.value.some(c=>c.id===e.category)).length)
async function saveCategories(){saving.value=true;error.value='';const project=props.projectId;try{
 const next=categoryDraft.value.map(c=>({...c,title:c.title.trim()}));next.push(unfiled);
 const ids=new Set(next.map(c=>c.id));const rules=draftBase.value!.rules.map(r=>ids.has(r.category)?r:{...r,category:'UNFILED'});
 const result=await businessRequest<Catalog>(project,'/catalog','PUT',{expectedVersion:draftBase.value!.version,categories:next,rules});
 if(project!==props.projectId)return;catalog.value=result;managing.value=false;
 }catch(e){if(project===props.projectId)error.value=e instanceof Error?e.message:'分类未保存'}finally{saving.value=false}}
let generation=0
async function refresh(){const token=++generation;loading.value=true;error.value='';try{
 const [c,o,s,ws]=await Promise.all([businessRequest<Catalog>(props.projectId,'/catalog'),businessRequest<BusinessObject[]>(props.projectId,'/objects'),businessRequest<SourceCollection[]>(props.projectId,'/collections'),businessRequest<CatalogOutput[]>(props.projectId,'/catalog/outputs')]);
 if(token!==generation)return;catalog.value=c;objects.value=o;collections.value=s;outputs.value=ws;
 }catch(e){if(token===generation)error.value=e instanceof Error?e.message:'资料分类暂时无法读取'}finally{if(token===generation)loading.value=false}}
watch(()=>props.projectId,()=>{states.value={};outputs.value=undefined;catalog.value={version:0,rules:[],categories:[unfiled]};objects.value=[];collections.value=[];editing.value=undefined;managing.value=false;closed.value=[];search.value='';void refresh()},{immediate:true})
watch(()=>props.works.map(w=>`${w.sessionId}:${w.status}`).join('|')+'||'+props.resources.map(r=>`${r.id}:${r.currentVersion}`).join('|'),()=>void refresh())
const library=computed(()=>buildCatalog(props.resources,props.works,states.value,catalog.value,props.internal,objects.value,collections.value,outputs.value))
watch(()=>library.value.entries,entries=>emit('updated',entries))
const filtered=computed(()=>library.value.entries.filter(e=>`${e.title} ${e.workTitle??''} ${e.members.map(m=>m.resource.name).join(' ')}`.toLowerCase().includes(search.value.trim().toLowerCase())))
function icon(entry:CatalogEntry){return entry.object?Table2:entry.collection?FileStack:entry.members.some(m=>m.resource.name.endsWith('.view.json'))?ChartNoAxesCombined:FileText}
function toggle(id:string){closed.value=closed.value.includes(id)?closed.value.filter(x=>x!==id):[...closed.value,id]}
function edit(entry:CatalogEntry){error.value='';draftBase.value=catalog.value;editing.value=entry;draftTitle.value=entry.title;draftCategory.value=entry.category;mergeKey.value='';void nextTick(()=>document.querySelector<HTMLInputElement>('.library-modal input')?.focus())}
async function save(){const entry=editing.value;if(!entry)return;saving.value=true;error.value='';const project=props.projectId;try{
 const target=library.value.entries.find(e=>e.key===mergeKey.value);
 const title=target?.title??draftTitle.value.trim(),category=target?.category??draftCategory.value,key=target?.key??entry.key;
 const anchors=new Map(entry.members.map(m=>[ruleIdentity(m.anchor),m]));
 const rules=draftBase.value!.rules.filter(r=>!anchors.has(ruleIdentity(r))).map(r=>r.groupKey===entry.key&&!target?{...r,title,category}:r);
 for(const m of anchors.values())rules.push({...m.anchor,groupKey:key,title,category,viewLabel:m.viewLabel,hidden:false});
 if(entry.object||entry.collection){const native=rules.find(r=>ruleIdentity(r)===entry.key);if(!native)rules.push({groupKey:key,title,category,viewLabel:title,hidden:false});}
 const result=await businessRequest<Catalog>(project,'/catalog','PUT',{expectedVersion:draftBase.value!.version,rules});if(project!==props.projectId)return;catalog.value=result;editing.value=undefined;
 const changed=library.value.entries.find(e=>e.key===key);if(changed&&props.activeKey===entry.key)emit('open',changed);
 }catch(e){if(project===props.projectId)error.value=e instanceof Error?e.message:'整理未保存'}finally{saving.value=false}}
const duplicates=computed(()=>{const counts=new Map<string,number>();for(const e of library.value.entries)counts.set(e.title,(counts.get(e.title)??0)+1);return counts})
defineExpose({refresh})
</script>
<template>
 <section class="project-library" aria-label="项目资料" :aria-busy="loading">
  <header><FolderOpen :size="16"/><strong>项目资料</strong><small>{{library.entries.length}}</small><button title="管理分类" aria-label="管理分类" :disabled="loading" @click="manageCategories"><Settings2 :size="14"/></button><button title="刷新资料" aria-label="刷新资料" :disabled="loading" @click="refresh"><RefreshCw :size="14"/></button><button title="添加资料" aria-label="添加资料" @click="emit('add')"><Plus :size="16"/></button></header>
  <label class="library-search"><Search :size="14"/><input v-model="search" placeholder="搜索项目资料" aria-label="搜索项目资料"/></label>
  <p v-if="error" class="library-error">{{error}}<button @click="refresh">重试</button></p>
  <p v-if="loading" class="category-empty">正在整理资料…</p>
  <div v-show="!loading" class="library-groups">
   <section v-for="category in visibleCategories" :key="category.id">
    <button class="category" :aria-expanded="!closed.includes(category.id)" @click="toggle(category.id)"><ChevronRight v-if="closed.includes(category.id)" :size="13"/><ChevronDown v-else :size="13"/><span>{{category.title}}</span><small>{{filtered.filter(e=>e.category===category.id).length}}</small></button>
    <div v-if="!closed.includes(category.id)">
     <article v-for="entry in filtered.filter(e=>e.category===category.id)" :key="entry.key" class="library-entry" :class="{active:activeKey===entry.key}">
      <button class="entry-open" @click="emit('open',entry)" :title="entry.title"><component :is="icon(entry)" :size="17"/><span><strong>{{entry.title}}</strong><small>{{catalogSubtitle(entry)}}</small><small v-if="entry.members[0]?.date && (duplicates.get(entry.title)??0)>1">{{entry.workTitle||'独立资料'}} · {{new Date(entry.members[0]?.date||'').toLocaleTimeString('zh-CN')}}</small></span></button>
      <button class="entry-edit" :aria-label="`整理${entry.title}`" title="整理名称与分类" @click="edit(entry)"><Settings2 :size="13"/></button>
     </article>
     <p v-if="!filtered.some(e=>e.category===category.id)" class="category-empty">{{search?'没有匹配资料':'暂无资料'}}</p>
    </div>
   </section>
  </div>
  <footer><button title="外部连接配置" @click="emit('connections')"><Settings2 :size="14"/>连接管理</button><button :aria-expanded="advanced" @click="advanced=!advanced">{{advanced?'收起':'技术文件'}}<small v-if="library.technical.length">{{library.technical.length}}</small></button></footer>
  <div v-if="advanced" class="technical-files"><p>执行记录和中间文件，保留供排查。</p><button @click="emit('manage')">批量管理原始文件</button><button v-for="r in library.technical" :key="r.id" @click="emit('resource',r)">{{r.name}}</button><button v-for="r in library.connections" :key="r.id" @click="emit('resource',r)">{{readableName(r.name)}} · 连接设置</button></div>
  <Teleport to="body"><div v-if="managing" class="library-modal-backdrop" @click.self="!saving&&(managing=false)"><form class="library-modal" role="dialog" aria-modal="true" aria-labelledby="library-category-title" @submit.prevent="saveCategories" @keydown.esc="!saving&&(managing=false)">
   <h2 id="library-category-title">管理分类</h2><p>按当前项目的需要命名和排列分类。</p>
   <div class="category-editors"><div v-for="(c,index) in categoryDraft" :key="c.id" class="category-editor"><input v-model="c.title" :aria-label="`第${index+1}个分类名称`" placeholder="分类名称" required maxlength="40"/><button type="button" :disabled="index===0" aria-label="上移分类" title="上移" @click="moveCategory(index,-1)"><ArrowUp :size="15"/></button><button type="button" :disabled="index===categoryDraft.length-1" aria-label="下移分类" title="下移" @click="moveCategory(index,1)"><ArrowDown :size="15"/></button><button type="button" :aria-label="`移除${c.title||'分类'}`" title="移除分类" @click="categoryDraft.splice(index,1)"><X :size="15"/></button></div></div>
   <button type="button" class="add-category" :disabled="categoryDraft.length>=49" @click="addCategory"><Plus :size="15"/>添加分类</button>
   <p>未归类的资料统一放在“未分类”。移除分类会保留其中的资料。</p><p v-if="removedCount">保存后，{{removedCount}} 项资料将移至“未分类”。</p><p v-if="error" class="library-error" role="alert">{{error}}</p>
   <footer><button type="button" :disabled="saving" @click="managing=false">取消</button><button class="save" :disabled="saving">{{saving?'保存中…':'保存分类'}}</button></footer>
  </form></div></Teleport>
  <Teleport to="body"><div v-if="editing" class="library-modal-backdrop" @click.self="!saving&&(editing=undefined)"><form class="library-modal" role="dialog" aria-modal="true" aria-labelledby="library-edit-title" @submit.prevent="save" @keydown.esc="!saving&&(editing=undefined)"><h2 id="library-edit-title">整理资料</h2><label>显示名称<input v-model="draftTitle" required maxlength="120" :disabled="!!mergeKey"/></label><label>分类<select aria-label="分类" v-model="draftCategory" :disabled="!!mergeKey"><option v-for="c in categories" :key="c.id" :value="c.id">{{c.title}}</option></select></label><label v-if="!editing.object&&!editing.collection">归入已有资料<select aria-label="归入已有资料" v-model="mergeKey"><option value="">单独保留</option><option v-for="e in library.entries.filter(e=>e.key!==editing?.key&&!e.collection&&!e.object)" :key="e.key" :value="e.key">{{e.title}} · {{e.workTitle||categories.find(c=>c.id===e.category)?.title}}</option></select></label><p>归组后可切换视图和查看各次记录，原文件与内容保留。</p><p v-if="error" class="library-error">{{error}}</p><footer><button type="button" :disabled="saving" @click="editing=undefined">取消</button><button class="save" :disabled="saving">{{saving?'保存中…':'保存整理'}}</button></footer></form></div></Teleport>
 </section>
</template>
<style scoped>
.project-library{min-height:0;display:flex;flex-direction:column;flex:1;border-top:1px solid #e4ebf3;padding:14px 8px 8px;color:#486079}header{display:flex;align-items:center;gap:8px;padding:0 6px 12px}header strong{font-size:13px}header small{flex:1;color:#8a99ac}button,input,select{font:inherit}button{cursor:pointer;color:inherit;border:0;background:transparent}header button{display:flex;padding:5px;border-radius:5px}button:hover{background:#edf3fa}button:focus-visible{outline:2px solid #2b72c9;outline-offset:-2px}.library-search{display:flex;align-items:center;gap:7px;border:1px solid #dbe4ef;border-radius:7px;padding:8px;margin:0 4px 10px;color:#8a99ac}.library-search input{border:0;outline:none;background:none;width:100%;min-width:0;font-size:12px}.library-groups{overflow:auto;min-height:120px;flex:1}.category{display:flex;align-items:center;gap:6px;width:100%;padding:10px 7px;font-size:12px;text-align:left;font-weight:600}.category span{flex:1}.category small{font-weight:400;color:#91a0b2}.library-entry{display:flex;position:relative;border-radius:7px;margin:2px 0}.library-entry.active{background:#eaf2ff}.entry-open{display:flex;align-items:flex-start;gap:9px;min-width:0;width:100%;text-align:left;padding:10px 9px;border-radius:7px}.entry-open>svg{flex-shrink:0;margin-top:2px;color:#7291ad}.entry-open>span{min-width:0;flex:1}.entry-open strong{font-size:13px;font-weight:500;display:block;white-space:normal;overflow-wrap:anywhere;line-height:1.55}.entry-open small{display:block;font-size:11px;color:#8c9caf;line-height:1.6;margin-top:3px}.entry-edit{align-self:center;padding:5px;opacity:0;border-radius:4px}.library-entry:hover .entry-edit,.entry-edit:focus-visible{opacity:1}.category-empty{font-size:11px;color:#98a6b7;margin:3px 24px 12px}footer{display:flex;justify-content:space-between;gap:6px;border-top:1px solid #e9eef4;margin-top:10px;padding-top:10px}footer button{display:flex;align-items:center;gap:6px;font-size:11px;padding:5px}footer small{color:#8999ac}.technical-files{max-height:220px;overflow:auto;font-size:11px}.technical-files p{color:#8c9caf;padding:5px}.technical-files button{display:block;width:100%;text-align:left;overflow-wrap:anywhere;padding:7px}.library-error{font-size:12px;color:#a34b43;overflow-wrap:anywhere}.library-modal-backdrop{position:fixed;inset:0;background:#172b4d44;z-index:3000;display:grid;grid-template-columns:minmax(0,1fr);place-items:center;padding:20px}.library-modal{background:white;border-radius:12px;padding:24px;width:min(420px,calc(100vw - 40px));min-width:0;max-width:100%;box-sizing:border-box;color:#344c67;box-shadow:0 18px 70px #1b335333}.library-modal{max-height:calc(100dvh - 40px);overflow:auto}.category-editors{max-height:45vh;overflow:auto}.category-editor{display:flex;gap:4px;align-items:center;margin:8px 0}.category-editor input{min-width:0;margin:0;flex:1}.category-editor button{padding:6px;display:flex;border-radius:4px}.category-editor button:disabled{opacity:.25;cursor:default}.add-category{display:flex;gap:6px;align-items:center;padding:8px 0;color:#286fce}.library-modal h2{font-size:18px;margin:0 0 20px}.library-modal label{display:block;font-size:13px;margin:14px 0}.library-modal input,.library-modal select{display:block;width:100%;box-sizing:border-box;padding:9px;border:1px solid #dbe4ef;border-radius:6px;margin-top:6px}.library-modal p{font-size:12px;line-height:1.7;color:#7e8fa3}.library-modal footer{justify-content:flex-end}.library-modal footer button{padding:8px 16px;font-size:13px}.library-modal .save{background:#286fce;color:white;border-radius:6px}@media(hover:none){.entry-edit{opacity:1}}
</style>
