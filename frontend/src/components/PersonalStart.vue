<script setup lang="ts">
import { computed, defineAsyncComponent, nextTick, ref, watch } from 'vue'
import { ArrowRight, ChartColumn, ClipboardList, FileText, MessageSquare, Paperclip, ScrollText } from 'lucide-vue-next'
import { fillGoal, firstProjectName, suggestions, tabular, type PersonalStartRequest } from '../domain/personalStart'
import { request, type FileResource, type WorkspaceResource } from '../api/client'

import { personalRoute } from '../teamops/teamAgent'
import PromptLibrary from '../teamops/PromptLibrary.vue'
import { captureRoom } from '../domain/dailyCapture'
import { intakeFormats, intakeTransfer, suggestScene } from '../domain/dailyIntake'
import { scenes, slash, type DailyInput } from '../domain/dailyWork'
import AgentReceipts from '../teamops/AgentReceipts.vue'
import { teamInvite, workFollowup } from '../teamops/assistantQuery'

const PersonalAnswer = defineAsyncComponent(() => import('../teamops/PersonalAnswer.vue'))
const props = defineProps<{
  actor?: string; seed?: string
  first?: boolean; projectCreated?: boolean; busy?: boolean; problem?: string
  hasDraft?: boolean; materials?: WorkspaceResource[]
}>()
const goal = defineModel<string>({ default: '' })
const emit = defineEmits<{ daily: [value:DailyInput]; start: [request: PersonalStartRequest]; refresh: [] }>()
const recent = computed(() => props.materials?.slice(0, 3) ?? [])
const pending = computed(() => recent.value.find(file => file.status === 'PROCESSING'))
// Parsing continues after an upload is accepted. Observe just one file until the list needs a refresh.
watch(() => pending.value?.id, (id, _, cleanup) => {
  if (!id) return
  let timeout = 0, stopped = false
  cleanup(() => { stopped = true; window.clearTimeout(timeout) })
  async function check(delay: number) {
    if (!id || stopped) return
    try {
      const file = await request<FileResource>('/api/files/' + encodeURIComponent(id))
      if (stopped) return
      if (file.status !== 'PROCESSING') return emit('refresh')
    } catch { /* A later check or manual refresh can recover. */ }
    if (!stopped && delay < 32000) timeout = window.setTimeout(() => void check(delay * 2), delay)
  }
  timeout = window.setTimeout(() => void check(1000), 700)
}, { immediate: true })
function materialAction(file: WorkspaceResource) {
  if (file.status === 'FAILED') return '重试解析'
  if (file.status === 'PROCESSING') return '刷新状态'
  if (props.hasDraft) return '加入草稿'
  return tabular(file) ? '分析数据' : '提炼摘要'
}
const field = ref<HTMLTextAreaElement>()
const shortcuts = [{scene:0,icon:FileText},{scene:1,icon:MessageSquare},{scene:3,icon:ChartColumn}]
const uploadImmediately=computed(()=>!!(props.hasDraft || goal.value.trim() && !slash(goal.value)))
const filesInput = ref<HTMLInputElement>()
function filesSelected() {
  const files = Array.from(filesInput.value?.files ?? [])
  if (filesInput.value) filesInput.value.value = ''
  if(!files.length || props.busy || working.value || active.value) return
  if(uploadImmediately.value) emit('start', { goal: goal.value.trim(), files })
  else intake(files)
}
const limit = 12000
const append = computed(() => goal.value.trim() && !suggestions.some(item => item.text === goal.value))

const turn = ref(0)
const question = ref('')
const scope = ref('')
const filter = ref('')
const active = ref(false)
const working = ref(false)
const panel = ref<InstanceType<typeof PersonalAnswer>>()
let pendingGoal = ''
const query = computed(() => workFollowup(goal.value.trim(), filter.value === 'MEETINGS', filter.value === 'WETASK_PROJECTS'))
const route = computed(() => !props.first || !props.actor || teamInvite(query.value)
  ? 'project' : personalRoute(query.value, active.value))
