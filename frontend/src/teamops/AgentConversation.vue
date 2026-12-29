<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import AgentExternal from './AgentExternal.vue'
import { get } from './api'
import { askAgent, type ConnectionOption, type Source, type Turn } from './teamAgent'
import { actionLabels } from './formSupport'
import AgentTaskProposal from './AgentTaskProposal.vue'
import MeetingOperation from './MeetingOperation.vue'
import { hideInvitation, meetingOperationRequest, type MeetingOperation as Operation } from './meetingOperation'
import { namesOf, statusLabels, riskLabels } from './labels'
import type { Directory } from './types'

const props = defineProps<{ directory: Directory; scope: Record<string,string>; canCreate: boolean; personal?: boolean }>()
const emit = defineEmits<{ personal: [question: string]; open: [id: string]; draft: [seed: string]; direct: [text: string]; busy: [value: boolean]; focus: [quiet?: boolean]; device: []; changed: [] }>()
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
  if (!resume.value || waiting.value || active || meeting.value || saving.value || !enabled.value ||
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
}
const viewport = ref<HTMLElement>()
const waiting = ref('')
const progress = ref('')
const issue = ref('')
const enabled = ref(false)
const selected = ref<string[]>([])
const options = ref<ConnectionOption[]>([])
const loading = ref(false)
const unavailable = ref(false)
let lookup = 0
async function loadOptions() {
  const n = ++lookup
  loading.value = true
  unavailable.value = false
  try {
    const rows = await get<ConnectionOption[]>(props.directory.tenant.id,'/assistant/connections')
    if (lookup === n) options.value = rows
  } catch { if (lookup === n) unavailable.value = true }
  finally { if (lookup === n) loading.value = false }
}
function disabledDevice(id: string) {
  return id.startsWith('device/') && selected.value.some(k=>k.startsWith('device/') && k!==id)
}
watch(waiting, value => { if (value && !enabled.value && !options.value.length) void loadOptions() })
let active: AbortController | undefined
function readable(summary: string) {
  return summary.replace(/\b([A-Z_]{3,})\b/g, value => statusLabels[value] || riskLabels[value] || actionLabels[value] || value)
    .replace(/(\d{4}-\d\d-\d\d)T(\d\d:\d\d)/g,'$1 $2')
}
function link(s: Source) {
  return '#/team?' + new URLSearchParams({tenant: props.directory.tenant.id, [s.kind]:s.id})
}
function stop() {
  active?.abort()
  active = undefined
  emit('busy',reviewing.value)
  progress.value = ''
}
function reset() {
  saving.value = false
  meeting.value = undefined
  receipt.value = undefined
  stop()
  enabled.value = false
  lookup++
  loading.value = unavailable.value = false
  selected.value = []
  options.value = []
  waiting.value = issue.value = ''
  confirmed.clear()
  resume.value = true
  history.value = []
}
watch(() => [props.directory.tenant.id,props.scope],reset,{deep:true})
onBeforeUnmount(stop)
function reveal() {
  void nextTick(() => { if (viewport.value) viewport.value.scrollTop = viewport.value.scrollHeight })
}
function submit(text: string, previous = '') {
  if (reviewing.value) return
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
      label => { if (!ctl.signal.aborted) progress.value = label }, selected.value, [...confirmed])
    if (ctl.signal.aborted) return
    if (result.type === 'operation') return review(question, result.operation)
    confirmed.clear()
    resume.value = true
    history.value = [...history.value.slice(-9), { ...result, turnId:++sequence, question: hideInvitation(question) }]
    waiting.value = ''
    reveal()
  } catch (e) {
    if (!ctl.signal.aborted) issue.value = e instanceof Error && e.name === 'Error' ? e.message : '连接中断，请重试或使用直接查询。'
  } finally {
    if (active === ctl) { stop(); if (!reviewing.value) emit('focus') }
  }
}
defineExpose({ reset, submit, stop })
</script>

