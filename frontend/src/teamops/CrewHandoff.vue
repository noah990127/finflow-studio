<script setup lang="ts">
import { nextTick, onBeforeUnmount, ref, shallowRef } from 'vue'
import { api, type Project } from '../api/client'
import AgentCrewDesk from '../components/AgentCrewDesk.vue'
const props = defineProps<{ tenant: string; question: string; previous?: string }>()
const projects = shallowRef<Project[]>()
const chosen = ref('')
const earlier = ref(false)
const session = ref('')
const goal = ref('')
const busy = ref(false)
const issue = ref('')
const desk = ref<InstanceType<typeof AgentCrewDesk>>()
let closed = false
onBeforeUnmount(() => { closed = true })
async function pick() {
  if (busy.value) return
  if (projects.value) { projects.value = undefined; return }
  issue.value = ''
  busy.value = true
  try {
    const list = await api.listProjects()
    if (closed) return
    projects.value = list
    chosen.value = list.length === 1 ? list[0].id : ''
  } catch { issue.value = '无法读取个人项目，请稍后重试。' }
  finally { busy.value = false }
}
async function prepare() {
  if (busy.value || !projects.value || (projects.value.length && !chosen.value)) return
  busy.value = true
  issue.value = ''
  try {
    const project = projects.value.length ? projects.value.find(p => p.id === chosen.value) : await api.createProject('个人协作成果')
    if (closed || !project) return
    if (!projects.value.length) { projects.value = [project]; chosen.value = project.id }
    const created = await api.createSession(project.id, '工作目标协作')
    if (closed) return
    goal.value = [earlier.value && props.previous, props.question].filter(Boolean).join('\n')
    session.value = created.id
    projects.value = undefined
    await nextTick()
    desk.value?.openMembers()
  } catch { issue.value = '未能确认创建结果，请先核对个人项目中的对话记录。' }
  finally { busy.value = false }
}
</script>

<template>
  <div class="handoff">
    <button type="button" class="team-link" :disabled="busy" @click="pick">{{ projects ? '取消委派' : '交给 AI 成员制作成果' }}</button>
    <button v-if="session && !projects" type="button" class="team-link" @click="desk?.openHistory()">查看本次协作</button>
    <p v-if="issue" role="alert">{{ issue }}</p>
    <fieldset v-if="projects" :disabled="busy">
      <p>仅带入本人问题。不会复制助手回答、授权或查询结果。选择成员后可再次授权查询最新资料。</p>
      <label v-if="previous"><input v-model="earlier" type="checkbox"/>同时带入我的上一条问题</label>
      <label v-if="projects.length">保存到个人项目
        <select v-model="chosen">
          <option disabled value="">请选择</option>
          <option v-for="p in projects" :key="p.id" :value="p.id">{{ p.name }}</option>
        </select>
      </label>
      <button type="button" class="team-btn" :disabled="!!projects.length && !chosen" @click="prepare">
        {{ projects.length ? '新建个人对话并选人' : '创建个人协作成果项目和对话并选人' }}
      </button>
    </fieldset>
    <AgentCrewDesk v-if="session" :key="session" ref="desk" :draft="goal" :session-id="session" :initial-tenant="tenant"
      :has-attachment="false" :disabled="false"/>
  </div>
</template>

<style scoped>
.handoff { display:flex; gap:8px; align-items:center; flex-wrap:wrap; margin-block:8px }
fieldset { flex-basis:100%; min-width:0; margin:0; padding:12px; border:1px solid #dae3ef; border-radius:10px; display:grid; gap:8px }
label { display:flex; align-items:center; gap:6px }
select { min-width:0; flex:1; max-width:100% }
button { justify-self:start }
</style>
