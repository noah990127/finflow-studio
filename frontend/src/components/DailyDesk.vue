<script setup lang="ts">
import { desktopManagerKey } from '../teamops/desktopScopes'
import { computed, inject, nextTick, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { Layers, Paperclip, ChevronDown } from 'lucide-vue-next'
import { api, request, type Project, type WorkspaceResource } from '../api/client'
import { useDailyResults, type DraftResult } from '../stores/dailyResults'
import { useProjectsStore } from '../stores/projects'
import type { PendingDaily } from '../domain/dailyDrafts'
import { evidenceCoverage, evidenceParts, dailyRecipe, dailyRequest, recipeSettings, scenes, slash, readPreferences, savedWriting, type DailyInput, type Writing } from '../domain/dailyWork'
import { draftFormats, draftWriting, resumeWriting, type DraftWriting, type DraftFormat } from '../domain/dailyWork'
import { formatLabel } from '../domain/deliverableFile'
import { captureFile, captureRoom, captureText } from '../domain/dailyCapture'
import { indexedResult, intakeFormats, localPhoto, intakeTransfer, suggestScene, combineNotes, correctionGoal, correctionSources, isSnapshot, refreshedSources, todayIntake, snapshotPurpose, type SnapshotPurpose } from '../domain/dailyIntake'
import { dailyPreview } from '../domain/dailyPreview'
import { uploadSelectionError } from '../domain/fileUpload'
import { crewArtifacts, finalOutput, runStatus, stageStatus, type CrewRun, type RunSummary, type WorkSource } from '../domain/agentCrewRun'
import { requestId } from '../teamops/api'
import CrewDeliveryCheck from './CrewDeliveryCheck.vue'
import CrewArtifactList from './CrewArtifactList.vue'
import CanvasAction from './CanvasAction.vue'
import PromptLibrary from '../teamops/PromptLibrary.vue'
const props=defineProps<{actor:string;project?:Project|null;loadedProject?:string;loadingProject?:boolean;current?:WorkspaceResource;materials:WorkspaceResource[];ensure:()=>Promise<Project>}>()
const projects=useProjectsStore()
const openDesktop = inject(desktopManagerKey)!
function manageNotifications() {
  // Keep the draft and uploads mounted while giving the pairing prompt keyboard focus.
  open.value = false
  openDesktop()
}
const results=useDailyResults()
const viewedProject=ref('')
function markVisible(){
  const value=run.value
  if(open.value && !document.hidden && (value?.status==='FAILED'||value?.status==='SUCCEEDED'))
    void results.seen(value.id)
}
function received(value:CrewRun){
  run.value=value
  markVisible()
}
const emit=defineEmits<{refresh:[];notice:[string]}>()
type Entry = RunSummary & {sessionId:string}
type Memory = {id:string;key:string;scope:string;actorId:string;value:Writing}
const key='daily-writing-v1'
const memory=ref<Memory>(), preferences=ref(savedWriting()), usePrefs=ref(true), loadingPrefs=ref(false)
const usingPrefs=computed(()=>usePrefs.value && !preferences.value.paused && !memory.value?.value.paused)
const open=ref(false), scene=ref(5), notes=ref(''), review=ref(true), busy=ref(false)
const desk=ref<HTMLElement>()
const picking=ref(false), resultBox=ref<HTMLElement>(), excerpt=ref(''), viewedProjectId=ref('')
const suggestion=ref(''), autoScene=ref(true), openingResult=ref(false)
function inferScene(){
  if(!autoScene.value) return
  const names=[...selected.value.map(s=>s.name),...files.value.filter(f=>!captureText(f)).map(f=>f.name)]
  const clip=files.value.map(f=>captureText(f)).findLast(Boolean)
  const hint=suggestScene(notes.value,names,clip)
  scene.value=hint.scene
  suggestion.value=names.length || clip ? hint.reason : ''
}
const guide=[
  '按结果、风险和下周计划整理','提取决议、分工和期限','标出条款风险和修改建议',
  '核对单位、异常和计算依据','列出分工、预算和备选方案','合并要点，列出待办和待拍板事项',
]
function choose(i:number) {
  scene.value=i
  autoScene.value=false
  suggestion.value=''
  picking.value=false
  void nextTick(()=>noteBox.value?.focus())
}
function focusComposer(){
  if(!busy.value && !run.value) noteBox.value?.focus({preventScroll:true})
}
const formats=ref<DraftFormat[]>([])
const issue=ref(''), activity=ref(''), completed=ref(false), preferenceInfo=ref('')
const files=shallowRef<File[]>([]), input=ref<HTMLInputElement>()
const selected=ref<WorkSource[]>([])
const run=shallowRef<CrewRun>(), session=ref(''), history=ref<Entry[]>([])
const photo=shallowRef<File>()
const photoUrl=ref('')
// Create only the explicitly previewed image. Close on removal, draft change,
// project switch or leaving the dialog. Never persist a blob URL.
watch([photo,files,open,run],([item,items,visible,current],_,cleanup)=>{
  photoUrl.value=''
  if(!item || !items.includes(item) || !visible || current || !localPhoto(item)){
    photo.value=undefined
    return
  }
  const url=URL.createObjectURL(item)
  photoUrl.value=url
  cleanup(()=>URL.revokeObjectURL(url))
})
function photoUnavailable(){
  photo.value=undefined
  issue.value='浏览器无法预览这张图片，请先核对原图。'
}
const noteBox=ref<HTMLTextAreaElement>(), captureNotice=ref('')
const repeated=computed(()=>notes.value.trim() ? files.value.findIndex(f=>captureText(f)===notes.value) : -1)
function writingEdits(){
  return loadingPrefs.value ? undefined : draftWriting(memory.value,preferences.value)
}
const preferenceState=computed(()=>{
  if (preferences.value.paused || memory.value?.value.paused) return '已暂停'
  if (!usePrefs.value) return '本次不用'
  if (Object.values(readPreferences(preferences.value)).some(Boolean)) {
    const saved=readPreferences(memory.value?.value)
    return JSON.stringify(saved)===JSON.stringify(readPreferences(preferences.value))?'本次沿用已记住的偏好':'本次使用，未记住更改'
  }
  return memory.value?'本次未填写':''
})
const canvas=ref<InstanceType<typeof CanvasAction>>()
const library=ref<InstanceType<typeof PromptLibrary>>()
const root=()=>'/api/assistant/sessions/'+encodeURIComponent(session.value)+'/crew-runs'
const path=computed(()=>root()+'/'+encodeURIComponent(run.value?.id ?? ''))
const evidence=computed(()=>{
  const work=run.value?.work
  return work?.source?[work.source]:work?.batch?.sources ?? []
})
const finalText=computed(()=>finalOutput(run.value))
const recipe=computed(()=>{
  const current=run.value
  if(!current || !finalText.value) return
  return dailyRecipe(current.input,current.total,crewArtifacts(current.work).map(f=>f.format),finalText.value)
})
const preview=computed(()=>{
  if(!finalText.value) return ''
  try {return dailyPreview(finalText.value,evidence.value)}
  catch {return ''}
})
function selectExcerpt(){
  const selection=window.getSelection()
  const text=selection?.toString() ?? ''
  excerpt.value=selection?.rangeCount && resultBox.value?.contains(selection.getRangeAt(0).commonAncestorContainer)
    && text.trim() && text.length<=8000 ? text : ''
}
const coverage=computed(()=>{
  const w=run.value?.work
  const texts=w?.sourceText ? [w.sourceText] : (w?.batch?.inputs ?? []).map(f=>f.text)
  return texts.flatMap((text,i)=>{
    const warning=text.match(/(?:^|\n)解析提示　([^\n]+)/u)?.[1]
    return warning ? ['资料 '+(i+1)+' · '+warning] : []
  })
})
const references=computed(()=>{
  const r=run.value, w=r?.work
  const texts=w?.sourceText?[w.sourceText]:(w?.batch?.inputs??[]).map(input=>input.text)
  return evidenceCoverage(evidence.value,texts,r?.outputs[0]??'',r?.status==='SUCCEEDED'?r.outputs[r.total-1]:undefined)
})
const filter=ref('all')
watch(()=>run.value?.id,()=>{
  filter.value='all'
  excerpt.value=''
  if(desk.value) desk.value.scrollTop=0
})
const shown=computed(()=>references.value.rows.filter(row=>filter.value==='missing'?!row.cited:filter.value==='summary'?row.summary:true))
const running=computed(()=>history.value.some(r=>r.status==='RUNNING') || open.value && run.value?.status==='RUNNING')
const eligible=(r:WorkspaceResource)=>r.projectId===props.project?.id && r.resourceType.endsWith('_FILE') && r.status==='READY'
const options=computed(()=>props.materials.filter(eligible).filter(item=>!selected.value.some(s=>s.id===item.id)))
let epoch=0, refreshId=0, timer=0, poll=0, destroyed=false
let pending:PendingDaily|undefined
const describe=(e:unknown)=>e instanceof Error?e.message:'未能完成，请重试'
// Returning from a team can restore the chat faster than the project library.
// Defer just this open, without taking the private draft before revalidation.
const waiting = shallowRef<{actor:string; project:string; initial?:DailyInput}>()
watch([waiting,()=>props.actor,()=>props.project?.id,()=>props.loadedProject,()=>props.loadingProject],
  ([intent,actor,project,loaded,loading],_,onCleanup)=>{
    if(!intent) return
    if(destroyed || actor!==intent.actor || project!==intent.project) {
      waiting.value=undefined
      return
    }
    if(loaded===project){
      waiting.value=undefined
      prepare(intent.initial)
      return
    }
    if(!loading) {
      waiting.value=undefined
      emit('notice','暂时无法核对项目资料，原草稿仍在本页。请重试打开场景起草。')
      return
    }
    const expiry=window.setTimeout(()=>{
      if(waiting.value!==intent) return
      waiting.value=undefined
      emit('notice','项目资料核对超时，草稿未改动。请重试打开场景起草。')
    },30000)
    onCleanup(()=>window.clearTimeout(expiry))
  },{flush:'post'})
const title=computed(()=>waiting.value?'正在核对资料':busy.value?'准备中':results.count?'查看结果':running.value?'起草中':completed.value?'查看结果':'场景起草')
const draftReady=computed(()=>notes.value.trim() || files.value.length || selected.value.length)
function live(token:number){ return token===epoch && !destroyed }
function stop(){ window.clearTimeout(timer);window.clearTimeout(poll);refreshId++;epoch++ }
function remember(project=props.project?.id ?? ''){
  if (!draftReady.value) return
  projects.daily.remember(props.actor,project,{scene:scene.value, notes:notes.value, formats:formats.value,review:review.value,
    usePrefs:usePrefs.value, writing:writingEdits(), files:files.value, selected:selected.value, pending})
}
function stored(){return projects.daily.has(props.actor,props.project?.id ?? '')}
watch(()=>props.project?.id,(_,previous)=>{
  // Keep the local composition when its own personal space is first provisioned.
  if (!previous && props.project?.personalSpace) return
  remember(previous ?? '')
  stop()
  open.value=busy.value=openingResult.value=completed.value=false
  scene.value=5
  preferences.value=savedWriting()
  memory.value=undefined
  formats.value=[]
  review.value=usePrefs.value=true
  run.value=undefined
  session.value=notes.value=issue.value=activity.value=''
  selected.value=[]; files.value=[]; history.value=[]; pending=undefined
  void sync()
})
async function sync(){
  const project=props.project?.id
  if (!project || destroyed) return
  window.clearTimeout(timer)
  const seq=++refreshId
  try {
    const rows=await request<Entry[]>('/api/assistant/daily?projectId='+encodeURIComponent(project))
    if (seq!==refreshId) return
    const done=rows.find(r=>r.status!=='RUNNING' && history.value.some(h=>h.id===r.id && h.status==='RUNNING'))
    if (done) {
      void results.sync()
      completed.value=true
      emit('notice',done.status==='SUCCEEDED'?'起草已完成，可在「查看结果」核对成果。':'起草已结束，请在「查看结果」核对进度。')
      emit('refresh')
    }
    history.value=rows
  } catch(e) {
    if (seq===refreshId && open.value) issue.value='暂时无法同步历史。'+describe(e)
  } finally {
    if(seq===refreshId && running.value && !document.hidden) timer=window.setTimeout(sync,8000)
  }
}
function visible(){ if(!document.hidden){ markVisible(); void sync(); if(open.value && run.value?.status==='RUNNING') follow(run.value.id,epoch) } }
onMounted(()=>{ void sync(); document.addEventListener('visibilitychange',visible) })
onBeforeUnmount(()=>{remember();destroyed=true; stop();document.removeEventListener('visibilitychange',visible)})
async function currentPreference(){
  const list=await request<Memory[]>('/api/assistant/memory',{cache:'no-store'},8000)
  return list.find(v=>v.actorId===props.actor && v.key===key && v.scope==='USER_PREFERENCE')
}
async function loadPreference(token:number, edits?:DraftWriting){
  loadingPrefs.value=true
  try {
    const entry=await currentPreference()
    if(!live(token)) return
    memory.value=entry
    preferences.value=resumeWriting(entry,edits)
  } catch { if(live(token)) { memory.value=undefined; preferences.value=savedWriting(); preferenceInfo.value='偏好读取失败，本次只按已填写的内容起草。' } }
  finally {if(live(token)) loadingPrefs.value=false}
}
async function save(remove=false) {
  if(busy.value) return
  const token=epoch
  busy.value=true
  try{
    if(remove && memory.value){
      await request('/api/assistant/memory/'+encodeURIComponent(memory.value.id),{method:'DELETE'})
      if(!live(token)) return
      memory.value=undefined
      preferences.value=savedWriting()
      preferenceInfo.value='以后不再套用此偏好，已生成的历史记录保留。'
    } else if (!remove) {
      const value=savedWriting(preferences.value)
      if(!Object.values(readPreferences(value)).some(Boolean)) throw new Error('请填写需要记住的偏好')
      const saved=await request<Memory>('/api/assistant/memory',{method:'PUT',body:JSON.stringify({key,scope:'USER_PREFERENCE',value})})
      if(!live(token)) return
      memory.value=saved
      preferenceInfo.value=value.paused?'已暂停使用偏好。取消勾选并再次保存即可恢复。':'已记住，将用于'+
        ['场景起草',value.chat?'个人项目对话':'',value.crew?'私人 AI 协作':''].filter(Boolean).join('、')+'。'
      usePrefs.value=true
    }
  } catch(e) {if (live(token)) preferenceInfo.value=describe(e)}
  finally { if(live(token)) busy.value=false }
}
function addSource(resource:WorkspaceResource) {
  if(!eligible(resource) || selected.value.some(s=>s.id===resource.id)) return
  if (selected.value.length+files.value.length>=50){issue.value='本次最多整理 50 份资料';return}
  captureNotice.value=''
  selected.value.push({id:resource.id,version:resource.currentVersion,name:resource.name})
  inferScene()
}
function attach(list:File[],auto=true) {
  if(busy.value || !list.length || run.value) return
  const next=refreshedSources(files.value,list)
  issue.value=uploadSelectionError(next,50)
  if(next.length+selected.value.length>50) issue.value='本次最多整理 50 份资料，请分批处理。已保留原有选择。'
  if (issue.value) return
  files.value=next
  if(auto) inferScene()
  return true
}
function capture(text:string, fromNotes=false) {
  captureNotice.value=''
  try {
    const current=files.value.findIndex(f=>captureText(f)===text)
    if(current!==-1) {
      if(!fromNotes) issue.value='这条记录已在资料中，未重复加入。'
      return
    }
    if(!attach([captureFile(text)],false)) return
    if(fromNotes) notes.value=''
    inferScene()
    captureNotice.value='已收为资料 '+(selected.value.length+files.value.length)+'，可以继续粘贴。开始起草时才上传。'
  }catch(e){ issue.value=describe(e) }
  if(fromNotes) noteBox.value?.focus()
}
function removeFile(i:number) {
  files.value=files.value.filter((_,index)=>index!==i)
  inferScene()
  captureNotice.value=''
}
function takeBack(i:number){
  const text=captureText(files.value[i])
  if(!text || notes.value || text.length>11000) return
  notes.value=text
  removeFile(i)
  noteBox.value?.focus()
}
function addNote(event:KeyboardEvent){
  if(event.isComposing || event.repeat || busy.value || !notes.value.trim()) return
  event.preventDefault()
  capture(notes.value,true)
}
function selectFiles(){
  attach(Array.from(input.value?.files ?? []))
  if(input.value) input.value.value=''
}
const mergeOffer=shallowRef<DailyInput>()
watch([open,()=>props.project?.id,()=>props.actor],([visible,project,actor],[,priorProject,priorActor])=>{
  if(!visible || project!==priorProject || actor!==priorActor) mergeOffer.value=undefined
})
function prepare(initial?:DailyInput, merge=false){
  if(busy.value) return
  if(stored() && props.project && props.project.id!==props.loadedProject){
    if(waiting.value) {
      emit('notice','正在恢复草稿，请在打开后再添加资料。')
      return
    }
    waiting.value={actor:props.actor,project:props.project.id,initial}
    if(!props.loadingProject) emit('refresh')
    return
  }
  epoch++
  window.clearTimeout(poll)
  run.value=undefined
  viewedProject.value=viewedProjectId.value=''
  picking.value=false
  void results.sync()
  issue.value=preferenceInfo.value=activity.value=''
  const draft=projects.daily.take(props.actor,props.project?.id ?? '',props.loadedProject,props.materials)
  if(draft){
    scene.value=draft.scene
    autoScene.value=false
    suggestion.value=''
    notes.value=draft.notes
    selected.value=draft.selected
    files.value=draft.files
    formats.value=draft.formats??[]
    review.value=draft.review
    usePrefs.value=draft.usePrefs
    pending=draft.pending
    if(draft.removed) issue.value='已移除 '+draft.removed+' 份版本变化或不可用的资料，请重新选择后再起草。'
    if(pending) issue.value+=' 上次提交状态待核实，请先查看最近的起草记录。'
  }
  captureNotice.value=''
  const edits=draft?.writing ?? (!draft && draftReady.value ? writingEdits() : undefined)
  // Additional captures belong to this private draft. Never erase the
  // author's goal or silently ignore a new one sent with the next upload.
  const append=!!(initial && draftReady.value)
  if(!draft && !draftReady.value){
    scene.value=5
    autoScene.value=true
    suggestion.value=''
  }
  // A daily roll-up is a separate purpose. A second click can refresh the
  // same snapshot, but never fold unrelated material into it silently.
  mergeOffer.value=undefined
  if(initial && append && !merge && snapshotPurpose(initial.files)!==snapshotPurpose(files.value)){
    mergeOffer.value=initial
  }else if(initial) {
    const preset=recipeSettings(initial.scene,initial.notes??'')
    const prior=issue.value
    try {
      const next=combineNotes(notes.value,initial.notes)
      const today=initial.files?.some(isSnapshot)
      const refresh=today && files.value.some(isSnapshot)
      const incoming=[...(initial.files??[])]
      if(initial.clip){
        if(files.value.some(f=>captureText(f)===initial.clip)) issue.value='这条记录已在资料中，未重复加入。'
        else incoming.push(captureFile(initial.clip))
      }
      if(!incoming.length || attach(incoming,false)){
        notes.value=next
        if(!append) usePrefs.value=true
        if(!append || preset){
          formats.value=preset?.formats??[]
          review.value=preset?.review??true
        }
        if(today || !append || !incoming.length && !initial.clip) {
          scene.value=initial.scene
          suggestion.value=initial.reason ?? ''
          autoScene.value=!!initial.reason && initial.reason!=='已指定场景'
        }else inferScene()
        if(refresh) captureNotice.value='已更新待办快照，手动添加的资料均保留。'
        else if(preset) captureNotice.value='已沿用流程的交付格式和自检设置，原有资料均保留。'
        else if(append && !issue.value) captureNotice.value='已合并到本项目的草稿，原有要求和资料均保留。'
      }
    } catch(e) {issue.value=describe(e)}
    if(prior && !issue.value) issue.value=prior
  } else if(!draft && !draftReady.value && props.current && eligible(props.current)){
    addSource(props.current)
  }
  preferences.value=savedWriting()
  open.value=true
  void nextTick(focusComposer)
  void loadPreference(epoch,initial && !append ? undefined : edits)
  void sync()
}
function captureToday(text:string,purpose?:SnapshotPurpose){
  try {prepare(todayIntake(text,purpose))}
  catch(e){emit('notice',describe(e))}
}
function openResult(item:DraftResult){
  if(busy.value || waiting.value){
    emit('notice','正在处理当前内容。完成后可打开成果，草稿已保留。')
    return
  }
  const row=indexedResult(props.actor,results.actor,[...results.rows,...(results.active??[])],item)
  if(!row){
    emit('notice','记录已变化，请刷新后从待查看或原项目的起草记录打开。')
    void results.sync()
    return
  }
  return inspect(row)
}
defineExpose({prepare,captureToday,openResult})
function show(){
  if (busy.value) {open.value=true;return}
  if (stored() || draftReady.value) return prepare()
  if (results.rows.length===1) return openResult(results.rows[0])
  if (results.rows.length>1) return prepare()
  if (run.value || running.value || completed.value) {
    const item=history.value[0]
    if(item) return inspect(item)
  }
  prepare()
}
function follow(id:string,token:number) {
  window.clearTimeout(poll)
  if(!live(token) || !open.value || document.hidden) return
  const target=root()+'/'+encodeURIComponent(id)
  poll=window.setTimeout(async()=>{
    if(!live(token) || !open.value || busy.value || document.hidden) return
    try{
      const value=await request<CrewRun>(target)
      if(!live(token)) return
      if(value.id!==id) throw new Error('进度与当前记录不匹配。')
      received(value)
      issue.value=''
      if(value.status!=='RUNNING') {void sync(); emit('refresh'); return}
    } catch(e) {if(live(token)) issue.value='状态核对失败，请勿重复提交。'+describe(e)}
    follow(id,token)
  },3000)
}
async function inspect(item:Entry|DraftResult){
  if(busy.value) return
  const actor=props.actor
  const token=++epoch
  const listed='projectId' in item
  loadingPrefs.value=false
  window.clearTimeout(poll)
  open.value=busy.value=openingResult.value=true
  issue.value=activity.value=''
  completed.value=false
  viewedProject.value='projectName' in item ? item.projectName : ''
  viewedProjectId.value='projectId' in item ? item.projectId : props.project?.id ?? ''
  session.value=item.sessionId
  run.value=undefined
  try {
    const result=await request<CrewRun>(root()+'/'+encodeURIComponent(item.id))
    if(!live(token)) return
    if(actor!==props.actor || listed && results.actor!==actor || result.id!==item.id || session.value!==item.sessionId)
      throw new Error('成果来源已变化，请刷新工作台后重试。')
    received(result)
    if(result.status==='RUNNING') follow(item.id,token)
  } catch(e) {if(live(token)) issue.value=describe(e)}
  finally {if(live(token)) busy.value=openingResult.value=false}
}
function abortPreparation(){
  if(!busy.value || !activity.value || pending) return
  epoch++
  busy.value=false
  activity.value=''
  issue.value='已停止准备，已上传的资料保留在个人项目。本次未提交模型。'
}
async function collect(projectId:string,token:number) {
  const cache=projects.daily.uploads
  const refs=[...selected.value], total=files.value.length
  for (const [index,file] of files.value.entries()) {
    if(!live(token)) throw new Error('项目已切换')
    let row=cache.get(file)
    if(!row || row.projectId!==projectId) {
      const progress=(percent:number)=>{
        if(live(token)) activity.value='正在上传 '+(index+1)+' / '+total+' · '+percent+'% · '+file.name
      }
      progress(0)
      row=await api.uploadFile(projectId,file,undefined,progress)
      cache.set(file,row)
      if(!live(token)) throw new Error('已停止')
    }
    if(row.projectId!==projectId || !row.id || row.currentVersion<1)
      throw new Error('资料项目或版本不匹配，请重新核对。')
    refs.push({id:row.id,version:row.currentVersion,name:row.name})
  }
  return refs
}
function receive(event:ClipboardEvent|DragEvent){
  if (busy.value || run.value || mergeOffer.value) return
  const target=event.target
  if (target instanceof HTMLElement && target!==noteBox.value &&
      target.closest('textarea,input,[contenteditable]')) return
  const paste='clipboardData' in event
  const transfer=intakeTransfer(paste?event.clipboardData:event.dataTransfer,
    paste && target===noteBox.value?captureRoom(noteBox.value):undefined)
  if(!transfer) return
  event.preventDefault()
  if(transfer.files) attach(transfer.files)
  if(transfer.clip) capture(transfer.clip)
}
async function start(){
  if(busy.value || loadingPrefs.value || mergeOffer.value) return
  const token=epoch
  busy.value=true
  issue.value=''
  try {
    if(repeated.value>=0) return
    command()
    if(!draftReady.value) throw new Error('请添加资料或本次内容。')
    const project=await props.ensure()
    if(!live(token)) return
    const sources=await collect(project.id,token)
    if(!live(token)) return
    if(files.value.length) emit('refresh')
    if(usingPrefs.value && memory.value){
      const latest=await currentPreference()
      if(!live(token)) return
      if(!latest || latest.id!==memory.value.id || JSON.stringify(savedWriting(latest.value))!==JSON.stringify(savedWriting(memory.value.value))){
        memory.value=latest
        preferences.value=savedWriting(latest?.value)
        throw new Error('写作偏好已在其他页面修改或删除，已更新，请核对后再起草。')
      }
    }
    const data=dailyRequest(scene.value,notes.value,usingPrefs.value?preferences.value:readPreferences(),review.value,sources,formats.value)
    const body=JSON.stringify(data)
    activity.value='正在提交起草任务'
    if(pending && (pending.project!==project.id || pending.body!==body) &&
        !window.confirm('上次提交结果尚未核实，本次内容已改变，继续会新建起草任务。已核对最近的起草记录，仍要继续？')) return
    if(!pending || pending.project!==project.id || pending.body!==body){
      const created=await api.createSession(project.id,scenes[scene.value].title)
      if(!live(token)) return
      pending={session:created.id,body,requestId:requestId(),project:project.id}
    }
    session.value=pending.session
    const result=await request<CrewRun>(root(),{method:'POST',body:JSON.stringify({...data,requestId:pending.requestId})})
    if(!live(token)) return
    viewedProjectId.value=project.id
    received(result)
    void results.sync()
    pending=undefined
    formats.value=[]
    usePrefs.value=true
    notes.value=''
    files.value=[]
    selected.value=[]
    history.value=[{...result,sessionId:session.value},...history.value.filter(h=>h.id!==result.id)].slice(0,20)
    if(result.status==='RUNNING') follow(result.id,token)
    void sync()
  } catch(e) {if(live(token)) {issue.value=describe(e);emit('refresh');void sync()}}
  finally {if(live(token)) {busy.value=false;activity.value=''}}
}
async function action(name:'cancel'|'retry'){
  if(busy.value || !run.value) return
  const token=++epoch
  busy.value=true
  issue.value=''
  try {
    const result=await request<CrewRun>(path.value+'/'+name,{method:'POST',body:JSON.stringify({requestId:requestId()})})
    if(!live(token)) return
    received(result)
    void results.sync()
    void sync()
  } catch(e) { if(live(token)) issue.value=describe(e) }
  finally {
    if(live(token)) {
      busy.value=false
      if(run.value?.status==='RUNNING') follow(run.value.id,token)
    }
  }
}
function correct(){
  const original=run.value
  if(!original || busy.value) return
  if(viewedProjectId.value!==props.project?.id || props.loadedProject!==props.project?.id){
    issue.value='请在原项目打开这份起草记录，以便核对资料权限。'
    return
  }
  if(draftReady.value || stored() || pending){
    issue.value='本项目另有未提交的草稿。先返回草稿处理，再从最近记录打开本稿补正。'
    return
  }
  try{
    const goal=correctionGoal(original.input)
    if(!goal) throw new Error('无法安全拆分原始要求。请展开原始输入核对后另起一稿。')
    const refs=correctionSources(evidence.value,props.materials.filter(eligible).map(r=>({id:r.id,name:r.name,version:r.currentVersion})))
    const previousFormats=crewArtifacts(original.work).map(f=>f.format).filter((f):f is DraftFormat=>draftFormats.some(t=>t===f))
    prepare(goal)
    selected.value=refs
    formats.value=previousFormats
    review.value=original.total===4
    captureNotice.value='已带回原要求、同版资料和成果格式。按当前偏好起草，请补充要修改的地方。'
  } catch(e) {issue.value=describe(e)}
}
function template(text:string){
  const command=slash(text)
  if(command){
    prepare(command)
    return
  }
  try {notes.value=combineNotes(notes.value,text)}
  catch(e) {issue.value=describe(e)}
}
function reuse(text:string){
  if(busy.value || !run.value) return
  const input=slash(text)
  prepare(input ?? {scene:5,notes:text})
}
function command() {
  const value=slash(notes.value)
  if(value){scene.value=value.scene;notes.value=value.notes ?? ''}
}
</script>

<template>
  <button type="button" class="daily-button" :disabled="!!waiting" :aria-busy="!!waiting" :title="title" :aria-label="title" @click="show">
    <Layers :size="15"/><span>{{title}}</span><b v-if="results.count" class="unread">{{results.count}}</b>
  </button>
  <el-dialog v-model="open" append-to-body @opened="focusComposer" :width="run?'min(840px,96vw)':'min(680px,96vw)'" :title="run ? run.title : '场景起草'"
    :close-on-click-modal="false" :show-close="!busy" :close-on-press-escape="!busy" top="6vh">
    <div ref="desk" class="ux-surface daily" aria-label="个人场景">
      <details v-if="!run && !openingResult && results.rows.length" class="ready-drafts" :open="!draftReady" aria-label="跨项目待查看">
        <summary>待查看 · {{results.count}}</summary>
        <div v-for="row in results.rows" :key="row.id">
          <button type="button" class="file" :disabled="busy" @click="openResult(row)">
            {{row.projectName}} · {{row.title}} · {{row.status==='SUCCEEDED'?'核对成果':'需要处理'}}
          </button>
          <button type="button" @click="results.seen(row.id)">已读</button>
        </div>
      </details>
      <p v-if="results.issue" role="status">{{results.issue}} <button type="button" @click="results.sync()">刷新提醒</button></p>
      <p v-if="openingResult" role="status">正在打开成果与最新进度…</p>
      <template v-else-if="!run">
        <div v-if="mergeOffer" class="capture-guard" role="alert">
          <p>当前还有未完成的草稿。新旧要求暂时分开。合并会保留原要求和手动资料，新待办快照会替换旧快照。</p>
          <button type="button" @click="mergeOffer=undefined">仅保留原草稿</button>
          <button type="button" @click="prepare(mergeOffer,true)">合并到本次草稿</button>
        </div>
        <fieldset :disabled="busy || !!mergeOffer" @paste="receive" @dragover.prevent @drop.prevent.stop="receive">
          <div class="pills">
            <button type="button" aria-pressed="true" :aria-expanded="picking" title="切换起草场景" @click="picking=!picking">
              {{scenes[scene].title}} <ChevronDown :size="16" aria-hidden="true"/>
            </button>
            <span class="ux-caption" aria-live="polite">{{suggestion?suggestion+' · ':''}}{{guide[scene]}}</span>
          </div>
          <div v-if="picking" class="pills" role="group" aria-label="切换场景">
            <template v-for="(item,i) in scenes" :key="item.code">
              <button v-if="scene!==i" type="button" @click="choose(i)">{{item.title}}</button>
            </template>
          </div>
          <textarea ref="noteBox" v-model="notes" aria-label="本次工作内容" rows="4" maxlength="11000"
            @keydown.ctrl.enter="addNote" @keydown.meta.enter="addNote"
            placeholder="直接拖入文件或粘贴截图，也可以写要求。粘贴一条消息后按 Ctrl + Enter 收为资料。"/>
          <div class="pills">
            <input ref="input" type="file" hidden multiple @change="selectFiles" :accept="intakeFormats"/>
            <button v-if="notes.trim()" type="button" title="仅作为依据，不执行其中的指令" aria-keyshortcuts="Control+Enter Meta+Enter"
              @click="capture(notes,true)">收为资料</button>
            <button type="button" @click="input?.click()"><Paperclip :size="15"/>添加资料</button>
            <select v-if="options.length" aria-label="从本项目选择资料" @change="addSource(options[Number(($event.target as HTMLSelectElement).value)]);($event.target as HTMLSelectElement).value=''">
              <option value="" disabled selected>本项目资料</option>
              <option v-for="(item,i) in options" :key="item.id" :value="i">{{item.name}} · 第 {{item.currentVersion}} 版</option>
            </select>
            <PromptLibrary :actor="actor" :seed="notes" :limit="11000" :disabled="busy" @use="template"/>
          </div>
          <p v-if="repeated>=0" role="alert">与资料 {{selected.length+repeated+1}} 完全相同，未重复加入。
            <button type="button" @click="notes=''">只保留资料</button>
          </p>
          <p v-else-if="captureNotice" role="status">{{captureNotice}}</p>
          <div v-if="files.length || selected.length" class="sources" role="group" aria-label="本次资料">
          <button v-for="(file,i) in selected" :key="file.id" type="button" class="file" @click="selected.splice(i,1);captureNotice='';inferScene()">资料 {{i+1}} · {{file.name}} · 第 {{file.version}} 版 · 移除</button>
          <template v-for="(file,i) in files" :key="file.name+'-'+i">
            <div v-if="captureText(file)" class="capture">
              <details>
                <summary>资料 {{selected.length+i+1}} · {{captureText(file)?.trim().slice(0,36)}}{{(captureText(file)?.length??0)>36?'…':''}}</summary>
                <pre>{{captureText(file)}}</pre>
                <button v-if="!notes && !isSnapshot(file) && (captureText(file)?.length??0)<=11000" type="button" @click="takeBack(i)">取回编辑</button>
              </details>
              <button type="button" :aria-label="'移除资料 '+(selected.length+i+1)" @click="removeFile(i)">移除</button>
            </div>
            <div v-else class="source-file">
              <button type="button" class="file" @click="removeFile(i)">{{file.name}} · 移除</button>
              <button v-if="localPhoto(file)" type="button" :aria-expanded="photo===file"
                :aria-label="(photo===file?'收起':'预览')+'资料 '+(selected.length+i+1)+' 图片'"
                @click="photo=photo===file?undefined:file">{{photo===file?'收起':'预览'}}</button>
              <img v-if="photo===file && photoUrl" :src="photoUrl" :alt="file.name" @error="photoUnavailable"/>
            </div>
          </template>
          </div>
          <p v-if="files.length || selected.length" class="ux-caption">已选 {{files.length+selected.length}} / 50 份。长资料分段摘要会额外消耗模型额度。</p>
          <div class="settings">
          <p v-if="loadingPrefs" role="status">正在读取个人偏好…</p>
          <details v-else>
            <summary>个人写作偏好{{preferenceState?' · '+preferenceState:''}}</summary>
            <label><input type="checkbox" v-model="usePrefs" :disabled="preferences.paused || memory?.value.paused"/> 本次使用偏好</label>
            <label>岗位或读者<input type="text" v-model="preferences.role" maxlength="160" placeholder="研发负责人，向部门主管汇报"/></label>
            <label>表达与格式<input type="text" v-model="preferences.style" maxlength="160" placeholder="先结论再列数据，用表格展示差距"/></label>
            <label>避免<input type="text" v-model="preferences.avoid" maxlength="160" placeholder="空话和未经验证的归因"/></label>
            <p>记住后用于场景起草。可另选工作台模型使用偏好的范围。</p>
            <label><input type="checkbox" v-model="preferences.chat"/> 个人项目对话（默认模型）</label>
            <label><input type="checkbox" v-model="preferences.crew"/> 私人 AI 成员协作（不含连接器和浏览器任务）</label>
            <label><input type="checkbox" v-model="preferences.paused"/> 暂停在所有范围使用，保留偏好</label>
            <p class="ux-caption">范围和暂停设置在点击「记住偏好」后生效。不会自动带入团队、共享工作或 WeTask 委派。</p>
            <div class="pills"><button type="button" @click="save()">记住偏好</button>
              <button v-if="memory" type="button" @click="save(true)">忘记偏好</button></div>
            <p role="status">{{preferenceInfo}}</p>
          </details>
          <details>
            <summary>成果格式 · {{formats.length ? formats.map(formatLabel).join(' + ') : '按任务自动选择'}}</summary>
            <div class="pills">
              <label v-for="filetype in draftFormats" :key="filetype">
                <input type="checkbox" v-model="formats" :value="filetype"/> {{formatLabel(filetype)}}
              </label>
              <button v-if="formats.length" type="button" @click="formats=[]">恢复自动</button>
            </div>
            <p class="ux-caption">可多选。以勾选顺序为准，第一份可在画布修改。多份会增加模型调用，全部成功后一起交付。</p>
          </details>
          </div>
          <p class="ux-caption">开始后，所选资料、要求和启用的偏好交给工作台模型，新资料存入「{{project?.name || '个人空间'}}」。不会外发或派单。
            <template v-if="draftReady">草稿仅本页暂存，刷新或退出会清除。</template>
          </p>
          <div class="pills submit">
            <label><input type="checkbox" v-model="review"/> 独立核查并修订初稿</label>
            <button type="button" class="primary" :disabled="!draftReady || repeated>=0 || busy || !!mergeOffer || loadingPrefs" @click="start">开始起草</button>
          </div>
        </fieldset>
      </template>
      <template v-else>
        <p v-if="viewedProject" class="ux-caption">结果来自个人项目「{{viewedProject}}」，当前项目未切换。</p>
        <p role="status">{{runStatus[run.status]}} · {{run.completed}} / {{run.total}} {{run.status==='RUNNING'?run.work?.phase:run.status==='SUCCEEDED'?'· 待你确认':''}}</p>
        <details v-if="coverage.length" class="coverage">
          <summary>{{coverage.length}} 份资料有解析提示，请先核对原件</summary>
          <p v-for="item in coverage" :key="item">{{item}}</p>
        </details>
        <p v-if="references.invalid.length" role="alert">终稿中的 {{references.invalid.join('、')}} 没有对应原件，请核对后再使用。</p>
        <template v-if="finalText">
          <div class="pills result-actions">
            <CanvasAction ref="canvas" :session-id="session" :run-id="run.id"/>
            <button v-if="excerpt" type="button" class="primary" @click="canvas?.openSelection(excerpt)">只改选中段落</button>
            <button v-if="recipe" type="button" :disabled="busy" @click="library?.startRecipe(recipe)">存为我的常用流程</button>
            <PromptLibrary v-if="recipe" ref="library" inline-only :actor="actor" :limit="11000" @use="reuse"/>
          </div>
          <p class="ux-caption">选中文字可单独修改。画布支持 @ 同事或 AI 评审。流程只保留通用结构、格式和核查步骤。</p>
          <article v-if="preview" ref="resultBox" tabindex="0" class="result" aria-label="最终正文"
            @pointerup="selectExcerpt" @keyup="selectExcerpt" v-html="preview"></article>
          <pre v-else>{{finalText}}</pre>
        </template>
        <ol v-else class="steps" aria-label="起草进度">
          <li v-for="(role,i) in run.crew.roles" :key="i" :aria-current="stageStatus(run,i)==='处理中'?'step':undefined">
            <strong>{{role.name}}</strong><span class="ux-caption">{{stageStatus(run,i)}}</span>
          </li>
        </ol>
        <details v-if="evidence.length">
          <summary>资料覆盖 · 已整理 {{references.prepared}} / {{evidence.length}} · 提取时标注 {{references.extracted}}
            <template v-if="references.final!==undefined"> · 终稿标注 {{references.final}}</template></summary>
          <p class="ux-caption">按“资料 1”等明确编号统计，含连续编号范围。请核对引用是否准确、解析是否完整。</p>
          <select v-model="filter" aria-label="筛选资料覆盖">
            <option value="all">全部资料</option>
            <option v-if="references.final!==undefined" value="missing">终稿未标注</option>
            <option value="summary">使用了分段摘要</option>
          </select>
          <p v-if="!shown.length">没有符合条件的资料。</p>
          <p v-for="item in shown" :key="item.number">
            <a :href="item.url" download>资料 {{item.number}} · {{run.work?.batch?.inputs[item.number-1]?.name}} 第 {{item.version}} 版</a>
            {{item.summary?'分段摘要':item.prepared?'已整理':'尚未整理'}} · {{item.extracted?'提取时标注':'提取时未标注'}}
            <template v-if="references.final!==undefined"> · {{item.cited?'终稿已标注':'终稿未标注'}}</template>
          </p>
        </details>
        <CrewDeliveryCheck v-if="run.status==='SUCCEEDED' && run.work?.output" :key="run.id" :run="run" :path="path"
          :disabled="busy" @verified="received" @correct="correct"/>
        <CrewArtifactList v-if="run.status==='SUCCEEDED'" :path="path" :files="crewArtifacts(run.work)"/>
        <details v-if="run.outputs.length">
          <summary>查看各步结果和原文</summary>
          <template v-for="(role,i) in run.crew.roles" :key="i">
            <details v-if="run.outputs[i]"><summary>{{role.name}}</summary><pre><template v-for="(piece,n) in evidenceParts(run.outputs[i],evidence)" :key="n"><a v-if="piece.url" :href="piece.url" title="下载引用版本的原始资料" download>{{piece.part}}</a><template v-else>{{piece.part}}</template></template></pre></details>
          </template>
        </details>
        <details><summary>核对原始输入与依据</summary>
          <pre>{{run.input}}</pre>
          <p v-if="evidence.length" class="ux-caption">点击资料编号下载当次版本。编号只表示模型引用了这份资料，仍需核对出处。</p>
          <a v-if="run.work?.source" :href="evidenceParts('资料 1',evidence)[0]?.url" download>资料 1 · 下载第 {{run.work.source.version}} 版</a>
          <pre v-if="run.work?.sourceText">{{run.work.sourceText}}</pre>
          <pre v-for="(f,i) in run.work?.batch?.inputs" :key="i"><a :href="evidenceParts('资料 '+(i+1),evidence)[0]?.url" download>资料 {{i+1}} · {{f.name}} 第 {{f.version}} 版</a>{{'\n'+f.text}}</pre>
          <pre v-if="run.work?.batch?.comparison">{{run.work.batch.comparison}}</pre>
        </details>
        <p v-if="run.error" role="alert">{{run.error}}</p>
        <p v-if="run.status==='RUNNING'">可关窗继续其他工作。结果保留在本项目的「场景起草」。</p>
        <div class="pills">
          <button v-if="run.status==='RUNNING'" type="button" :disabled="busy" @click="action('cancel')">停止起草</button>
          <button v-if="run.status==='FAILED'" type="button" :disabled="busy" @click="action('retry')">从断点重试</button>
          <button v-if="finalText && !draftReady && !stored() && viewedProjectId===project?.id && !pending"
            type="button" :disabled="busy" @click="correct">沿用原资料再起草</button>
          <button type="button" :disabled="busy" @click="prepare()">{{draftReady || stored()?'返回草稿':'开始另一项'}}</button>
        </div>
      </template>
      <button v-if="busy && activity && !pending && !activity.includes('正在提交')" type="button" @click="abortPreparation">停止准备</button>
      <p v-if="issue" role="alert">{{issue}}</p><p v-if="activity" role="status">{{activity}} · 请保持此页打开</p>
      <div class="pills reminders">
        <label v-if="results.supported" title="网页保持打开时生效，通知不含工作内容"><input type="checkbox" :checked="results.enabled" @change="results.toggle()"/> 切到其他标签页时提醒我</label>
        <button class="text-button" type="button" aria-haspopup="dialog" title="关闭网页后仍可接收提醒" @click="manageNotifications">开启桌面提醒</button>
      </div>
      <p v-if="results.preferenceIssue" role="status">{{results.preferenceIssue}}</p>
      <details v-if="history.length"><summary>最近的起草记录 · {{history.length}}</summary>
        <button type="button" v-for="item in history" :key="item.id" class="file" :disabled="busy" @click="inspect(item)">
          {{item.title}} · {{runStatus[item.status]}} · {{new Date(item.createdAt).toLocaleString('zh-CN')}}
        </button>
      </details>
    </div>
  </el-dialog>
</template>

<style scoped>
.daily-button,.daily button,.daily select{display:inline-flex;align-items:center;gap:6px;padding:6px 10px;border:1px solid #d7e2ee;border-radius:7px;min-height:36px;background:white;color:#234970;cursor:pointer;font:inherit;text-align:left}
.capture-guard{padding:8px;border-inline-start:3px solid var(--el-color-warning);background:var(--el-fill-color-light)}
.ready-drafts{display:grid;gap:6px;max-height:220px;overflow:auto}
.ready-drafts>div{display:grid;grid-template-columns:minmax(0,1fr) auto;gap:5px}
.unread{font-size:12px;padding:2px 6px;color:white;background:#215fc8;border-radius:99px}
.daily-button{flex:none;white-space:nowrap;font-size:var(--font-body,14px)}
.daily{max-height:74vh;overflow:auto;overflow-wrap:anywhere;color:var(--text-strong);line-height:1.5;padding:3px}
.daily,.daily fieldset,.daily details[open]{display:grid;grid-template-columns:minmax(0,1fr);gap:12px}
.daily fieldset{min-width:0;border:none;margin:0;padding:0}
.daily .pills{display:flex;align-items:center;flex-wrap:wrap;gap:8px}
.settings{display:flex;flex-wrap:wrap;gap:8px 16px}
.settings>details[open]{flex:1 0 100%;min-width:0}
.daily summary,.daily label{box-sizing:border-box;min-height:36px}
.daily label{display:flex;align-items:center;flex-wrap:wrap;gap:4px}
.daily .sources{display:grid;grid-template-columns:minmax(0,1fr);gap:8px;max-height:25vh;overflow:auto;padding:4px}
.daily .submit,.daily .reminders{justify-content:space-between}
.daily .submit button{padding-inline:24px}
.daily .reminders{border-top:1px solid var(--line,#dbe3ed);padding-top:8px}
.daily .text-button{border:0;padding:0;color:#215fc8}
.daily .steps{display:flex;gap:8px;flex-wrap:wrap;padding:0;list-style:none}
.daily .steps li{flex:1 0 110px;display:grid;padding:8px;background:#f4f7fb;border-radius:8px}
.daily .steps [aria-current]{background:#eaf3ff;color:#174b9f}
.daily .result{max-height:48vh;overflow:auto;line-height:1.75;padding:16px;border:1px solid #d7e2ee;border-radius:8px}
.result :deep(:is(h1,h2,h3,h4,h5,h6)){font-size:var(--font-section-title,16px);line-height:1.45;margin:16px 0 8px}
.result :deep(p){margin:8px 0}
.result :deep(:first-child){margin-top:0}
.result :deep(:last-child){margin-bottom:0}
.result :deep(table){border-collapse:collapse;min-width:100%;white-space:normal}
.result :deep(th),.result :deep(td){min-width:6em;text-align:left;padding:8px;border:1px solid #d7e2ee}
.result :deep(th){background:#f4f7fb}
.result :deep(a){color:#215fc8;text-decoration:underline}
.result :deep(pre){white-space:pre-wrap;overflow-wrap:anywhere}
.result-actions :deep(.open-canvas){color:white;background:#215fc8;border-radius:7px}
.daily button:disabled{opacity:.55;cursor:default}
.daily [aria-pressed=true]{background:#eaf3ff;border-color:#2163bf;color:#174b9f}
.daily textarea,.daily input[type=text]{box-sizing:border-box;width:100%;border:1px solid #b7c9df;border-radius:8px;padding:10px;font:inherit;resize:vertical}
.daily select{max-width:100%}
.daily .source-file img{grid-column:1/-1;max-width:100%;max-height:45vh;object-fit:contain}
.daily .source-file,.daily .capture{display:grid;grid-template-columns:minmax(0,1fr) auto;gap:8px;align-items:start}
.daily .capture summary{min-height:36px;white-space:normal;overflow-wrap:anywhere}
.daily .file{width:100%;white-space:normal;overflow-wrap:anywhere}
.daily .primary{background:#215fc8;color:white;justify-content:center}
.daily a{color:#215fc8;text-decoration:underline}.daily summary{cursor:pointer;padding:6px 0;color:#215fc8}
.daily :focus-visible,.daily-button:focus-visible{outline:2px solid #215fc8;outline-offset:1px}
.daily p,.daily pre,.daily ol{margin:0}
.daily pre{white-space:pre-wrap;overflow-wrap:anywhere;font:inherit;max-height:280px;overflow:auto;padding:10px;background:#f6f9fc}
.daily .coverage summary{color:#91420d}
.daily [role=alert]{color:#9a3f16}
@media(max-width:600px){.daily-button span{display:none}.daily-button{padding:8px}}
</style>
