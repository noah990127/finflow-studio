<script setup lang="ts">
import WorkReportCard from './WorkReportCard.vue'
import TaskSnapshot from './TaskSnapshot.vue'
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
import { personalList } from './teamAgent'
import PersonalAgenda from './PersonalAgenda.vue'
import { showInboxKey, usePersonalWeTask } from './usePersonalWeTask'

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
const showInbox = inject(showInboxKey)
const privateList = props.goal ? '' : personalList(props.question)
const schedule = privateList === 'meetings' || privateList === 'today'
const myTasks = privateList === 'wetask' || privateList === 'today' || privateList === 'inbox'
const teams = shallowRef<Tenant[]>([])
const tenant = ref('')
const answer = shallowRef<Brief>()
const { data, page, reviewOnly, failed, loading, load } = usePersonalWeTask(() =>
  myTasks && (privateList !== 'inbox' || !showInbox) ? null : answer.value?.filter === 'WETASK' && myWeTaskLookup(props.question) ? tenant.value : undefined)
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
  if (privateList) {
    busy.value = false
    emit('answered', props.turn, schedule ? 'MEETINGS' : 'WETASK')
    if (privateList === 'inbox') showInbox?.()
    return
  }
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
    <p v-else-if="!teams.length && !privateList">还没有可用的团队数据。<a href="#/team">打开团队工作台</a></p>
    <PersonalAgenda v-if="schedule" :actor="actor" :question="question"/>
    <AgentConversation :actor="actor" v-if="workspace" ref="agent" :key="workspace.tenant.id" :directory="workspace"
      :scope="scope" personal :personal-project-id="projectId" :can-create="false" @open="go('task',$event)" @device="go('device')"
      @busy="lock" @focus="emit('updated')" @changed="emit('updated')"/>
    <template v-else-if="answer">
      <WorkReportCard v-if="answer.report" :brief="answer" :tenant="tenant" :actor="actor" :project-id="projectId" @open="go('task',$event)"/>
      <MeetingAnswer v-else-if="answer.meetings" :result="answer.meetings" :actor="actor" :tenant="tenant"
        :live="meetingLookup(question)" @meetings="go('meetings')" @device="go('device')"/>
      <ProjectAnswer v-else-if="answer.projects" :tenant="tenant" :result="answer.projects" :summary="answer.answer"/>
      <TaskSnapshot v-else-if="answer.sources.length" :answer="answer" @open="go('task',$event)"/>
      <p v-else>{{ answer.answer }}</p>
      <div v-if="!answer.report" class="ux-caption">{{ answer.method }}</div>
      <details v-if="answer.report && answer.sources.length">
        <summary>查看本期引用（{{ answer.sources.length }}）</summary>
        <button v-for="task in answer.sources" :key="task.id" type="button" @click="go('task',task.id)">{{ task.title }}</button>
      </details>
    </template>
    <WeTaskInbox v-if="data?.enabled || failed || loading" :data="data" :loading="loading" :failed="failed"
      :review-only="reviewOnly" @filter="load(1, false, $event)" @recheck="load()"
      :project-id="projectId" :page="page" :compact="false" @reload="load(page, true)" @change="load($event)" @refresh="load(1, true)"/>
    <p v-else-if="myTasks && data?.enabled === false" class="ux-caption">当前账号还没有可用的 WeTask 待办来源。</p>
    <button v-if="showInbox && (myTasks || answer?.filter === 'WETASK')" type="button" @click="showInbox()">打开全部待办和待决策事项</button>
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
