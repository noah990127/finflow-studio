<script setup lang="ts">
import { computed } from 'vue'
import { CalendarClock, ChevronRight } from 'lucide-vue-next'
import { board, timeline } from './explorer'
import { dateTime, namesOf, riskLabels, statusLabels } from './labels'
import { followActions, type TaskIntent } from './workload'
import type { Directory, Task } from './types'

const props = defineProps<{ directory: Directory; tasks: Task[]; layout: 'list' | 'board' | 'timeline'; mine: boolean; dashboard?:boolean; actor:string }>()
defineEmits<{ act: [intent:TaskIntent]; open: [id: string] }>()
const names = computed(() => namesOf(props.directory))
const sections = computed(() => {
  if (props.layout === 'board') return board(props.tasks)
  if (props.layout === 'timeline') return timeline(props.tasks)
  return [{ name: '', items: props.tasks }]
})

function submitted(task: Task) {
  return task.status === 'SUBMITTED' || task.status === 'ACCEPTED'
}

function nextAction(task: Task) {
  if (task.actions.includes('APPROVE_TRANSFER')) return '审批转派'
  if (task.risks.includes('TEAM_INACTIVE')) return '交接验收与协作'
  if (task.risks.includes('OWNER_INACTIVE')) return '改派负责人'
  if (task.delegatedReview) return '代理验收'
  if (task.actions.includes('GUIDANCE')) return props.dashboard ? '' : '给出协调意见'
  if (task.actions.includes('ASSIGN') && ['UNASSIGNED','REJECTED_CLAIM'].includes(task.status)) return '安排负责人'
  if (task.actions.includes('CLAIM')) return '去认领'
  if (task.actions.includes('ACCEPT')) return '去验收'
  if (task.actions.includes('RESUME')) return '处理阻塞'
  if (task.actions.includes('PROGRESS')) return '更新进展'
  if (task.actions.includes('APPROVE_EXTENSION')) return '审批延期'
  if (task.actions.includes('CONFIRM')) return '确认草稿'
  return ''
}
</script>
<template>
  <div :class="['collection', layout]">
    <section v-for="section in sections" :key="section.name">
      <h3 v-if="section.name">{{ section.name }}<span>{{ section.items.length }}</span></h3>
      <div v-for="task in section.items" :key="task.id" class="task-row">
      <button type="button" class="task" @click="$emit('open', task.id)">
        <span :class="['priority',task.priority]">{{ task.priority }}</span>
        <span class="copy">
          <strong :title="task.title">{{ task.title }}</strong>
          <span v-if="task.lastNote" class="note" :title="task.lastNote">{{ task.lastNote }}</span>
          <span class="meta">
            <span>{{ names.person(task.owner) }}</span>
            <span v-if="task.projectId || task.unitId">{{ task.projectId ? names.project(task.projectId) : names.unit(task.unitId) }}</span>
            <time v-if="task.dueAt" :datetime="task.dueAt" :class="{late: task.risks.includes('OVERDUE')}">
              <CalendarClock :size="13"/>{{ dateTime(task.dueAt) }} 截止
            </time>
          </span>
          <span class="risks" v-if="task.risks.some(r => r !== task.status)">
            <span v-for="risk in task.risks.filter(r => r !== task.status)" :key="risk" :class="{urgent:risk === 'OVERDUE'}">
              {{ riskLabels[risk] ?? risk }}
            </span>
          </span>
        </span>
        <span class="phase">
          <span :class="['badge', task.status]">{{ statusLabels[task.status] || task.status }}</span>
          <span v-if="!['DRAFT','PENDING_CONFIRMATION','CANCELLED','UNASSIGNED'].includes(task.status)" class="meter"
            :title="submitted(task) ? '已提交，执行进展按 100% 计算。最近填报 ' + task.progress + '%' : '最近填报进度'">
            <span><i :style="{width: (submitted(task) ? 100 : task.progress) + '%'}"/></span>{{ submitted(task) ? 100 : task.progress }}%
          </span>
        </span>
        <span v-if="nextAction(task) && (mine || task.actions.includes('APPROVE_TRANSFER') || task.risks.includes('OWNER_INACTIVE')
          || task.risks.includes('TEAM_INACTIVE') || ['BLOCKED','EXTENSION_REQUESTED','SUBMITTED','UNASSIGNED','REJECTED_CLAIM'].includes(task.status))"
          class="next">{{ nextAction(task) }}</span>
        <ChevronRight :size="15" color="#8497af"/>
      </button>
      <button v-if="dashboard && followActions(task,actor).includes('GUIDANCE')" type="button" class="team-btn guidance"
        @click="$emit('act',{id:task.id,version:task.version,action:'GUIDANCE'})">回复求助</button>
      <button v-else-if="dashboard && task.risks.length && followActions(task,actor).includes('REMIND')" type="button" class="team-link feedback"
        @click="$emit('act',{id:task.id,version:task.version,action:'REMIND'})">催办</button>
      <button v-if="mine && task.actions.includes('BLOCK')" type="button" class="team-link feedback"
        :aria-label="'反馈困难 · ' + task.title" @click="$emit('act',{id:task.id,version:task.version,action:'BLOCK'})">反馈困难</button>
      </div>
    </section>
  </div>
