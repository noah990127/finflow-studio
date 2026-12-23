<script setup lang="ts">
import {computed, onBeforeUnmount, onMounted, ref} from 'vue'
import DOMPurify from 'dompurify'
import {businessRequest} from '../api/business'
import {transcript} from '../api/meetingExport'
import MeetingSync from './MeetingSync.vue'

import type {Catalog} from '../domain/resourceCatalog'
import type {WorkspaceResource} from '../api/client'
type Task = {id:string; title:string; status:string; owner:string; hours?:number; blocker?:string; evidence:string}
type Meeting = {id:string; category:string; url:string; version:number; resourceId:string; filename:string; date:string;
  analyzedVersion:number; note?:{summary:string; tasks:Task[]; decisions:string[]; risks:string[]}}
type Board = {meetings:Meeting[]; tasks:Task[]; report?:{content:string}}
type Connection = {key:string; title:string; writeFields:string[]; enabled:boolean; baseUrl:string}
const props = defineProps<{projectId:string; resources:WorkspaceResource[]; sessionId?:string|null}>()
const emit = defineEmits<{changed:[]}>()
const project = props.projectId
const board = ref<Board>({meetings:[],tasks:[]})
const catalog = ref<Catalog>()
const category = ref(''), newTitle = ref('项目周会'), filter = ref('')
const links = ref(''), uploads = ref<File[]>([]), picker = ref<HTMLInputElement>()
const busy = ref(false), message = ref(''), error = ref(''), issues = ref<Record<string,string>>({})
const dates = ref<Record<string,string>>({}), cli = ref<Connection[]>([])
const abort = new AbortController()
const accept = '.txt,.md,.markdown,.srt,.vtt,.docx,.pdf'
const selectedFiles=ref<string[]>([])
const candidates=computed(()=>props.resources.filter(f=>f.projectId===project &&
  ['KNOWLEDGE_FILE','OFFICE_FILE'].includes(f.resourceType) && /\.(md|markdown|txt|docx|pdf|vtt|srt)$/i.test(f.name) &&
  !board.value.meetings.some(m=>m.resourceId===f.id&&m.version===f.currentVersion)))
const showAll=ref(false)
const ready = computed(()=>board.value.meetings.filter(m=>m.note))
const pending = computed(()=>board.value.meetings.filter(m=>!m.note || m.version!==m.analyzedVersion))
const visible = computed(()=>board.value.meetings.filter(m=>!filter.value||m.category===filter.value).reverse())
const report = computed(()=>DOMPurify.sanitize(board.value.report?.content ?? ''))
const lastCategory = 'meeting-category-'+project
const shown=computed(()=>visible.value.filter((m,i)=>showAll.value||i<3||m.version!==m.analyzedVersion||!m.note||issues.value[m.id]))
const categoryName = (id:string)=>catalog.value?.categories.find(c=>c.id===id)?.title ?? '未分类'
const request = <T,>(path='',method='GET',body?:unknown)=>businessRequest<T>(project,'/meetings'+path,method,body)
const failure = (e:unknown)=>e instanceof Error ? e.message : '请稍后再试'

async function refresh(){
  const [state, settings] = await Promise.all([request<Board>(), businessRequest<Catalog>(project,'/catalog')])
  board.value=state
  catalog.value=settings
  if(category.value && !settings.categories.some(c=>c.id===category.value)) category.value=''
}
async function init(){
  try {
    await refresh()
    const preferred = localStorage.getItem(lastCategory)
    category.value = catalog.value?.categories.find(c=>c.id===preferred)?.id ??
      catalog.value?.categories.find(c=>c.title===newTitle.value)?.id ?? ''
    cli.value=(await businessRequest<Connection[]>(project,'/connections').catch(()=>[])).filter(c=>c.enabled&&c.baseUrl.startsWith('task-cli://'))
  } catch(e){ error.value=failure(e) }
}
onMounted(init)
onBeforeUnmount(()=>abort.abort())

