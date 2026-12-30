<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { get } from './api'
import { dateTime } from './labels'
import { activeGuides, guideRows, markKey, readMarks, type Guide, type GuideList } from './taskGuide'
import type { Task } from './types'

const props=defineProps<{actor:string; tenant:string; task:Task; revision:number}>()
const list=ref<Guide[]>([])
const selected=ref('')
const current=computed(()=>list.value.find(g=>g.id===selected.value) ?? list.value[0])
const rows=computed(()=>current.value ? guideRows(current.value.content) : [])
const marks=ref<number[]>([])
const marksKey=computed(()=>current.value ? markKey(props,current.value) : '')
const volatile=ref(false)
const stale=ref(false)
const unavailable=ref(false)
const failed=ref(false)
const busy=ref(false)
const open=ref(false)
let ticket=0, timer=0, checked=0

watch(marksKey,key=>{
  marks.value=[]
  volatile.value=false
  if (key) try {
    marks.value=readMarks(sessionStorage.getItem(key),rows.value.length)
  } catch { volatile.value=true }
})

function update(next:number[]) {
  if (!current.value || busy.value) return
  if (Date.parse(current.value.expiresAt)<=Date.now()) { void refresh(); return }
  marks.value=next
  try {
    if (next.length) sessionStorage.setItem(marksKey.value,JSON.stringify(next))
    else sessionStorage.removeItem(marksKey.value)
    volatile.value=false
  } catch {
    try { sessionStorage.removeItem(marksKey.value) } catch { /* private storage disabled */ }
    volatile.value=true
  }
}

function toggle(index:number) {
  update(marks.value.includes(index) ? marks.value.filter(i=>i!==index) : [...marks.value,index])
}

async function refresh() {
  const mine=++ticket
  const {id,version,projectId}=props.task
  const prior=current.value?.id
  busy.value=true
  try {
    const result=await get<GuideList>(props.tenant,'/playbooks/for-task',{taskId:id,version})
    if (ticket!==mine) return
    failed.value=false
    checked=Date.now()
    const next=activeGuides(result.items,projectId,checked)
    // Never silently present a replacement edition as the one the user checked.
    if (open.value && prior && !next.some(g=>g.id===prior)) {
      open.value=false
      unavailable.value=true
    }
    list.value=next
    selected.value=next.some(g=>g.id===prior) ? prior! : next[0]?.id ?? ''
    window.clearTimeout(timer)
    if (next.length) {
      const remaining=Math.min(...next.map(g=>Date.parse(g.expiresAt)))-checked
      timer=window.setTimeout(()=>{
        list.value=activeGuides(list.value,projectId)
        if (open.value && !list.value.some(g=>g.id===selected.value)) {
          open.value=false
          unavailable.value=true
        }
        void refresh()
      },Math.min(remaining+1,2_000_000_000))
    }
  } catch (e) {
    if (mine!==ticket) return
    window.clearTimeout(timer)
    list.value=[]
    open.value=false
    failed.value=true
    stale.value=[401,403,404,409].includes((e as {status?:number}).status ?? 0)
  } finally { if (mine===ticket) busy.value=false }
}

function visibility() { if (!document.hidden) void refresh() }
function expand(event:Event) {
  open.value=(event.target as HTMLDetailsElement).open
  if (open.value) {
    unavailable.value=false
    if (!busy.value && Date.now()-checked>5000) void refresh()
  }
}
watch([()=>props.tenant,()=>props.actor,()=>props.task.id,()=>props.task.version,()=>props.task.projectId],()=>{
  window.clearTimeout(timer)
  list.value=[]
  selected.value=''
  open.value=unavailable.value=false
  void refresh()
},{immediate:true})
watch(()=>props.revision,()=>void refresh())
document.addEventListener('visibilitychange',visibility)
onBeforeUnmount(()=>{
  ticket++
  window.clearTimeout(timer)
  document.removeEventListener('visibilitychange',visibility)
})
</script>
<template>
  <p v-if="failed" class="tf-meta" role="status">
    {{ stale?'任务或权限已变化，原方法已隐藏。':'项目方法暂时无法读取。' }}
    <button class="tf-link" type="button" :disabled="busy" @click="refresh">重新读取方法</button>
  </p>
  <p v-else-if="unavailable" class="tf-meta" role="status">上次核对的方法已失效或不再匹配，已停止沿用。</p>
  <details v-if="current" class="guide" :open="open" @toggle="expand">
    <summary>{{ current.original?'任务原用方法':'相似任务做法' }} · {{ current.content.title }} · 第 {{ current.version }} 版
      <span v-if="marks.length">（已勾 {{ marks.length }}/{{ rows.length }}）</span>
    </summary>
    <section v-if="open" class="body" aria-label="项目方法核对清单" :aria-busy="busy">
      <label v-if="list.length>1" class="tf-field">可参考的方法
        <select v-model="selected" :disabled="busy">
          <option v-for="(g,i) in list" :key="g.id" :value="g.id">{{i+1}}. {{g.content.title}} · 第 {{g.version}} 版</option>
        </select>
      </label>
      <p class="ux-caption">本项目已发布 · 有效至 {{ dateTime(current.expiresAt) }}</p>
      <p>{{ current.content.scenario }}</p>
      <p v-if="current.content.pitfalls" class="tf-alert">注意 · {{ current.content.pitfalls }}</p>
      <p class="ux-caption">以本任务验收标准为准。勾选不更新进度，仅在当前标签页和任务版本内保留。</p>
      <label v-for="(row,i) in rows" :key="current.id+'/'+i" class="step">
        <input type="checkbox" :disabled="busy" :checked="marks.includes(i)" @change="toggle(i)">
        <span><strong>{{ row.kind }}</strong>　{{ row.text }}</span>
      </label>
      <div class="tf-row tf-between">
        <span role="status">{{ busy?'正在核对方法版本…':'已勾选 '+marks.length+' / '+rows.length }}</span>
        <button v-if="marks.length" type="button" class="tf-link" :disabled="busy" @click="update([])">清空勾选</button>
      </div>
      <p v-if="volatile" class="tf-alert" role="status">浏览器无法暂存，勾选仅本次打开有效。</p>
      <p v-if="task.owner===actor" class="ux-caption">委派 AI 时需另选「带上项目依据」。只以脱敏预览为准，勾选记录不会随任务发送。</p>
    </section>
  </details>
</template>
<style scoped>
.guide,.body,.step,.step span { min-width:0; overflow-wrap:anywhere }
.guide summary { min-height:36px; cursor:pointer; color:var(--text-strong); padding:7px 0 }
.body { display:grid; grid-template-columns:minmax(0,1fr); gap:8px; padding:16px; background:#f5f8fc; border-radius:8px }
.step { display:flex; align-items:flex-start; gap:8px; min-height:36px; cursor:pointer }
.step input { flex:none; margin-top:4px; accent-color:#215fc8 }
.body p,.step span { white-space:pre-wrap }
.body select { max-width:100%; min-width:0; min-height:36px; font:inherit }
</style>
