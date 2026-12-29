<script setup lang="ts">
import AgentConversation from './AgentConversation.vue'
import { hideInvitation } from './meetingOperation'
import { desktopManagerKey } from './desktopScopes'
import { inject, nextTick, onBeforeUnmount, onMounted, ref, shallowRef } from 'vue'
import { get, post } from './api'
import EmployeeEnrollment from './EmployeeEnrollment.vue'
import { meetingLookup, myWeTaskLookup, teamInvite } from './assistantQuery'
import type { Brief, Tenant, Directory } from './types'
import ProjectAnswer from './ProjectAnswer.vue'
import MeetingAnswer from './MeetingAnswer.vue'
import WeTaskInbox from './WeTaskInbox.vue'
import { usePersonalWeTask } from './usePersonalWeTask'

const props = defineProps<{ actor: string; turn: number; question: string; preferred: string; projectId?: string; goal?: boolean }>()
const emit = defineEmits<{ close: []; locked: [value:boolean]; answered: [turn: number, filter?: string]; selected: [tenant: string]; updated: [] }>()
const agent = ref<InstanceType<typeof AgentConversation>>()
const workspace = shallowRef<Directory>()
const scope = { mine:'true' }
const locked = ref(false)
function lock(value:boolean) {
  locked.value = value
  emit('locked',value)
  emit('updated')
}
function submit(text:string) {
  if (!agent.value || locked.value || busy.value) return false
  agent.value.submit(text)
  void nextTick(() => { if (!closed) emit('answered', props.turn) })
  return true
}
defineExpose({ submit })
const enrollment = shallowRef<Directory>()
const seed = props.goal ? '' : teamInvite(props.question)
const info = ref('')
function closeForm(saved: boolean) {
  enrollment.value = undefined
  info.value = saved ? '已加入选定团队。' : '已取消添加。'
  if (saved) emit('answered',props.turn)
}
const teams = shallowRef<Tenant[]>([])
const tenant = ref('')
const answer = shallowRef<Brief>()
const { data, page, reviewOnly, failed, loading, load } = usePersonalWeTask(() =>
  answer.value?.filter === 'WETASK' && myWeTaskLookup(props.question) ? tenant.value : undefined)
const issue = ref('')
const busy = ref(true)
let closed = false
let sequence = 0
onBeforeUnmount(() => { closed = true; sequence++; lock(false) })

async function ask() {
  const turn = ++sequence
  answer.value = undefined
  enrollment.value = undefined
  info.value = ''
  issue.value = ''
  if (!tenant.value) return
  emit('selected',tenant.value)
  busy.value = true
  try {
    if (props.goal) {
      const data = await get<Directory>(tenant.value,'/directory')
      if (closed || turn !== sequence) return
      workspace.value = data
      await nextTick()
      if (closed || turn !== sequence) return
      agent.value?.submit(props.question)
      emit('answered',props.turn)
      return
    }
    if (seed) {
      if (!teams.value.some(t => t.id === tenant.value && t.role === 'ADMIN'))
        throw new Error('仅组织管理员可以按工号添加成员。')
      const current = await get<Directory>(tenant.value,'/directory')
      if (turn === sequence) enrollment.value = current
      return
    }
    const result = await post<Brief>(tenant.value,'/brief',{q:props.question,mine:true})
    if (sequence === turn) { answer.value = result; emit('answered',props.turn,result.filter) }
  } catch (error) {
    if (sequence === turn) issue.value = (error as Error).message
  } finally {
    if (sequence === turn) { busy.value = false; emit('updated') }
  }
}
onMounted(async () => {
  try {
    teams.value = await get<Tenant[]>('', '/tenants')
    if (closed) return
    if (seed) teams.value = teams.value.filter(t => t.role === 'ADMIN')
    if (seed && !teams.value.length) { issue.value = '仅组织管理员可以按工号添加成员。'; busy.value = false; return }
    if (teams.value.length === 1) tenant.value = teams.value[0].id
    else if (!seed && teams.value.some(t => t.id === props.preferred)) tenant.value = props.preferred
    if (tenant.value) await ask()
    else busy.value = false
  } catch (error) { issue.value = (error as Error).message; busy.value = false }
})
const openDesktop = inject(desktopManagerKey)!
function go(entry:string, id?:string) {
  if (entry === 'device') return openDesktop(tenant.value)
  const query = new URLSearchParams({ tenant:tenant.value,entry })
  if (id) query.set('task',id)
  location.hash = '/team?' + query
}
</script>