async function chooseCategory(){
  const current=catalog.value!
  const title=newTitle.value.trim()
  if(!category.value) {
    const match=current.categories.find(c=>c.title===title)
    if(match) category.value=match.id
    else {
      const item={id:'meeting_'+crypto.randomUUID(),title}
      catalog.value=await businessRequest<Catalog>(project,'/catalog','PUT',{
        expectedVersion:current.version, rules:current.rules, categories:[...current.categories,item]})
      category.value=item.id
      emit('changed')
    }
  }
  localStorage.setItem(lastCategory,category.value)
  return category.value
}
async function save(file:File,m?:Meeting){
  const form=new FormData()
  form.append('file',file)
  form.append('category',m?.category || category.value)
  if(m){ form.append('meeting',m.id); form.append('expected',String(m.version)) }
  const response=await fetch('/api/projects/'+encodeURIComponent(project)+'/business/meetings/files',
    {method:'POST',body:form,signal:abort.signal})
  if(!response.ok) throw Error((await response.json().catch(()=>({}))).message || '原稿未保存，请检查文件类型和大小')
  const id=await response.text()
  emit('changed')
  await refresh()
  return id
}
async function run(job:()=>Promise<void>){
  if(busy.value) return
  busy.value=true; message.value='正在准备会议资料…'; error.value=''
  try { await job() }
  catch(e){error.value=failure(e)}
  finally {busy.value=false; message.value=''}
}
async function processBatch(ids:string[],demo=false){
  const skipped=new Set<string>()
  let completed=0
  for(const [index,id] of ids.entries()){
    if(abort.signal.aborted) return
    let item=board.value.meetings.find(m=>m.id===id)
    if(!item)continue
    delete issues.value[id]
    const label=(index+1)+' / '+ids.length+'　'
    let site=''
    try {
      if(!item.version){
        const route=new URL(item.url)
        site=route.origin+route.pathname+route.hash.split('?')[0]
        if(skipped.has(site)){issues.value[id]='同类页面尚未完成示范，请先解决上一场的导出问题';continue}
        message.value=label+'正在导出口水稿…'
        const result=await transcript(project,item.url,demo,abort.signal,text=>message.value=label+text)
        if(result.warning){skipped.add(site); issues.value[id]='本场已导出，后续需重新示范。'+result.warning}
        await save(result.file,item)
        item=board.value.meetings.find(m=>m.id===id)!
      }
      if(item.analyzedVersion!==item.version) {
        message.value=label+'正在整理 '+item.filename
        await request('/'+id+'/analyze','POST',{version:item.version,sessionId:props.sessionId,date:dates.value[id]||null})
        await refresh()
      }
      completed++
    } catch(e) {
      if(site && !item?.version) skipped.add(site)
      issues.value[id]=failure(e)
    }
  }
  if(completed!==ids.length)error.value='本批已整理 '+completed+' / '+ids.length+' 场。其余场次已保留，可在会议原稿中继续。'
}
function exportReport(){
  const html='<!doctype html><meta charset="utf-8"><title>项目简报</title><main style="max-width:960px;margin:32px auto"><h1>项目简报</h1>'+report.value+'</main>'
  const link=document.createElement('a')
  link.href=URL.createObjectURL(new Blob([html],{type:'text/html'}))
  link.download='项目简报-'+ready.value.at(-1)?.date+'.html'
  link.click()
  setTimeout(()=>URL.revokeObjectURL(link.href),1000)
}
function add(){
  return run(async()=>{
    const urls=links.value.split(/\s+/).filter(Boolean)
    const cat=await chooseCategory()
    const ids=urls.length ? await request<string[]>('/queue','POST',{category:cat,urls}) : []
    links.value='';filter.value=''
    const existing=candidates.value.filter(f=>selectedFiles.value.includes(f.id))
    if(existing.length){
      ids.push(...await request<string[]>('/existing','POST',existing.map(f=>({resourceId:f.id,version:f.currentVersion,category:cat}))))
      selectedFiles.value=[]
      emit('changed')
    }
    await refresh()
    while(uploads.value.length){
      ids.push(await save(uploads.value[0]))
      uploads.value.shift()
    }
    if(picker.value)picker.value.value=''
    await processBatch([...new Set(ids)])
  })
}
function selected(event:Event){return Array.from((event.target as HTMLInputElement).files??[])}
function replace(event:Event,m:Meeting){
  const file=selected(event)[0]
  ;(event.target as HTMLInputElement).value=''
  if(file)void run(async()=>{await save(file,m);await processBatch([m.id])})
}
function discard(id:string){return run(async()=>{await request('/'+id,'DELETE');await refresh()})}
function history(id:string){
  return ready.value.flatMap(m=>m.note!.tasks.filter(t=>t.id===id).map(t=>({m,t})))
}
</script>

