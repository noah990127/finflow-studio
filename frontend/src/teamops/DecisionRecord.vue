<script setup lang="ts">
import { computed, ref } from 'vue'
import { ArrowUpRight, Check, History } from 'lucide-vue-next'
import { dateTime, namesOf, statusLabels } from './labels'
import { unitPath } from './formSupport'
import type { Directory } from './types'
import { availableActions, decisionActions, decisionLabel, type DecisionAction, type DecisionDetail } from './decisions'
import DecisionActionDialog from './DecisionActionDialog.vue'

const props = defineProps<{ directory: Directory; detail: DecisionDetail; actor: string }>()
const emit = defineEmits<{ open: [id: string]; updated: [detail: DecisionDetail]; refresh: [] }>()
const names = computed(() => namesOf(props.directory))
const item = computed(() => props.detail.decision)
const actions = computed(() => availableActions(item.value))
const history = computed(() => [...props.detail.history].sort((a, b) => b.version - a.version))
const last = computed(() => {
  const entry = history.value.find(h => h.action !== 'HANDOVER')
  if (entry && entry.action !== 'CREATE' && ['REQUEST_INFO', 'SUPPLEMENT', 'RETURN', 'CANCEL', 'CLOSE'].includes(entry.action))
    return { title: decisionActions[entry.action] + ' · ' + person(entry.actor), note: entry.note }
})
const instruction = computed(() => {
  if (item.value.status === 'NEEDS_INFO' && item.value.reason) return { title: '补充要求', note: item.value.reason }
  return last.value
})
const action = ref<DecisionAction>()
const person = (id: string) => id === props.actor ? '我' : names.value.person(id)
const finished = computed(() => ['CLOSED','CANCELLED'].includes(item.value.status))
const next = computed(() => ['NEEDS_INFO', 'DECIDED'].includes(item.value.status) ? item.value.requester : item.value.decider)
const attention = computed(() => !finished.value && item.value.taskStatus !== 'CANCELLED' && ['PENDING','NEEDS_INFO'].includes(item.value.status) && Date.parse(item.value.dueAt) < Date.now())
</script>

<template>
  <article class="tf-form ux-surface tf-stack record">
    <div class="tf-row tf-between">
      <span class="tf-chip" :class="{done: item.status === 'CLOSED', warn: item.needsHandover || attention}">
        {{ decisionLabel(item) }}
      </span>
      <span class="ux-caption" :class="{late: attention}">决策期限 {{ dateTime(item.dueAt) }}{{ attention ? ' · 已逾期' : '' }}</span>
    </div>
    <h2 class="ux-section-title tf-pre">{{ item.question }}</h2>
    <div class="tf-row">
      <span>执行人 · <strong>{{ person(item.requester) }}</strong></span>
      <span>决策者 · <strong>{{ person(item.decider) }}</strong></span>
      <span v-if="!finished && !item.needsHandover && item.taskStatus !== 'CANCELLED'" class="ux-caption">当前由{{ person(next) }}处理</span>
    </div>
    <div class="context">
      <span class="ux-caption">{{ unitPath(directory, item.unitId) }}<template v-if="item.projectId"> · {{ names.project(item.projectId) }}</template> · {{ statusLabels[item.taskStatus] }}</span>
      <button class="tf-link" @click="emit('open', item.taskId)">原任务 · {{ item.taskTitle }} <ArrowUpRight :size="15" /></button>
    </div>
    <p v-if="item.needsHandover" class="tf-alert">处理人权限已变化，需要任务管理者重新指定执行人或决策者。</p>
    <p v-else-if="!finished && item.taskStatus === 'CANCELLED'" class="tf-alert">原任务已取消，请撤销此决策。</p>
    <div v-if="actions.length" class="tf-row">
      <button v-for="(id, i) in actions" :key="id" class="tf-btn"
        :class="{primary: !i && id !== 'CANCEL', danger: id === 'CANCEL'}" @click="action = id">{{ decisionActions[id] }}</button>
    </div>
    <div v-if="instruction?.note" class="tf-hint tf-pre">
      <strong>{{ instruction.title }}</strong>
      <p>{{ instruction.note }}</p>
    </div>
    <section v-if="item.choice != null && item.options[item.choice]" class="tf-section tf-stack">
      <h3 class="ux-section-title">决策结论</h3>
      <p><strong>采用方案 {{ item.choice + 1 }} · {{ item.options[item.choice].title }}</strong></p>
      <p v-if="item.reason" class="tf-pre">{{ item.reason }}</p>
      <p v-if="item.result" class="tf-pre"><strong>执行反馈</strong>　{{ item.result }}</p>
    </section>
    <section class="tf-section tf-stack">
      <h3 class="ux-section-title">方案与影响</h3>
      <div class="options">
        <div v-for="(option, i) in item.options" :key="i" class="tf-card" :class="{chosen: item.choice === i}">
          <strong><Check v-if="item.choice === i" :size="14" /> 方案 {{ i + 1 }} · {{ option.title }}</strong>
          <p class="tf-pre">{{ option.impact }}</p>
        </div>
      </div>
      <p class="tf-pre"><strong>建议</strong>　{{ item.recommendation }}</p>
    </section>
    <details class="tf-section">
      <summary><History :size="15" /> 决策历史 · {{ history.length }}</summary>
      <ol>
        <li v-for="h in history" :key="h.version">
          <div class="tf-row tf-between">
            <strong>{{ person(h.actor) }} · {{ h.action === 'CREATE' ? '发起决策' : decisionActions[h.action] }}</strong>
            <time class="ux-caption">{{ dateTime(h.createdAt) }}</time>
          </div>
          <p v-if="h.action === 'DECIDE' && h.choice != null">采用方案 {{ h.choice + 1 }} · {{ item.options[h.choice]?.title }}</p>
          <p v-if="h.action === 'HANDOVER'">执行人 {{ names.person(h.requester) }} · 决策者 {{ names.person(h.decider) }}</p>
          <p class="tf-pre">{{ h.note }}</p>
        </li>
      </ol>
    </details>
    <DecisionActionDialog v-if="action" :tenant="directory.tenant.id" :decision="item" :action="action" :instruction="instruction"
      @close="action = undefined" @refresh="action = undefined; emit('refresh')" @updated="action = undefined; emit('updated', $event)" />
  </article>
</template>

<style scoped>
.record { padding: clamp(16px, 2vw, 28px); gap: 16px; }
.record section { gap: 12px; }
.record .late { color: #a95613; }
.context { display: grid; grid-template-columns: minmax(0, 1fr); padding: 10px 14px; border-radius: 8px; background: var(--surface-subtle); }
.context .tf-link { max-width: 100%; min-width: 0; justify-self: start; text-align: left; }
.record .tf-btn.danger { background: white; color: #af3240; }
.options { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(240px, 100%), 1fr)); gap: 8px; }
.options .chosen { border-color: #98d5bf; background: #effaf6; }
.options p, li p, .tf-hint p { margin-top: 6px; }
summary { min-height: 36px; line-height: 36px; }
summary svg { vertical-align: middle; }
ol { list-style: none; padding: 0; }
li { border-left: 2px solid #dae6f5; padding: 0 0 16px 14px; }
li:last-child { padding-bottom: 0; }
</style>