<template>
  <section v-if="waiting || history.length || meeting" class="conversation team-box ux-surface" aria-label="团队 Agent 对话">
    <header>
      <strong>{{ personal ? directory.tenant.name + ' · 我的工作' : '团队助手' }}</strong>
      <span class="ux-caption">仅本页 · 提交前由本人确认</span>
      <button type="button" class="team-link" :disabled="reviewing" @click="reset(); emit('focus')">新对话</button>
    </header>
    <div ref="viewport" class="turns" role="log" tabindex="0" aria-label="对话记录">
      <article v-for="(turn, i) in history" :key="turn.turnId">
        <p class="question">{{ turn.question }}</p>
        <p class="reply">{{ turn.text }}</p>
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
              <a v-else :href="link(s)" class="team-link">{{ s.title }}</a>
            </template>
          </div>
        </details>
        <p v-else class="ux-caption">本轮未读取团队记录，涉及实际进展的内容尚未核实。</p>
        <footer v-if="!personal && !selected.length && !turn.proposals?.length && !turn.external?.length && i === history.length-1 && !waiting && !meeting">
          <button v-if="canCreate && (turn.type === 'draft' || turn.type === 'answer')" type="button" class="team-link"
            @click="emit('draft',turn.text)">{{ turn.type === 'draft' ? '核对任务草稿' : '转为任务草稿' }}</button>
          <button class="team-link" type="button" title="仅带入你输入的问题，不包含团队数据和回答" @click="emit('personal',turn.question)">转到个人 Agent 处理</button>
        </footer>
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
    <p v-if="waiting && !enabled">允许工作台 Agent 使用当前团队的资料？会将脱敏后的问题、最近四轮对话和可见工作摘要交给工作台模型。个人会话不会带入。</p>
    <section v-if="waiting && !enabled" class="permissions">
      <span v-if="loading" role="status">核对可用连接…</span>
      <span v-else-if="unavailable">暂时无法核对连接。<button class="team-link" type="button" @click="loadOptions">重试</button></span>
      <template v-else-if="options.length">
        <strong>本次对话可按需使用</strong>
        <label v-for="o in options" :key="o.id"><input v-model="selected" type="checkbox" :aria-label="o.label" :value="o.id"
          :disabled="disabledDevice(o.id)"/>{{ o.label }}{{ o.id.startsWith('device/') ? '（'+o.sources.map(s=>({MESSAGE:'消息草稿',WELINK:'日程',DESKTOP_NOTES:'纪要'}[s])).join('、')+'）' : '' }}</label>
        <p class="ux-caption">所选连接按本人权限查询，可跨项目。脱敏摘要会交给模型，写入或发送前逐项核对。新对话清除选择。</p>
      </template>
    </section>
    <p v-if="issue" role="alert" class="team-alert">{{ issue }}</p>
    <footer v-if="waiting">
      <template v-if="progress">
        <span role="status">{{ progress }}…</span>
        <button class="team-link" type="button" @click="stop(); issue='已停止等待，正在进行的模型调用可能仍会计费。'">停止</button>
      </template>
      <template v-else>
        <button class="team-link" type="button" :disabled="loading" @click="send">{{ enabled ? '重试' : '允许并继续' }}</button>
        <button v-if="!personal" class="team-link" type="button" @click="direct">仅直接查询</button>
        <button v-if="!personal" class="team-link" type="button" @click="emit('personal',waiting)">转到个人 Agent 处理</button>
      </template>
    </footer>
  </section>
</template>

<style scoped>
.resume { display:flex; align-items:center; gap:6px; min-height:40px }
.permissions { display:flex; flex-wrap:wrap; gap:6px 14px; align-items:center; margin:10px 0 }
.permissions label { display:flex; align-items:center; gap:6px; min-height:34px; overflow-wrap:anywhere }
.permissions p { width:100%; margin:0 }
.conversation { padding: 16px; margin-top:12px; overflow-wrap:anywhere; min-width:0; }
header, footer { display:flex; align-items:center; gap:4px 12px; flex-wrap:wrap; }
header button { margin-left:auto; }
.team-link { color:#215fc8; background:none; border:0; cursor:pointer; padding:0; overflow-wrap:anywhere }
.turns { max-height:min(54vh,620px); overflow:auto; scrollbar-gutter:stable; }
article { padding:8px 0; }
p { white-space:pre-wrap; margin:8px 0; }
.question { margin-left:auto; width:fit-content; max-width:92%; background:#eef4ff; padding:8px 12px; border-radius:12px; }
.reply { line-height:1.65; }
summary { color:#485f7e; cursor:pointer; padding-block:6px; }
.source { border-left:2px solid #dce5f4; padding-left:12px; margin-block:10px; }
.team-link { min-height:36px; white-space:normal; text-align:left; overflow-wrap:anywhere; }
.source .team-link { display:block; max-width:100%; }
</style>