<template>
  <main class="ux-surface meetings" aria-label="会议跟进">
    <header><h1 class="ux-page-title">会议跟进</h1><span class="ux-caption">常用工作流</span></header>
    <p>按分类归档口水稿，持续跟进整个项目的任务、风险和人员负荷。</p>
    <form v-if="catalog" @submit.prevent="add">
      <fieldset :disabled="busy">
        <div class="line">
          <label for="meeting-group">会议分类</label>
          <select id="meeting-group" v-model="category">
            <option v-for="c in catalog.categories" :key="c.id" :value="c.id">{{c.title}}</option>
            <option value="">新建分类</option>
          </select>
          <input v-if="!category" v-model="newTitle" required maxlength="40" aria-label="分类名称" placeholder="例如项目周会">
        </div>
        <textarea v-model.trim="links" aria-label="会议链接" rows="3" placeholder="粘贴会议详情页链接，每行一个。已有口水稿也可以直接上传。"/>
        <div class="line">
          <input ref="picker" hidden type="file" multiple :accept="accept" @change="uploads=selected($event)">
          <button type="button" @click="picker?.click()">{{ uploads.length?'已选 '+uploads.length+' 份原稿':'上传口水稿' }}</button>
          <button class="primary" :disabled="(!links&&!uploads.length&&!selectedFiles.length)||(!category&&!newTitle.trim())">整理会议</button>
        </div>
        <details v-if="candidates.length">
          <summary>从项目资料选择{{selectedFiles.length?' · 已选 '+selectedFiles.length+' 份':''}}</summary>
          <small class="ux-caption">已有分类的原稿会保留原分类。</small>
          <label v-for="f in candidates" :key="f.id" class="line"><input type="checkbox" v-model="selectedFiles" :value="f.id">{{f.name}} · v{{f.currentVersion}}</label>
        </details>
      </fieldset>
      <small class="ux-caption">同一页面首次导出需示范一次。已整理的链接会自动跳过。</small>
    </form>
    <div v-if="message" role="status">{{message}}</div>
    <div v-if="error" role="alert">{{error}} <button v-if="!catalog" @click="init">重新连接</button></div>
    <section v-if="ready.length">
      <header><h2 class="ux-section-title">项目任务</h2><span class="ux-caption">汇总全部分类 · 已整理 {{ready.length}} 场</span></header>
      <p v-if="!board.tasks.length">尚未提到具体任务。</p>
      <details v-for="t in board.tasks" :key="t.id">
        <summary><strong>{{t.title}}</strong>　{{t.owner}}　<span :class="{risk:t.status==='阻塞'}">{{t.status}}</span>　{{t.status==='已完成'?'':t.hours==null?'工时待确认':'剩余 '+t.hours+' 小时'}}</summary>
        <p v-for="{m,t:change} in history(t.id)" :key="m.id">{{m.date}} · v{{m.analyzedVersion}}　{{change.evidence}}</p>
        <MeetingSync v-if="cli.length" :project-id="project" :connections="cli" :task="t"/>
      </details>
    </section>
    <section v-if="board.tasks.length">
      <header><h2 class="ux-section-title">项目简报</h2><button @click="exportReport">下载 HTML</button></header>
      <div v-html="report"/>
    </section>
    <section v-if="board.meetings.length">
      <header>
        <h2 class="ux-section-title">会议原稿</h2>
        <select v-model="filter" aria-label="筛选会议分类">
          <option value="">全部分类</option>
          <option v-for="c in catalog?.categories" :key="c.id" :value="c.id">{{c.title}}</option>
        </select>
        <button v-if="pending.length" :disabled="busy" @click="filter='';run(()=>processBatch(pending.map(m=>m.id)))">继续未完成的 {{pending.length}} 场</button>
      </header>
      <article v-for="m in shown" :key="m.id">
        <div class="line">
          <strong>{{m.date||'待整理'}}</strong>
          <span class="ux-caption">{{categoryName(m.category)}}</span>
          <a v-if="m.resourceId" :href="'/api/files/'+m.resourceId+'/download?version='+m.version">{{m.filename}} · v{{m.version}}</a>
          <a v-if="m.url" target="_blank" rel="noreferrer" :href="m.url">{{ m.resourceId?'原会议':m.url }}</a>
          <small class="ux-caption">{{!m.version?'待导出':m.version===m.analyzedVersion?'已整理':m.note?'暂用 v'+m.analyzedVersion:'已保存 · 待整理'}}</small>
        </div>
        <p v-if="m.note">{{m.note.summary}}</p>
        <p v-for="d in m.note?.decisions" :key="d">决定　{{d}}</p>
        <p v-for="r in m.note?.risks" :key="r" class="risk">风险　{{r}}</p>
        <p v-if="issues[m.id]" class="risk">{{issues[m.id]}}</p>
        <details :open="!m.note||m.version!==m.analyzedVersion">
          <summary>{{m.version?'更正或补充原稿':'导出或补交'}}</summary>
          <div class="line">
            <input v-if="m.version" type="date" title="为未整理的原稿或下次更正补充日期" aria-label="开会日期" :disabled="busy" v-model="dates[m.id]">
            <button v-if="!m.version||m.version!==m.analyzedVersion" :disabled="busy" @click="run(()=>processBatch([m.id]))">继续整理</button>
            <button v-if="!m.version" :disabled="busy" @click="run(()=>processBatch([m.id],true))">重新示范</button>
            <input type="file" aria-label="选择本场口水稿" :disabled="busy" :accept="accept" @change="replace($event,m)">
            <button v-if="!m.version" :disabled="busy" @click="discard(m.id)">移除此链接</button>
          </div>
        </details>
      </article>
      <button v-if="visible.length>shown.length||showAll" :disabled="busy" @click="showAll=!showAll">{{showAll?'只看最近三场':'查看全部 '+visible.length+' 场'}}</button>
    </section>
  </main>
