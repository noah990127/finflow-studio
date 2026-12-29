<script setup lang="ts">
import { computed, defineAsyncComponent, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { request } from '../api/client'
import type { Crew } from '../domain/agentCrew'
import { reviewExcerpt, reviewNote, type Passage } from '../domain/assistantCanvas'
import { get, requestId } from '../teamops/api'
import type { Tenant } from '../teamops/types'
import { dateTime } from '../teamops/labels'

const Editor=defineAsyncComponent(()=>import('./AgentCrewEditor.vue'))
const props=defineProps<{id?:string;version?:number;body?:string;selection?:Passage;count?:number;revision?:string}>()
const emit=defineEmits<{append:[text:string];changed:[]}>()
type Person={username:string;displayName:string}
type Project={id:string;name:string}
type Item={id:string;version:number;start:number;person:string;project:string;state:string;createdAt:string}
type Page={items:Item[];more:boolean}
type Detail={item:Item;question:string;text:string;answer?:string}
const labels:Record<string,string>={OPEN:'待评审',ANSWERED:'已反馈',CLOSED:'已阅',WITHDRAWN:'已撤回',
  RUNNING:'AI 评审中',SUCCEEDED:'AI 已完成',CANCELED:'已取消',FAILED:'未完成'}
const base='/api/assistant/canvases'
const path=props.id?base+'/'+encodeURIComponent(props.id):base
const excerpt=reviewExcerpt(props.body??'',props.selection)
const members=shallowRef<Crew[]>([]), teams=shallowRef<Tenant[]>([]), projects=shallowRef<Project[]>([]), people=shallowRef<Person[]>([])
const memberId=ref(''), tenant=ref(''), project=ref(''), reviewer=ref('')
const activeMember=computed(()=>members.value.find(m=>m.id===memberId.value))
const editor=ref(false), human=ref(false), checked=ref(false)
const goal=ref('请核对关键结论，指出风险和需要修改的地方。')
const destination=computed(()=>human.value ? people.value.find(p=>p.username===reviewer.value)?.displayName : activeMember.value?.name)
const list=shallowRef<Page>(), page=ref(1), detail=shallowRef<Detail>(), reply=ref('')
const issue=ref(''), notice=ref(''), lookupError=ref(''), busy=ref(false)
let lookup=0, sequence=0, timer:ReturnType<typeof setTimeout>, key=requestId()
const controller=new AbortController()
const signal=controller.signal
const reason=(e:unknown)=>e instanceof Error?e.message:'操作未完成，请刷新核对。'
const showList=ref(!!props.id)
function note(value:Detail) {
  return reviewNote(value.answer||'',value.item.version)
}
async function choices() {
  const token=++lookup
  lookupError.value=''
  try {
    if (!human.value) {
      members.value=await request<Crew[]>('/api/assistant/crews',{signal})
      if (members.value.length===1) memberId.value=members.value[0].id
    } else if (!tenant.value) {
      const items=await get<Tenant[]>('', '/tenants')
      if (token!==lookup) return
      teams.value=items
      if (items.length===1) tenant.value=items[0].id
    } else if (!project.value) {
      const items=await request<Project[]>(base+'/review-projects?'+new URLSearchParams({tenant:tenant.value}),{signal})
      if (token!==lookup) return
      projects.value=items
      if (items.length===1) project.value=items[0].id
    } else {
      const items=await request<Person[]>(base+'/reviewers?'+new URLSearchParams({tenant:tenant.value,project:project.value}),{signal})
      if (token===lookup) people.value=items
    }
  } catch(e) { if (token===lookup) lookupError.value=reason(e) }
}
watch([human,tenant,project],([mode,org],[previous,old])=>{
  if (previous!==mode || old!==org) { projects.value=[];project.value='' }
  people.value=[]
  reviewer.value=''
  void choices()
})
watch([human,tenant,project,reviewer,activeMember,goal],()=>{
  checked.value=false
  key=requestId()
})
function closeEditor(){
  editor.value=false
  memberId.value=''
  members.value=[]
  void choices()
}
function reset(){
  clearTimeout(timer)
  detail.value=undefined
  reply.value=''
  issue.value=notice.value=''
  return ++sequence
}
async function load(n=1,keep=false) {
  if (busy.value || !showList.value) return
  const id=detail.value?.item.id
  const token=++sequence
  try {
    const data=await request<Page>(path+'/reviews?page='+n,{signal})
    if (token!==sequence) return
    if (n>1 && !data.items.length) return void load(n-1)
    list.value=data
    page.value=n
    if (keep && id && data.items.some(x=>x.id===id)) {
      await inspect(id,true)
    } else if (detail.value) reset()
  } catch(e) {
    if (token===sequence) {
      reset()
      list.value=undefined
      issue.value=reason(e)
    }
  }
}
async function inspect(id:string,keep=false) {
  const token=keep?++sequence:reset()
  try {
    const data=await request<Detail>(base+'/reviews/'+encodeURIComponent(id),{signal})
    if (token!==sequence) return
    detail.value=data
    if (data.item.state==='RUNNING' || (props.id && data.item.state==='OPEN')) {
      clearTimeout(timer)
      const delay=data.item.state==='RUNNING'?4000:12000
      const check=()=>{
        if (token!==sequence) return
        if (document.hidden) timer=setTimeout(check,delay)
        else void inspect(id,true)
      }
      timer=setTimeout(check,delay)
    } else if (keep && list.value) {
      list.value={...list.value,items:list.value.items.map(x=>x.id===id?data.item:x)}
    }
  } catch(e) {
    if (token===sequence) {
      reset()
      issue.value=reason(e)
    }
  }
}
async function send() {
  if (!checked.value || !destination.value || busy.value || !goal.value.trim() || !excerpt || !props.id) return
  const member=activeMember.value
  if (!human.value && !member) return
  const target=human.value ? {tenant:tenant.value,project:project.value,recipient:reviewer.value}
    : {member:{id:member!.id,version:member!.version}}
  busy.value=true
  reset()
  try {
    const receipt=await request<{id:string}>(path+(human.value?'/reviews':'/ai-review'),{method:'POST',signal,
      body:JSON.stringify({requestId:key,version:props.version,start:excerpt.start,text:excerpt.text,
        question:goal.value.trim(),confirmed:true,...target})})
    checked.value=false
    key=requestId()
    busy.value=false
    await load()
    await inspect(receipt.id)
  } catch(e) { issue.value=reason(e) }
  finally { busy.value=false }
}
async function decide(action:'WITHDRAW'|'REPLY'|'CLOSE'){
  if (!detail.value || busy.value) return
  if (action==='REPLY' && !reply.value.trim()) return
  const id=detail.value.item.id
  if (action==='WITHDRAW' && !window.confirm('撤回后对方不能再打开本条评审。已经看过或保存的内容无法撤销。')) return
  if (action==='REPLY' && !window.confirm('确认将当前意见发给 '+detail.value.item.person+'？发送后不能修改。')) return
  busy.value=true
  ++sequence
  try {
    await request(base+'/reviews/'+encodeURIComponent(id),{method:'POST',signal,
      body:JSON.stringify({action,confirmed:true,answer:action==='REPLY'?reply.value.trim():undefined})})
    reset()
    notice.value=action==='REPLY'?'已回复发起人。':action==='CLOSE'?'已标为已阅。':'已撤回。'
    busy.value=false
    await load(page.value)
    emit('changed')
  } catch(e) {
    if ([401,403,404].includes((e as {status:number}).status)) reset()
    issue.value=reason(e)
  } finally { busy.value=false }
}
function toggle() {
  showList.value=!showList.value
  if (showList.value) void load()
  else reset()
}
watch(()=>props.revision,()=>{ if(!props.id) void load(page.value,true) })
onMounted(()=>{ if(props.id){ void choices(); void load() } })
onBeforeUnmount(()=>{ ++sequence; ++lookup; clearTimeout(timer); controller.abort() })
</script>

<template>
  <section class="reviews" aria-label="画布评审">
    <button v-if="!id" type="button" :aria-expanded="showList" @click="toggle" :disabled="busy">
      画布评审 · {{count}} 项待处理
    </button>
    <template v-if="showList">
      <div v-if="detail" class="review-result">
        <div class="row">
          <strong>{{labels[detail.item.state]}} · {{detail.item.person}} · 第 {{detail.item.version}} 版</strong>
          <button type="button" :disabled="busy" @click="reset();load(page)">返回评审列表</button>
        </div>
        <p v-if="detail.item.project">{{detail.item.project}}</p>
        <p v-if="id && detail.item.version!==version" role="alert">当前画布已更新。下方意见针对之前的选区。</p>
        <p>{{detail.question}}</p>
        <pre>{{detail.text}}</pre>
        <template v-if="detail.answer">
          <strong>评审意见</strong>
          <pre>{{detail.answer}}</pre>
          <button v-if="id && version===detail.item.version" type="button" :disabled="busy" @click="emit('append',note(detail))">追加意见到草稿</button>
          <button v-if="detail.item.state==='ANSWERED'" type="button" class="primary" :disabled="busy" @click="decide('CLOSE')">标为已阅</button>
        </template>
        <template v-else-if="detail.item.state==='OPEN'">
          <button v-if="id" type="button" :disabled="busy" @click="decide('WITHDRAW')">撤回评审</button>
          <template v-else>
            <textarea v-model="reply" aria-label="我的评审意见" placeholder="写下结论、依据或待补充内容" rows="4" maxlength="4000" :disabled="busy"/>
            <button type="button" class="primary" :disabled="busy || !reply.trim()" @click="decide('REPLY')">仅回复发起人</button>
          </template>
        </template>
        <p v-else-if="detail.item.state==='RUNNING'" role="status">AI 成员正在评审，可稍后从此画布的评审记录查看结果。</p>
        <p v-else>本轮未生成意见，请查看个人 AI 成员协作记录，核对后再试。</p>
      </div>
      <template v-else>
        <fieldset v-if="id" :disabled="busy">
          <div class="row">
            <button type="button" :aria-pressed="!human" @click="human=false">@ AI 成员</button>
            <button type="button" :aria-pressed="human" @click="human=true">@ 同事</button>
            <template v-if="!human">
              <select aria-label="选择 AI 评审成员" v-model="memberId">
                <option value="">选择 AI 成员</option>
                <option v-for="m in members" :key="m.id" :value="m.id">{{m.name}}</option>
              </select>
              <button type="button" @click="editor=true">管理 AI 成员</button>
            </template>
            <template v-else>
              <select aria-label="评审组织" v-model="tenant">
                <option value="">选择组织</option>
                <option v-for="org in teams" :key="org.id" :value="org.id">{{org.name}}</option>
              </select>
              <select v-if="tenant" aria-label="共同项目" v-model="project">
                <option value="">选择共同项目</option>
                <option v-for="p in projects" :key="p.id" :value="p.id">{{p.name}}</option>
              </select>
              <select v-if="project" aria-label="选择评审同事" v-model="reviewer">
                <option value="">选择同事</option>
                <option v-for="p in people" :key="p.username" :value="p.username">{{p.displayName}}（{{p.username}}）</option>
              </select>
            </template>
          </div>
          <p v-if="lookupError" role="alert">{{lookupError}} <button type="button" @click="choices">重新读取</button></p>
          <p v-if="human">仅限双方直接参与的进行中项目。对方从个人待办回复，无权打开私人画布和原件。</p>
          <p v-else>使用个人 AI 成员和已授权的私人写作偏好。只做文字评审，不调用外部工具。</p>
          <template v-if="excerpt">
            <label>评审要求 <textarea v-model="goal" rows="2" maxlength="500" aria-label="评审要求"/></label>
            <p>第 {{version}} 版 · {{selection?'选区':'全文'}} {{excerpt.text.length}} 字。请检查正文和链接是否适合分享。</p>
            <pre>{{excerpt.text}}</pre>
            <div class="row">
              <label><input type="checkbox" :disabled="!destination" v-model="checked"/>
                确认将以上要求和{{selection?'选区':'全文'}}交给{{destination||'所选评审人'}}{{human&&reviewer?'（'+reviewer+'）':''}}</label>
              <button type="button" class="primary" :disabled="!checked || !destination || !goal.trim()" @click="send">发起评审</button>
            </div>
          </template>
          <p v-else role="alert">请收起并在原文区选取 1 至 8000 字，再发起评审。</p>
        </fieldset>
        <div class="row">
          <strong>{{id?'本画布的评审记录':'待评审与待阅反馈'}}</strong>
          <button type="button" :disabled="busy" @click="load(page)">刷新记录</button>
          <button v-if="page>1" type="button" :disabled="busy" @click="load(page-1)">上一页</button>
          <button v-if="list?.more" type="button" :disabled="busy" @click="load(page+1)">下一页</button>
        </div>
        <button v-for="item in list?.items" :key="item.id" type="button" class="review-entry"
          :disabled="busy || item.state==='WITHDRAWN'" @click="inspect(item.id)">
          {{labels[item.state]}} · {{item.person}} · 第 {{item.version}} 版 · {{dateTime(item.createdAt)}}
          <small v-if="item.project">{{item.project}}</small>
        </button>
        <p v-if="list && !list.items.length">暂无可查看的评审记录。</p>
      </template>
      <p v-if="busy || notice" role="status">{{busy?'正在提交…':notice}}</p>
      <p v-if="issue" role="alert">{{issue}}</p>
    </template>
    <Editor v-if="editor" manage-only @close="closeEditor"/>
  </section>
</template>
<style scoped>
.reviews{min-width:0;overflow-wrap:anywhere;line-height:1.5;font-size:14px;padding:6px 0}
.row{display:flex;flex-wrap:wrap;align-items:center;gap:4px 8px}
fieldset{margin:0 0 6px;padding:0 0 6px;min-width:0;border:none;border-bottom:1px solid #c6d5e5}
button,select,textarea{font:inherit;border-radius:6px;min-height:36px;max-width:100%;box-sizing:border-box}
button{background:transparent;border:none;color:#215a9d;padding:4px 8px;cursor:pointer}
button:hover,button[aria-pressed=true]{background:#e2edf9}
button.primary{background:#215a9d;color:white}
button:disabled{opacity:.55;cursor:default}
select,textarea{background:white;border:1px solid #c5d4e2;padding:5px}
textarea{display:block;width:100%;resize:vertical}
.review-entry{width:100%;text-align:left;display:block}
small{display:block;color:#58687c}
p,pre{margin:5px 0}
pre{white-space:pre-wrap;font:inherit;max-height:18vh;overflow:auto;border-left:3px solid #b5cfe9;background:#fff;padding:4px 8px}
[role=alert]{color:#963417}
</style>
