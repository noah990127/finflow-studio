<script setup lang="ts">
import { onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { RefreshCw } from 'lucide-vue-next'
import { get, post } from './api'
import { message } from './formSupport'
import type { TaskRef } from './personal'
import { personalWeekRequest, verifiedWeekly, weeklyLabel, weeklyTeam } from './personalWeekly'
import type { Brief, Tenant } from './types'
import WorkReportCard from './WorkReportCard.vue'

const props = defineProps<{ actor: string; revision?: string }>()
const emit = defineEmits<{ close: []; open: [task: TaskRef] }>()
const teams = shallowRef<Tenant[]>([])
const selection = ref<string>()
const report = shallowRef<Brief>()
const busy = ref(false)
const issue = ref('')
let sequence = 0

async function load(refreshTeams = true) {
  const token = ++sequence
  busy.value = true
  issue.value = ''
  try {
    const list = refreshTeams ? await get<Tenant[]>('', '/tenants') : teams.value
    if (token !== sequence) return
    const team = weeklyTeam(list, selection.value)
    teams.value = list
    if (!team) {
      report.value = undefined
      selection.value = ''
      return
    }
    selection.value = team.id
    const result = await post<Brief>(team.id, '/brief', personalWeekRequest)
    if (token === sequence) report.value = verifiedWeekly(result, team)
  } catch (error) {
    if (token !== sequence) return
    const status = (error as {status?: number}).status
    if (status === 401 || status === 403 || status === 404) {
      teams.value = []
      selection.value = ''
      report.value = undefined
    }
    issue.value = message(error)
  } finally {
    if (token === sequence) busy.value = false
  }
}
function select(event: Event) {
  selection.value = (event.target as HTMLSelectElement).value
  report.value = undefined
  void load(false)
}
function openTask(id: string) {
  if (selection.value && report.value && !busy.value && !issue.value)
    emit('open', { tenantId: selection.value, id })
}
function close() {
  sequence++
  report.value = undefined
  emit('close')
}
watch(() => props.actor, close, { flush: 'sync' })
watch(() => props.revision, (next, previous) => {
  if (!props.actor || (previous && !next)) return close()
  void load()
}, { immediate: true })
onBeforeUnmount(() => { sequence++ })
</script>

<template>
  <el-drawer :model-value="true" title="我的周报" class="tf-drawer" append-to-body
    size="min(730px, 100vw)" @close="close">
    <section class="personal-weekly ux-surface" data-testid="personal-weekly" :aria-busy="busy">
      <div class="tools">
        <label v-if="teams.length > 1 || (teams.length && !selection)">
          团队
          <select :value="selection" aria-label="周报团队" @change="select">
            <option value="" disabled>选择团队</option>
            <option v-for="team in teams" :key="team.id" :value="team.id">{{ weeklyLabel(team, teams) }}</option>
          </select>
        </label>
        <span v-else class="ux-caption">只生成本人草稿，不自动发送。</span>
        <button class="team-link" type="button" :disabled="busy" @click="load()">
          <RefreshCw :size="15" aria-hidden="true"/>刷新周报
        </button>
      </div>
      <p v-if="issue" role="alert" class="team-alert">{{ issue }}
        <button type="button" class="team-link" @click="load()">重试</button>
      </p>
      <p v-else-if="busy" role="status">正在核对近七天与我相关的任务…</p>
      <p v-else-if="!teams.length">尚未加入团队。加入后可在这里汇总与我相关的任务。</p>
      <p v-else-if="!selection">请选择一个团队，单独生成近七天的本人周报。草稿不会自动发送。</p>
      <!-- Preserve the private editor across same-team refreshes. Its copy is a
           separate snapshot, and switching teams never reuses it. -->
      <WorkReportCard v-if="report && selection" v-show="!busy && !issue" :key="selection"
        :brief="report" :tenant="selection" :actor="actor"
        @open="openTask"/>
    </section>
  </el-drawer>
</template>

<style scoped>
.personal-weekly { min-width:0; overflow-wrap:anywhere }
.tools, label { display:flex; align-items:center; gap:8px; flex-wrap:wrap; min-width:0 }
.tools { justify-content:space-between }
label { flex:1 1 220px; color:var(--text-body) }
select { flex:1; min-width:0; max-width:100%; background:white; color:var(--text-strong);
  min-height:36px; padding:5px 8px; border:1px solid #cad8eb; border-radius:8px }
.team-link { min-height:36px; cursor:pointer }
:is(select,button):focus-visible { outline:2px solid #215fc8; outline-offset:2px }
</style>