</template>

<style scoped>
.meetings{max-width:960px;margin:auto;padding:clamp(12px,3%,32px);overflow-wrap:anywhere;color:var(--text-body);background:white;container-type:inline-size;box-sizing:border-box;min-width:0}
header,.line{display:flex;align-items:center;flex-wrap:wrap;gap:8px 14px}
h1,h2,p{margin:0}
p,summary,[role]{margin-block:8px}
form,section{padding:18px 0;border-top:1px solid var(--border-default,#e4eaf1);margin-top:16px}
fieldset{padding:0;margin:0;min-width:0;border:0}
article{padding:14px 0;border-bottom:1px solid #edf0f4}
.meetings :is(button,input,select,textarea){font:inherit;line-height:1.5;min-width:0;max-width:100%;box-sizing:border-box;padding:6px 10px;background:white;border:1px solid #d7e1ef;border-radius:6px;color:inherit}
textarea{width:100%;resize:vertical;display:block;margin:12px 0}
small{display:block;margin-block:6px}
button,summary,select{cursor:pointer}
button:disabled{opacity:.5;cursor:default}
.meetings .primary{background:#2067d2;color:white;margin-left:auto;border-color:#2067d2}
summary,a{color:#235fae}
.risk,[role=alert]{color:#99420a}
@container(max-width:480px){.line{gap:8px}article .line>*{flex-basis:100%}.line>input{width:100%}}
</style>