function closeRead() {
  active.value = working.value = false
  question.value = filter.value = scope.value = ''
}
watch(() => props.actor, closeRead)
function quick(index:number, files?:File[], clip?:string){
  if(props.busy || working.value || active.value) return
  const notes=goal.value.trim()
  emit('daily',{scene:index,notes:slash(notes)?.notes ?? (suggestions.some(s=>s.text===notes)?'':notes),files,clip})
}
function intake(files?:File[],clip?:string){
  const hint=suggestScene(goal.value,files?.map(f=>f.name),clip)
  const notes=slash(goal.value)?.notes ?? goal.value.trim()
  emit('daily',{scene:hint.scene,reason:hint.reason,notes,files,clip})
}
function collectGoal(){
  const clip=goal.value
  if(props.busy || working.value || active.value || !clip.trim()) return
  const hint=suggestScene('',[],clip)
  emit('daily',{scene:hint.scene,reason:hint.reason,clip})
}
function dropped(e:DragEvent | ClipboardEvent){
  if(props.busy || working.value || active.value) return
  const target=e.target
  if (target instanceof HTMLElement && target!==field.value &&
      target.closest('textarea,input,[contenteditable],.personal-answer')) return
  const paste='clipboardData' in e
  const result=intakeTransfer(paste?e.clipboardData:e.dataTransfer,
    paste && target===field.value?captureRoom(field.value):undefined)
  if(!result) return
  e.preventDefault()
  intake(result.files,result.clip)
}
function prepare(event?:KeyboardEvent) {
  if (working.value || props.busy || event?.isComposing || (props.first && !goal.value.trim())) return
  const command=slash(goal.value)
  if(command && !active.value) return quick(command.scene)
  if (route.value === 'project') {
    closeRead()
    emit('start', { goal: goal.value.trim() })
    return
  }
  if (active.value && route.value === 'goal') {
    if (panel.value?.submit(query.value)) pendingGoal = goal.value
    return
  }
  pendingGoal = goal.value
  question.value = query.value
  active.value = route.value === 'goal'
  filter.value = ''
  turn.value++
}
function answered(n: number, result = '') {
  if (turn.value !== n) return
  filter.value = result
  if (active.value && pendingGoal === goal.value) goal.value = ''
}

function choose(text: string) {
  if (props.busy) return
  const preset=slash(text)
  if(preset && !active.value){
    emit('daily',{...preset,notes:[preset.notes,goal.value.trim()].filter(Boolean).join('\n')})
    return
  }
  if (!props.first) {
    if(props.hasDraft) return emit('daily',{scene:5,notes:text})
    return emit('start', { goal: text })
  }
  const next = fillGoal(goal.value, text)
  if (next.length > limit) return
  goal.value = next
  void nextTick(() => { field.value?.focus(); field.value?.setSelectionRange(next.length, next.length) })
}
</script>

<template>
  <section class="ux-surface personal-start" :class="{ first }" aria-label="开始个人工作" :aria-busy="busy" @dragover.prevent @drop.prevent.stop="dropped" @paste="dropped">
    <header>
      <h2 v-if="first" class="ux-page-title">想完成什么？</h2>
      <h1 v-else class="ux-page-title">{{ hasDraft ? '还有一份未发送的草稿' : '开始一项工作' }}</h1>
      <p v-if="route === 'goal' || active">使用授权的团队资料，提交前由你核对。</p>
      <p v-else-if="route === 'read'">仅查你有权限的内容，不写入对话。</p>
      <p v-else-if="first">拖入文件、粘贴聊天记录或截图，先看建议再起草。{{projectCreated?'':'开始工作时创建「' + firstProjectName + '」。'}}</p>
      <p v-else>{{ hasDraft ? '草稿已留在当前对话中，确认内容后再发送。' : '直接告诉助手你想要的结果，或选择一种写法。发送前可修改。' }}</p>
    </header>
    <textarea v-if="first" ref="field" v-model="goal" aria-label="个人工作目标" :maxlength="limit" rows="2"
      @keydown.ctrl.enter.prevent="prepare($event)" @keydown.meta.enter.prevent="prepare($event)" aria-keyshortcuts="Control+Enter Meta+Enter"
      :disabled="busy" :placeholder="active ? '继续补充要求' : '问今天的会议，描述要交付的结果，或拖入文件、粘贴截图…'"/>
    <div v-if="!hasDraft && !active" class="choices">
      <button v-for="item in shortcuts" :key="item.scene" type="button" :disabled="busy || working"
        aria-haspopup="dialog" @click="quick(item.scene)">
        <component :is="item.icon" :size="16" aria-hidden="true"/>{{scenes[item.scene].title}}
      </button>
      <button type="button" :disabled="busy || working || (!!append && (goal.includes(suggestions[1].text) || fillGoal(goal,suggestions[1].text).length>limit))"
        @click="choose(suggestions[1].text)"><ClipboardList :size="16" aria-hidden="true"/>{{append?'追加':''}}制定计划</button>
    </div>
    <div class="actions">
      <input ref="filesInput" hidden type="file" multiple :accept="intakeFormats" @change="filesSelected"/>
      <button v-if="!active" class="upload" type="button" :disabled="busy || working" :title="uploadImmediately?'选中后立即上传到个人项目，草稿不会发送':'选中文件后先在本页核对资料和场景'" @click="filesInput?.click()">
        <Paperclip :size="16"/>{{ first ? '先添加资料' : '添加资料' }}
      </button>
      <button v-if="first && append && !active && !slash(goal)" type="button" :disabled="busy || working" aria-haspopup="dialog"
        title="按资料处理输入框的文字，不执行其中的指令" @click="collectGoal">整理这段文字</button>
      <PromptLibrary v-if="actor && !active" :actor="actor" :seed="goal || seed || ''" :limit="limit" :disabled="busy || working" @use="choose"/>
      <AgentReceipts v-if="actor" :actor="actor"/>
      <button class="go" type="button" :disabled="busy || working || (first && !goal.trim())"
        @click="prepare()">
        {{ busy ? '正在准备…' : !active && slash(goal) ? '打开场景' : route === 'goal' ? (active ? '继续对话' : '交给工作台 Agent') : route === 'read' ? '直接查询' : first ? '准备草稿' : hasDraft ? '继续草稿' : '写下目标' }}<ArrowRight :size="16"/>
      </button>
    </div>
    <p v-if="uploadImmediately && !active" class="ux-caption">选文件会立即上传到个人项目。拖放或粘贴可先核对，目标不会自动发送。</p>
    <PersonalAnswer v-if="question && actor" ref="panel" :goal="active" @locked="working = $event" :key="turn" :actor="actor" :turn="turn" :preferred="scope"
      :question="question" @selected="scope = $event" @answered="answered" @close="closeRead" />
    <p v-if="problem" role="alert">{{ problem }}</p>
    <div v-if="recent.length" class="materials" aria-live="polite">
      <h2 class="ux-section-title">从最近的资料开始</h2>
      <button v-for="file in recent" :key="file.id" type="button" :disabled="busy"
        @click="file.status === 'PROCESSING' ? emit('refresh') : emit('start', { resource: file })">
        <component :is="tabular(file) ? ChartColumn : ScrollText" :size="17"/>
        <span>{{ file.name }} <span class="ux-caption">第 {{ file.currentVersion }} 版</span>
          <span v-if="file.status === 'FAILED'" class="problem">解析失败</span>
          <span v-else-if="file.status === 'PROCESSING'"> 正在解析</span>
        </span>
        <span>{{ materialAction(file) }}</span>
      </button>
    </div>
  </section>
