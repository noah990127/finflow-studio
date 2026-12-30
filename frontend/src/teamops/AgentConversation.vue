<script setup lang="ts">
import AgentRichReply from './AgentRichReply.vue'
import CrewHandoff from './CrewHandoff.vue'
import { computed, nextTick, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import AgentExternal from './AgentExternal.vue'
import PromptLibrary from './PromptLibrary.vue'
import AgentPermissions from './AgentPermissions.vue'
import { onPermissionChange, releaseOnce, type PermissionView } from './agentPermissions'
import { askAgent, type Source, type Turn } from './teamAgent'
import { actionLabels } from './formSupport'
import AgentTaskProposal from './AgentTaskProposal.vue'
import MeetingOperation from './MeetingOperation.vue'
import { hideInvitation, meetingOperationRequest, type MeetingOperation as Operation } from './meetingOperation'
import { namesOf, statusLabels, riskLabels } from './labels'
import type { Directory } from './types'

const props = defineProps<{ actor: string; directory: Directory; scope: Record<string,string>; canCreate: boolean; personal?: boolean; personalProjectId?:string }>()
const emit = defineEmits<{ personal: [question: string]; open: [id: string]; draft: [seed: string]; direct: [text: string]; busy: [value: boolean]; focus: [quiet?: boolean]; device: []; changed: [] }>()
const standards = ref<InstanceType<typeof PromptLibrary>>()
const names = computed(() => namesOf(props.directory))
const history = shallowRef<(Turn & { turnId: number })[]>([])
let sequence = 0
const resume = ref(true)
const confirmed = new Set<string>()
function delivered(turnId:number,id:string) {
  emit('changed')
  const last = history.value.at(-1)
  if (last?.turnId !== turnId || confirmed.has(id) || !last.external?.some(c=>c.id===id)) return
  confirmed.add(id)
  continueGoal()
}
function continueGoal() {
  const last = history.value.at(-1)
  if (!last?.external?.length || !resume.value || waiting.value || active || meeting.value || saving.value || !enabled.value ||
      last.proposals?.length || !last.external.some(c=>c.resume) || !last.external.every(c=>confirmed.has(c.id))) return
  waiting.value = '请核对刚收到的回执，按原目标继续剩余步骤。'
  void send()
  reveal()
}
// Private desktop choices and receipts are never model turns, evidence or draft material.
const meeting = shallowRef<{question: string; initial?: Operation}>()
const receipt = shallowRef<{ message: string; summary?: string[] }>()
const saving = ref(false)
const reviewing = computed(() => saving.value || !!meeting.value && !receipt.value)
function savingChanged(value: boolean) {
  saving.value = value
  emit('busy',reviewing.value)
  if (!value) continueGoal()
}
const viewport = ref<HTMLElement>()
const waiting = ref('')
const progress = ref('')
const issue = ref('')
const enabled = ref(false)
const selected = ref<string[]>([])
const revision = ref('')
let grantedTenant = ''
const managing = ref(false)
const notice = ref('')
function ready(view: PermissionView) {
  grantedTenant = props.directory.tenant.id
  revision.value = view.revision
  selected.value = view.active
  if (view.inactive.length || view.changed.length) notice.value = '部分连接离线或授权范围已变化，本次已跳过。可在「管理授权」中查看。'
  enabled.value = true
  void send()
}
function changed(remembered: boolean) {
  reset()
  notice.value = remembered ? '授权已保存，可以开始新对话。' : '已撤销全部 Agent 授权。下次使用时会重新询问。'
  emit('focus',true)
}
onBeforeUnmount(onPermissionChange(event => {
  if (event.tenant !== props.directory.tenant.id || event.revision === revision.value ||
      !(enabled.value || managing.value || waiting.value)) return
  reset()
  notice.value = '授权已在其他位置更改，请重新发起对话。'
}))
let active: AbortController | undefined
function readable(summary: string) {
  return summary.replace(/\b([A-Z_]{3,})\b/g, value => statusLabels[value] || riskLabels[value] || actionLabels[value] || value)
    .replace(/(\d{4}-\d\d-\d\d)T(\d\d:\d\d)/g,'$1 $2')
}
function link(s: Source) {
  if (s.kind==='method') return '#/team?' + new URLSearchParams({tenant:props.directory.tenant.id, project:s.owner})
  return '#/team?' + new URLSearchParams({tenant: props.directory.tenant.id, [s.kind]:s.id})
}
function stop() {
  active?.abort()
  active = undefined
  emit('busy',reviewing.value)
  progress.value = ''
}
function reset() {
  releaseOnce(grantedTenant,revision.value)
  saving.value = false
  meeting.value = undefined
  receipt.value = undefined
  stop()
  enabled.value = false
  revision.value = notice.value = ''
  managing.value = false
  selected.value = []
  waiting.value = issue.value = ''
  confirmed.clear()
  resume.value = true
  history.value = []
}
watch(() => [props.actor,props.directory.tenant.id,props.scope],reset,{deep:true})
onBeforeUnmount(() => {
  releaseOnce(grantedTenant,revision.value)
  stop()
})
function reveal() {
  void nextTick(() => { if (viewport.value) viewport.value.scrollTop = viewport.value.scrollHeight })
}
function submit(text: string, previous = '') {
  if (reviewing.value) return
  notice.value = ''
  managing.value = false
  meeting.value = undefined
  receipt.value = undefined
  stop()
  if (meetingOperationRequest(text)) return review(text)
  if (previous) history.value = [{turnId:++sequence, type:'answer', question:previous, text:'此前直接查询，需重新查询最新数据。', evidence:[]}]
  waiting.value = text
  issue.value = ''
  if (enabled.value) void send()
  reveal()
}
function review(question: string, initial?: Operation) {
  waiting.value = issue.value = ''
  meeting.value = { question, initial }
  emit('busy',true)
  reveal()
}
// A routing hint can be wrong. Resume the normal consent-aware agent pipeline
// without running the hint again, and never add device receipts to history.
function interpret() {
  const current = meeting.value
  if (!current) return
  if (current.initial) return finish('请补充要处理的会议和项目。本次没有修改任何设置。')
  meeting.value = undefined
  waiting.value = current.question
  emit('busy',false)
  if (enabled.value) void send()
  reveal()
}
function finish(message: string, summary?: string[]) {
  receipt.value = {message, summary}
  emit('busy',false)
  if (summary) emit('changed')
  emit('focus',true)
}
function direct() {
  const text = waiting.value
  reset()
  emit('direct',text)
}
async function send() {
  if (active || !waiting.value) return
  enabled.value = true
  issue.value = ''
  emit('busy',true)
  const ctl = active = new AbortController()
  const question = waiting.value
  progress.value = '正在连接团队助手'
  try {
    const result = await askAgent(props.directory.tenant.id, props.scope, question, history.value, ctl.signal,
      label => { if (!ctl.signal.aborted) progress.value = label }, selected.value, [...confirmed], revision.value)
    if (ctl.signal.aborted) return
    if (result.type === 'operation') return review(question, result.operation)
    confirmed.clear()
    resume.value = true
    history.value = [...history.value.slice(-9), { ...result, turnId:++sequence, question: hideInvitation(question) }]
    waiting.value = ''
    // Start at the newest answer's heading, not its last source or its approvals.
    void nextTick(()=>{
      const box=viewport.value
      const newest=box?.querySelector(':scope > article:last-of-type')
      if (box && newest) box.scrollTop+=newest.getBoundingClientRect().top-box.getBoundingClientRect().top
    })
  } catch (e) {
    if (!ctl.signal.aborted) issue.value = e instanceof Error && e.name === 'Error' ? e.message : '连接中断，请重试或使用直接查询。'
  } finally {
    if (active === ctl) { stop(); if (!reviewing.value) emit('focus') }
  }
}
defineExpose({ reset, submit, stop })
</script>

<template>
  <section v-if="waiting || history.length || meeting || notice || managing" class="conversation team-box ux-surface" aria-label="团队 Agent 对话">
    <PromptLibrary ref="standards" inline-only :tenant="directory.tenant.id" :actor="actor"/>
    <header>
      <strong>{{ personal ? directory.tenant.name + ' · 我的工作' : '团队助手' }}</strong>
      <span class="ux-caption">记录仅本页 · 提交前确认</span>
      <button v-if="enabled || notice || managing" type="button" class="team-link" :aria-expanded="managing"
        @click="managing = !managing">{{ managing ? '收起授权' : '管理授权' }}</button>
      <button type="button" class="team-link" :disabled="reviewing" @click="reset(); emit('focus')">新对话</button>
    </header>
    <p v-if="notice" role="status">{{ notice }}</p>
    <AgentPermissions v-if="managing" :actor="actor" :tenant="directory.tenant.id" :organization="directory.tenant.name" @changed="changed"/>
    <div ref="viewport" class="turns" role="log" tabindex="0" aria-label="对话记录">
      <article v-for="(turn, i) in history" :key="turn.turnId">
        <p class="question">{{ turn.question }}</p>
        <AgentRichReply :turn="turn" :actor="actor" :project-id="personalProjectId" :tenant="directory.tenant.id" :scope="scope" @open="emit('open',$event)"/>
        <div v-if="turn.proposals?.length && i === history.length-1" v-show="!waiting && !meeting">
          <strong>请逐项核对，以任务回执为准</strong>
          <AgentTaskProposal v-for="card in turn.proposals" :key="card.taskId + ':' + card.version"
            :tenant="directory.tenant.id" :card="card" :owner="names.person(card.owner)" :locked="saving"
            @busy="savingChanged" @changed="emit('changed')" @open="emit('open',$event)"/>
        </div>
        <label v-if="i === history.length-1 && !waiting && !turn.proposals?.length && turn.external?.some(c=>c.resume)" class="resume">
          <input type="checkbox" v-model="resume"/>全部成功后继续处理原目标，后续写入仍需确认
        </label>
        <AgentExternal v-for="card in turn.external" :key="card.id" :card="card" :tenant="directory.tenant.id"
          :active="i === history.length-1 && !waiting && !meeting" :locked="saving" :question="turn.question"
          @busy="savingChanged" @changed="delivered(turn.turnId,$event)"/>
        <details v-if="turn.evidence.length">
          <summary>查看依据 · {{ turn.evidence.map(e=>e.label).join('、') }}</summary>
          <div v-for="(item,n) in turn.evidence" :key="n" class="source">
            <strong>{{ item.label }}</strong>
            <p>{{ readable(item.summary) }}</p>
            <template v-for="s in item.sources" :key="s.id">
              <button v-if="s.kind === 'task'" type="button" class="team-link" @click="emit('open',s.id)">
                {{ s.title }} · {{ names.person(s.owner) }}
              </button>
              <button v-else-if="s.kind==='standard'" type="button" class="team-link" @click="standards?.showStandard(s.id)">{{ s.title }}</button>
              <a v-else :href="link(s)" class="team-link">{{ s.title }}</a>
            </template>
          </div>
        </details>
        <p v-else class="ux-caption">本轮未读取团队记录，涉及实际进展的内容尚未核实。</p>
        <footer v-if="!personal && !selected.length && !turn.proposals?.length && !turn.external?.length && i === history.length-1 && !waiting && !meeting">
          <button v-if="canCreate && ['draft','answer','ask'].includes(turn.type)" type="button" class="team-link"
            title="只带入你的原话，核对分工和日期后再派发" @click="emit('draft',turn.question)">按我的原话交办</button>
          <button v-if="canCreate && turn.type === 'draft'" type="button" class="team-link"
            @click="emit('draft',turn.text)">核对 AI 草稿</button>
          <button class="team-link" type="button" title="仅带入你输入的问题，不包含团队数据和回答" @click="emit('personal',turn.question)">转到个人 Agent 处理</button>
        </footer>
        <CrewHandoff v-if="i === history.length - 1 && !waiting && !meeting && !turn.proposals?.length && !turn.external?.length"
          :tenant="directory.tenant.id" :question="turn.question" :previous="history[i-1]?.question"/>
        <span v-if="turn.type === 'ask'" class="ux-caption">在上方继续补充即可</span>
      </article>
      <p v-if="waiting" class="question">{{ hideInvitation(waiting) }}</p>
      <p v-if="meeting" class="question">{{ hideInvitation(meeting.question) }}</p>
    </div>
    <MeetingOperation v-if="meeting && !receipt" :tenant="directory.tenant.id" :question="meeting.question"
      :filters="scope" :initial="meeting.initial" @unresolved="interpret" @device="emit('device')" @finished="finish"/>
    <p v-if="receipt" role="status">{{ receipt.message }}</p>
    <details v-if="receipt?.summary">
      <summary>查看已确认的内容</summary>
      <p v-for="(line, index) in receipt.summary" :key="index">{{ line }}</p>
    </details>
    <AgentPermissions v-if="waiting && !enabled" :actor="actor" prompt :tenant="directory.tenant.id" :organization="directory.tenant.name" @ready="ready"/>
    <p v-if="issue" role="alert" class="team-alert">{{ issue }}</p>
    <footer v-if="waiting">
      <template v-if="progress">
        <span role="status">{{ progress }}…</span>
        <button class="team-link" type="button" @click="stop(); issue='已停止等待，正在进行的模型调用可能仍会计费。'">停止</button>
      </template>
      <template v-else>
        <button v-if="enabled" class="team-link" type="button" @click="send">重试</button>
        <button v-if="!personal" class="team-link" type="button" @click="direct">仅直接查询</button>
        <button v-if="!personal" class="team-link" type="button" @click="emit('personal',waiting)">转到个人 Agent 处理</button>
      </template>
    </footer>
  </section>
</template>

<style scoped>
.resume { display:flex; align-items:center; gap:6px; min-height:40px }
.conversation { padding: 16px; margin-top:12px; overflow-wrap:anywhere; min-width:0; }
header, footer { display:flex; align-items:center; gap:4px 12px; flex-wrap:wrap; }
header button { margin-left:auto; }
.team-link { color:#215fc8; background:none; border:0; cursor:pointer; padding:0; overflow-wrap:anywhere }
.turns { max-height:min(54vh,620px); overflow:auto; scrollbar-gutter:stable; }
article { padding:12px 0; }
article + article { border-top:1px solid #e4ebf5; }
p { white-space:pre-wrap; margin:8px 0; }
.question { margin-left:auto; width:fit-content; max-width:92%; background:#eef4ff; padding:8px 12px; border-radius:12px; }

summary { color:#485f7e; cursor:pointer; padding-block:6px; }
.source { border-left:2px solid #dce5f4; padding-left:12px; margin-block:10px; }
.team-link { min-height:36px; white-space:normal; text-align:left; overflow-wrap:anywhere; }
.source .team-link { display:block; max-width:100%; }
</style>