<template>
  <section class="personal-answer ux-surface" aria-label="个人工作查询" aria-live="polite">
    <header>
      <strong>{{ goal ? '我的工作 · 仅本人查看' : hideInvitation(question) }}</strong>
      <button type="button" @click="emit('close')">关闭</button>
    </header>
    <div class="ux-caption">{{ goal ? '可继续补充要求，关闭后退出这段工作对话。' : '仅本人查看 · 不写入项目对话' }}</div>
    <label v-if="teams.length > 1 && !workspace">工作所属团队
      <select v-model="tenant" :disabled="busy || locked" @change="ask">
        <option disabled value="">请选择</option>
        <option v-for="t in teams" :key="t.id" :value="t.id">{{ t.name }}</option>
      </select>
    </label>
    <EmployeeEnrollment v-if="enrollment" :directory="enrollment" selected="" :seed="seed" @close="closeForm(false)" @saved="closeForm(true)" />
    <p v-if="info">{{ info }}</p>
    <p v-if="issue" role="alert">{{ issue }}</p>
    <p v-else-if="busy">正在查询…</p>
    <p v-else-if="!teams.length">还没有可用的团队数据。<a href="#/team">打开团队工作台</a></p>
    <AgentConversation :actor="actor" v-if="workspace" ref="agent" :key="workspace.tenant.id" :directory="workspace"
      :scope="scope" personal :can-create="false" @open="go('task',$event)" @device="go('device')"
      @busy="lock" @focus="emit('updated')" @changed="emit('updated')"/>
    <template v-else-if="answer">
      <MeetingAnswer v-if="answer.meetings" :result="answer.meetings" :actor="actor" :tenant="tenant"
        :live="meetingLookup(question)" @meetings="go('meetings')" @device="go('device')"/>
      <ProjectAnswer v-else-if="answer.projects" :tenant="tenant" :result="answer.projects" :summary="answer.answer"/>
      <p v-else>{{ answer.answer }}</p>
      <div class="ux-caption">{{ answer.method }}</div>
      <button v-for="task in answer.sources" :key="task.id" type="button" @click="go('task',task.id)">{{ task.title }}</button>
      <WeTaskInbox v-if="data?.enabled || failed || loading" :data="data" :loading="loading" :failed="failed"
        :review-only="reviewOnly" @filter="load(1, false, $event)" @recheck="load()"
        :project-id="projectId" :page="page" :compact="false" @reload="load(page, true)" @change="load($event)" @refresh="load(1, true)"/>
      <p v-if="answer.filter === 'WETASK' && data?.enabled !== false" class="ux-caption">在个人工作台打开「我的待办」，可查看各组织的任务和其他 WeTask 待办。</p>
    </template>
  </section>
</template>

<style scoped>
.personal-answer { padding:16px; min-width:0; overflow-wrap:anywhere; border:1px solid var(--line,#dce3ef); border-radius:12px; background:white; }
header { display:flex; gap:8px; justify-content:space-between; align-items:baseline; }
header button { flex-shrink:0; }
button { display:block; color:#2156b0; background:none; padding:0; border:0; text-align:left; min-height:36px; font:inherit; cursor:pointer; }
p { white-space:pre-wrap; margin:8px 0; }
select { max-width:100%; min-height:36px; }
</style>