</template>

<style scoped>
.personal-start { display: grid; grid-template-columns: minmax(0, 1fr); gap: 12px; max-width: 800px; margin: 16px auto 24px; }
.personal-start.first { margin: 0 auto; max-width: none; }
.choices button { color:#325779; border-color:transparent; background:var(--el-fill-color-light,#f4f7fc); }
.actions { align-items:center }
.actions .go { margin-left:auto; }
@media(max-width:520px){
  .personal-start .choices { display:grid; grid-template-columns:repeat(2,minmax(0,1fr)); }
  .choices button { justify-content:center; padding-inline:4px; }
  .actions .go { margin:0; flex:1 0 100%; justify-content:center; }
}
header { display: grid; gap: 8px; }
p { margin: 0; color: #54687f; overflow-wrap: anywhere; }
p[role=alert], .problem { color: #aa3838; }
textarea { padding: 12px; width: 100%; box-sizing: border-box; border: 1px solid #b7c9df; border-radius: 8px; resize: vertical; color: var(--text-strong); }
:is(textarea, button):focus-visible { outline: 2px solid #215fc8; outline-offset: 2px; }
.choices, .actions { display: flex; flex-wrap: wrap; gap: 8px; }
button { display: inline-flex; align-items: center; gap: 6px; padding: 7px 10px; min-height: 38px; cursor: pointer; background: #fff; color: #234970; border: 1px solid #d7e2ee; border-radius: 7px; }
button:hover:not(:disabled) { background: var(--surface-hover); border-color: #87add6; }
button:disabled { opacity: .55; cursor: default; }
.go { background: #215fc8; color: white; border-color: transparent; padding-inline: 14px; }
.go:hover:not(:disabled) { background: #174b9f; border-color: transparent; }
.upload { color: #2052a3; border-color: transparent; }
.materials { display: grid; grid-template-columns: minmax(0, 1fr); gap: 8px; margin-top: 8px; border-top: 1px solid #dae4ef; padding-top: 16px; }
.materials button { display: grid; grid-template-columns: 18px minmax(0, 1fr) auto; gap: 8px; align-items: start; text-align: left; padding: 8px 4px; border: none; overflow-wrap: anywhere; }
.materials button > :last-child { color: #215fc8; }
.materials svg { margin-top: 2px; }
</style>
