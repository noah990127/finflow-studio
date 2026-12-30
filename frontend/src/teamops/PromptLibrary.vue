<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { BookMarked, Search } from 'lucide-vue-next'
import { post, write } from './api'
import { dateTime } from './labels'
import { fillGoal } from '../domain/personalStart'
import { message } from './formSupport'
import { offerPersonalDraft } from './agentHandoff'
import { fillFlow, flowCommands, flowFields, flowStates, flowViews, type Edition, type FlowPage, type PrivateFlow } from './workTemplates'
import './forms.css'

const props = defineProps<{actor:string; tenant?:string; inlineOnly?:boolean; recipeOnly?:boolean; seed?:string; disabled?:boolean; limit?:number}>()
const emit = defineEmits<{use:[text:string]; recipeSaved:[]}>()
const path = '/my-workflows'
const open = ref(false), saving = ref(false), loading = ref(false)
const list = ref<FlowPage>(), page = ref(1), tenant = ref(''), project = ref('')
const editionId = ref(''), term = ref(''), search = ref(''), error = ref(''), status = ref('')
const view = ref<keyof typeof flowViews>('MINE')
const editor = ref<PrivateFlow>()
const choice = ref<{item:PrivateFlow|Edition; action:keyof typeof flowCommands}>()
const target = ref(''), reason = ref('')
const fields = computed(()=>choice.value?.action==='USE' ? flowFields(choice.value.item.instructions) : [])
const values = ref(new Map<string,string>())
const locked = computed(()=>saving.value || loading.value || props.disabled)
const projectName = (id?:string)=>list.value?.projects.find(p=>p.id===id)?.name
const manager = (id?:string)=>list.value?.projects.some(p=>p.id===id && p.manager)
const blank = ()=>{ editor.value=undefined; choice.value=undefined; reason.value=target.value=error.value=''; values.value.clear() }
let epoch=0
function clear() {
  epoch++
  open.value=loading.value=saving.value=false
  list.value=undefined
  page.value=1
  editionId.value=search.value=term.value=project.value=tenant.value=status.value=''
  blank()
}
watch([()=>props.actor,()=>props.tenant],clear)
watch(open,active=>{ if (!active) clear() })
onBeforeUnmount(clear)