</template>
<style scoped>
.collection { container-type: inline-size; }
.task-row { display:flex; align-items:center; flex-wrap:wrap; }
.task-row .task { flex:1 1 390px; min-width:0; }
.task-row { border-top:1px solid #e9eff6; }
.task-row:has(.task:hover) { background:#f8faff; }
.task-row .feedback, .task-row .guidance { margin:0 16px 0 0; min-height:36px; }
.task-row .guidance { color:#2056a8; background:#f2f7ff; border-color:#cee1ff; }
@container (max-width:510px) {
  .task-row .feedback, .task-row .guidance { margin:0 12px 10px auto; }
}
.board .task-row { display:block; border:0; }
.board .task-row :is(.feedback,.guidance) { margin:0 0 10px 8px; }
.task {
  display: flex; align-items: center; gap: 15px; width: 100%; padding: 17px 20px; background: white;
  border: 0; text-align: left; transition: background .12s;
}
.task:hover { background: #f8faff; }
.task:focus-visible { outline-offset: -3px; }
.task > svg { flex-shrink: 0; }
.priority { align-self: flex-start; min-width: 26px; font-size: 11px; color: #566b85; background: #f0f3f8; border-radius: 5px; padding: 3px 5px; font-weight: 650; text-align: center; }
.P0 { color: #b53028; background: #fcedeb; }
.P1 { color: #9d590c; background: #fff3dc; }
.copy { flex: 1; display: grid; gap: 5px; min-width: 0; }
.copy strong, .note { display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden; overflow-wrap: anywhere; }
.copy strong { font-weight: 620; color: #1a304c; font-size: 15px; line-height: 1.55; }
.note { font-size: 13px; color: #50627c; -webkit-line-clamp: 1; }
.meta, .risks, time, .meter, h3 { display: flex; align-items: center; }
.meta { flex-wrap: wrap; gap: 4px 13px; font-size: 12px; color: #657991; }
.meta span { max-width: 180px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
time { gap: 4px; flex-wrap: wrap; }
time.late { color: #b7372d; }
.risks { flex-wrap: wrap; gap: 6px; }
.risks > span { padding: 1px 6px; font-size: 11px; color: #905716; border-radius: 4px; background: #fff6e5; }
.risks > .urgent { color: #b83530; background: #fff1ef; }
.phase { display: grid; justify-items: end; gap: 9px; }
.badge { padding: 3px 9px; font-size: 12px; border-radius: 6px; background: #f1f4f7; color: #5b6e83; }
.IN_PROGRESS, .SUBMITTED { background: #edf4ff; color: #215fc8; }
.ACCEPTED { background: #e8f7f3; color: #08775f; }
.BLOCKED, .REJECTED_CLAIM { color: #b23c30; background: #fff0ed; }
.RETURNED_FOR_REVISION, .EXTENSION_REQUESTED, .PENDING_CLAIM { background: #fff4df; color: #905716; }
.meter { font-size: 11px; color: #657791; gap: 7px; font-variant-numeric: tabular-nums; }
.meter > span { width: 50px; height: 4px; background: #e4eaf2; border-radius: 4px; overflow: hidden; }
.meter i { display: block; height: 100%; background: #4b83dd; }
.next { color: #215fc8; font-size: 13px; }
h3 { margin: 0; gap: 8px; padding: 12px 18px; font-size: 13px; color: #4e637d; }
h3 span { font-weight: normal; color: #71829a; }
.timeline h3 { background: #f6f9fd; }
.board { display: flex; gap: 12px; overflow-x: auto; padding: 0 15px 15px; }
.board section { flex: 1 0 230px; background: #f4f7fb; border-radius: 8px; padding: 0 10px; }
.board h3 { padding: 12px 4px; }
.board .task { display: grid; grid-template-columns: auto 1fr; align-items: start; gap: 8px; padding: 12px; margin-bottom: 10px; border-radius: 7px; border: 1px solid #dfe6ef; }
.board .task > svg { display: none; }
.board .phase { grid-column: 1 / -1; display: flex; justify-content: space-between; }
.board .next { grid-column: 1 / -1; }
@container (max-width: 620px) {
  .task { padding: 14px; gap: 8px; flex-wrap: wrap; }
  .task > svg { display: none; }
  .meta { gap: 3px 8px; }
  .next { flex-basis: 100%; padding-left: 34px; }
  .copy { min-width: 90px; }
  .meter > span { width: 30px; }
}
@container (max-width: 420px) {
  .task { display: grid; grid-template-columns: auto 1fr auto; align-items: start; }
  .phase { grid-column: 2 / 3; display: flex; align-items: center; }
  .copy { grid-column: 2 / -1; }
  .next { grid-column: 3; padding: 0; align-self: center; }
}
</style>