async function load(n=1) {
  const ticket=++epoch
  loading.value=true
  error.value=''
  list.value=undefined
  page.value=n
  try {
    const reply=await post<FlowPage>('',path+'/list',{actor:props.actor,tenant:tenant.value,projectId:project.value,
      view:view.value,term:term.value,page:n,editionId:editionId.value})
    if (ticket!==epoch) return
    if (reply.actor!==props.actor || tenant.value && reply.tenant!==tenant.value) throw new Error('工作范围已变化，请刷新。')
    tenant.value=reply.tenant
    list.value=reply
  } catch(e) { if (ticket===epoch) error.value=message(e) }
  finally { if(ticket===epoch) loading.value=false }
}
function switchView(next:keyof typeof flowViews, notice='', edition='') {
  blank()
  editionId.value=edition
  view.value=next
  search.value=term.value=project.value=''
  status.value=notice
  void load()
}
function show() {
  tenant.value=props.tenant ?? ''
  open.value=true
  switchView(props.tenant ? 'LIBRARY':'MINE')
}
function showNotice(id:string,action:string) {
  if (!props.tenant) return
  tenant.value=props.tenant
  open.value=true
  switchView(action==='SUBMIT'?'REVIEW':'HISTORY','',id)
}
function showStandard(id:string) {
  if (!props.tenant) return
  tenant.value=props.tenant
  open.value=true
  switchView('LIBRARY','',id)
}
function startRecipe(recipe:{title:string;instructions:string}) {
  if (props.tenant || locked.value || open.value) return
  // Accepted-task drafts need no access to the personal library or other projects.
  if (props.recipeOnly) open.value=true
  else show()
  editor.value={id:'',version:0,...recipe}
}
defineExpose({ showNotice,showStandard,startRecipe })
function edit(item?:PrivateFlow) {
  const seed=props.seed?.trim() ?? ''
  editor.value=item ? {...item} : {id:'',title:seed.split(/[。；\n]/)[0].slice(0,30),instructions:seed,version:0}
  error.value=status.value=''
}
async function run<T>(request:()=>Promise<T>, success:(data:T)=>void) {
  if (locked.value) return
  const ticket=epoch
  saving.value=true
  error.value=status.value=''
  try {
    const result=await request()
    if (ticket===epoch) { saving.value=false; success(result) }
  } catch(e) { if (ticket===epoch) error.value=message(e) }
  finally { if (ticket===epoch) saving.value=false }
}
function save() {
  const item=editor.value
  if (!item) return
  void run(()=>write('',path+'/personal',{actor:props.actor,action:'SAVE',id:item.id,version:item.version,
    title:item.title.trim(),instructions:item.instructions.trim(),confirmed:true}),
    ()=>{
      if (props.recipeOnly) {
        open.value=false
        emit('recipeSaved')
      } else switchView('MINE','已保存到我的流程，仅自己可见。')
    })
}
function choose(action:keyof typeof flowCommands,item:PrivateFlow|Edition) {
  choice.value={action,item}
  target.value=item.projectId || (list.value?.projects.length===1 ? list.value.projects[0].id:'')
  error.value=status.value=''
  if (action==='USE' && fields.value.length===0) confirm()
}
function commit(action:keyof typeof flowCommands|'FORK', item:PrivateFlow|Edition, projectId:string) {
  const personal=action==='DELETE' || action==='USE' && !('state' in item)
  if (!personal && !projectId) return
  const input={actor:props.actor,id:item.id,version:item.version,action,confirmed:true}
  const body=personal ? input : {...input,tenant:tenant.value,projectId,reason:reason.value.trim()}
  const filled=fillFlow(item.instructions,values.value)
  if (action==='USE' && fillGoal(props.seed ?? '',filled).length>(props.limit ?? 12000)) { error.value='加入后超出输入长度，请缩短流程或精简当前草稿。'; return }
  void run(()=>write<{instructions:string}>('',path+(personal?'/personal':'/actions'),body),result=>{
    if (action==='USE') {
      if (!result.instructions || result.instructions!==item.instructions) throw new Error('流程内容有变，请刷新。')
      open.value=false
      if (props.tenant) offerPersonalDraft(props.actor,filled,true)
      else emit('use',filled)
    } else if (action==='FORK') switchView('MINE','已存为个人副本，可点「编辑」调整。副本仍受原项目权限限制。')
    else if (action==='SUBMIT') switchView('HISTORY','已提交，等待另一位项目管理者审核。')
    else if (action==='DELETE') switchView('MINE','已删除私稿。')
    else switchView(view.value,action==='APPROVE' ? '已发布为项目标准。' : action==='RETURN' ? '已退回作者。' : '已撤回该版本。')
  })
}
function confirm() {
  if (choice.value) commit(choice.value.action,choice.value.item,target.value)
}
</script>

<template>
  <button v-if="!inlineOnly" type="button" class="flow-open" :disabled="disabled" @click="show" aria-haspopup="dialog">
    <BookMarked :size="16" aria-hidden="true"/>{{ props.tenant ? '项目标准流程':'常用流程' }}
  </button>
  <el-drawer v-if="open" v-model="open" class="tf-drawer" title="常用流程" append-to-body size="min(580px, 100vw)"
      :close-on-click-modal="!saving && !editor" :close-on-press-escape="!saving && !editor" :show-close="!saving">
    <div class="flow ux-surface tf-form tf-stack" :aria-busy="locked">
      <p v-if="error" class="tf-error" role="alert">{{ error }}</p>
      <p v-if="status" role="status">{{ status }}</p>
      <form v-if="editor" class="tf-stack" @submit.prevent="save">
        <h3>{{ editor.id ? '编辑个人流程':'存为我的流程' }}</h3>
        <p>只保存名称和步骤。下次填写变化的信息即可，不会带上原文件、聊天历史或授权。</p>
        <label class="tf-field">名称<input required v-model="editor.title" maxlength="100" :disabled="locked" placeholder="例如 每周进度汇报"></label>
        <label class="tf-field">流程内容<textarea required rows="10" :disabled="locked" v-model="editor.instructions" maxlength="12000"
          placeholder="列出目标、步骤和交付要求。用【填写：周期】标记每次要替换的内容。"/></label>
        <p class="ux-caption">用「【填写：周期】」等标记留空，每次使用时填写。请移除个人信息和敏感内容。{{editor.instructions.length}} / 12000</p>
        <div class="tf-row">
          <button class="tf-btn primary" :disabled="locked || !editor.title.trim() || !editor.instructions.trim() || editor.instructions.length>12000">保存到我的流程</button>
          <button type="button" class="tf-link" :disabled="locked" @click="recipeOnly ? open=false : blank()">取消</button>
        </div>
      </form>
      <form v-else-if="choice" class="tf-stack" @submit.prevent="confirm">
        <h3>{{ flowCommands[choice.action] }} · {{ choice.item.title }}</h3>
        <template v-if="choice.action==='SUBMIT'">
          <label class="tf-field">接收项目<select v-model="target" :disabled="locked || !!choice.item.projectId" required>
            <option disabled value="">请选择项目</option>
            <option v-for="p in list?.projects" :key="p.id" :value="p.id">{{p.name}}</option>
          </select></label>
          <p>请核对下方全部内容。仅向当前组织的项目管理者提交名称与流程，另一位管理者审核发布后，项目成员可查看和复用。关联文件和历史对话不会共享。</p>
        </template>
        <p v-if="target" class="ux-caption">{{list?.organizations.find(o=>o.id===tenant)?.name}} · {{projectName(target)}} · 第 {{choice.item.version}} 版</p>
        <div class="preview" tabindex="0">{{ choice.item.instructions }}</div>
        <template v-if="choice.action==='USE'">
          <label class="tf-field" v-for="field in fields" :key="field">{{ field }}
            <input :disabled="locked" :value="values.get(field)" @input="values.set(field,($event.target as HTMLInputElement).value)" required maxlength="2000"/>
          </label>
          <p>填写内容只用于这份个人草稿，发送前仍可修改。</p>
        </template>
        <p v-else-if="choice.action==='DELETE'">删除后无法恢复。提交审核和已共享的版本不受影响，可在版本记录单独撤回。</p>
        <p v-else-if="choice.action==='APPROVE'">请确认已脱敏，步骤和权限边界准确。发布后项目成员可复用，上一正式版同时下架。</p>
        <p v-else-if="choice.action==='WITHDRAW'">撤回后不能再复用或审核该版本。已经转入对话的草稿无法收回。</p>
        <label v-else-if="choice.action==='RETURN'" class="tf-field">退回原因<textarea rows="3" v-model="reason" required maxlength="500" :disabled="locked"/></label>
        <div class="tf-row">
          <button class="tf-btn primary" :disabled="locked || fields.some(key=>!values.get(key)?.trim()) ||
             (choice.action==='RETURN'&&!reason.trim()) || (choice.action==='SUBMIT'&&!target)">确认{{ flowCommands[choice.action] }}</button>
          <button class="tf-link" type="button" :disabled="locked" @click="blank">取消</button>
        </div>
      </form>
      <template v-else>
        <p v-if="loading" role="status">正在读取流程…</p>
        <button v-else-if="!list" class="tf-btn" @click="load(page)">刷新</button>
        <template v-else>
          <button v-if="editionId" class="tf-link" :disabled="locked" @click="switchView(view)">查看全部{{flowViews[view]}}</button>
          <div class="tf-row">
            <label v-if="!props.tenant && list.organizations.length>1" class="tf-field">组织
              <select v-model="tenant" :disabled="locked" @change="switchView('MINE')">
                <option v-for="o in list.organizations" :key="o.id" :value="o.id">{{ o.name }}</option>
              </select>
            </label>
            <label v-if="list.organizations.length" class="tf-field">查看
              <select v-model="view" :disabled="locked" @change="switchView(view)">
                <option v-for="(label,key) in flowViews" :key="key" :value="key">{{ label }}</option>
              </select>
            </label>
            <label v-if="!editionId && view!=='MINE'" class="tf-field">项目
              <select v-model="project" :disabled="locked" @change="load()">
                <option value="">全部项目</option>
                <option v-for="p in list.projects" :key="p.id" :value="p.id">{{p.name}}</option>
              </select>
            </label>
            <button v-if="view==='MINE'" class="tf-btn primary" :disabled="locked" @click="edit()">{{seed?.trim()?'保存当前目标':'新建个人流程'}}</button>
            <button v-if="list.pending && view!=='REVIEW'" class="tf-link" :disabled="locked" @click="switchView('REVIEW')">{{list.pending}} 项待我审核</button>
          </div>
          <form v-if="page>1 || list.more || term || list.drafts.length+list.items.length>2" class="tf-row" @submit.prevent="term=search.trim();load()">
            <input v-model="search" type="search" aria-label="查找流程" maxlength="100" :disabled="locked" placeholder="按名称或步骤查找">
            <button class="tf-btn" :disabled="locked"><Search :size="15"/>查找</button>
          </form>
          <p v-if="view==='MINE'">仅自己可见。共享前可编辑流程，去掉具体人名、客户数据和链接。</p>
          <p v-else-if="view==='HISTORY'">仅显示你提交或有权管理的版本。已保存到个人的修改不会自动改变项目标准。</p>
          <p v-else-if="view==='LIBRARY'">仅展示已审核的正式版。用作个人草稿后可以修改，发送前由你核对。</p>
          <p v-if="!list.items.length && !list.drafts.length">{{editionId?'该版本已失效或流程已不可见。':term?'没有匹配的流程。':'暂无'+flowViews[view]+'。'}}</p>
          <article v-for="item in list.drafts" :key="item.id" class="tf-card tf-stack">
            <h3>{{ item.title }}</h3>
            <p v-if="item.projectId" class="ux-caption">{{projectName(item.projectId)}} · 基于项目标准第 {{item.fromVersion}} 版</p>
            <details><summary>查看步骤</summary><div class="preview" tabindex="0">{{item.instructions}}</div></details>
            <div class="tf-row">
              <button class="tf-btn" :disabled="locked" @click="choose('USE',item)">用作草稿</button>
              <button class="tf-link" :disabled="locked" @click="edit(item)">编辑</button>
              <button v-if="list.projects.length" class="tf-link" :disabled="locked" @click="choose('SUBMIT',item)">提交共享</button>
              <button class="tf-link danger" :disabled="locked" @click="choose('DELETE',item)">删除</button>
            </div>
          </article>
          <article v-for="item in list.items" :key="item.id" class="tf-card tf-stack">
            <h3>{{item.title}} · 第 {{item.version}} 版</h3>
            <p class="ux-caption">{{projectName(item.projectId)}} · {{flowStates[item.state]}} · {{dateTime(item.createdAt)}}</p>
            <details :open="!!editionId"><summary>查看步骤与版本信息</summary>
              <p>提交人 {{item.author}}{{item.reviewer ? ' · 审核人 '+item.reviewer:''}}</p>
              <div class="preview" tabindex="0">{{item.instructions}}</div>
              <p>用作草稿 {{item.uses}} 次 · 保存副本 {{item.forks}} 次</p>
            </details>
            <p v-if="item.feedback">退回原因 · {{item.feedback}}</p>
            <div class="tf-row" v-if="item.state==='PUBLISHED'">
              <button class="tf-btn" :disabled="locked" @click="choose('USE',item)">用作草稿</button>
              <button class="tf-link" :disabled="locked" @click="commit('FORK',item,item.projectId)">存为个人副本</button>
            </div>
            <div class="tf-row" v-if="item.state==='PENDING' && manager(item.projectId) && item.author!==actor">
              <button class="tf-btn primary" :disabled="locked" @click="choose('APPROVE',item)">审核发布</button>
              <button class="tf-btn" :disabled="locked" @click="choose('RETURN',item)">退回修改</button>
            </div>
            <button v-if="['PENDING','PUBLISHED'].includes(item.state) && (item.author===actor || manager(item.projectId))" class="tf-link danger"
              :disabled="locked" @click="choose('WITHDRAW',item)">撤回</button>
          </article>
          <nav class="tf-row" aria-label="流程翻页" v-if="page>1 || list.more">
            <button class="tf-btn" :disabled="locked || page<2" @click="load(page-1)">上一页</button>
            第 {{page}} 页
            <button class="tf-btn" :disabled="locked || !list.more" @click="load(page+1)">下一页</button>
          </nav>
        </template>
      </template>
    </div>
  </el-drawer>
</template>

<style scoped>
.flow-open { border:0; background:transparent; color:#215fc8; display:inline-flex; align-items:center; gap:6px; cursor:pointer; min-height:36px; font-size:var(--font-body,14px) }
.flow :is(button,input,textarea,select,summary,.tf-field) { font-size:var(--font-body,14px); min-height:36px }
.flow :is(.tf-row,.tf-field) { min-width:0; max-width:100% }
.flow .tf-row>.tf-field,.flow .tf-row>input { flex:1 1 130px; min-width:0; max-width:100% }
.flow .tf-card { gap:8px }
.flow :is(h3,summary,label) { overflow-wrap:anywhere }
.flow .preview { background:#f6f8fc; padding:12px; overflow:auto; max-height:38vh; white-space:pre-wrap; overflow-wrap:anywhere; line-height:1.55 }
</style>
