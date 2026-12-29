<script setup lang="ts">
import { computed, onBeforeUnmount, ref, shallowRef } from 'vue'
import AgentCrewEditor from '../components/AgentCrewEditor.vue'
import { request } from '../api/client'
import type { TaskRef } from './personal'
import { message } from './formSupport'

type Project = {
  tenantId: string; tenantName: string; projectId: string; projectName: string
  enabled: boolean; changed: boolean; revision: string
}
type Activity = { tenantId: string; projectId: string; taskId: string; title: string; status: string; reason: string }
type View = { members: string[]; projects: Project[]; activity: Activity[] }
const emit = defineEmits<{ inspect: [target: TaskRef] }>()
const endpoint = '/api/assistant/task-auto-drafts'
const view = shallowRef<View>()
const manage = ref(false), issue = ref(''), busy = ref(false)
const filter = ref('')
const pending = shallowRef<Project>()
const controller = new AbortController()
onBeforeUnmount(() => controller.abort())
const enabled = computed(() => view.value?.projects.filter(p => p.enabled).length || 0)
const projects = computed(() => view.value?.projects.filter(p => (p.tenantName + ' ' + p.projectName)
  .toLowerCase().includes(filter.value.trim().toLowerCase())) ?? [])
const labels: Record<string, string> = {
  SUCCEEDED: '待你审核', STALE: '任务有变化，请核对', CANCELED: '已停止', RUNNING: '准备中', FAILED: '执行中断，请查看', REMOVED: '记录已删除',
}

async function reload(project?: Project, enable = false) {
  if (busy.value || (enable && pending.value !== project)) return
  busy.value = true
  pending.value = undefined
  issue.value = ''
  const body = project && { tenantId: project.tenantId, projectId: project.projectId,
    revision: project.revision, enabled: enable, confirmed: true }
  try {
    view.value = await request<View>(endpoint, {
      cache: 'no-store', signal: controller.signal, method: body ? 'POST' : 'GET', body: body ? JSON.stringify(body) : undefined,
    })
  } catch (e) {
    view.value = undefined
    if (!controller.signal.aborted) issue.value = message(e)
  } finally { busy.value = false }
}

function toggle(event: Event) {
  if ((event.target as HTMLDetailsElement).open) void reload()
  else pending.value = undefined
}
</script>

<template>
  <details class="tf-form automatic-drafts" @toggle="toggle">
    <summary>认领后自动准备草稿{{ enabled ? ' · 已开启 ' + enabled + ' 个项目' : '' }}</summary>
    <div class="scope">
      <div class="tf-row tf-between">
        <strong>由我的 AI 成员准备，交给我审核</strong>
        <button type="button" class="tf-link" :disabled="busy" @click="reload()">刷新记录</button>
      </div>
      <p v-if="issue" role="alert" class="tf-error">{{ issue }}</p>
      <p v-if="busy" role="status">核对项目与授权…</p>
      <template v-if="view">
        <p>仅匹配开启后你在该项目新认领的任务。只使用任务正文和验收要求，不查私有资料、不回写进度、不代你提交。任务需外部材料时，请手动委派。</p>
        <div class="tf-row">
          <span>{{ view.members.length ? view.members.join('、') : '请先添加一位 AI 成员' }}</span>
          <button type="button" class="tf-link" :disabled="busy" @click="manage = true">
            {{ view.members.length ? '管理 AI 成员' : '添加 AI 成员' }}
          </button>
        </div>
        <p v-if="!view.projects.length">暂无你参与的进行中项目。</p>
        <input v-if="view.projects.length > 4" v-model="filter" type="search" aria-label="筛选自动准备项目"
          placeholder="按组织或项目筛选" @input="pending = undefined"/>
        <p v-if="view.projects.length && !projects.length">没有匹配的项目。</p>
        <div v-for="item in projects" :key="item.tenantId + '/' + item.projectId" class="scope-row">
          <div class="tf-row tf-between">
            <strong>{{ item.tenantName }} · {{ item.projectName }}</strong>
            <button v-if="item.enabled || item.changed" class="tf-link" type="button" :disabled="busy"
              @click="reload(item)">{{ item.enabled ? '暂停自动准备' : '移除旧授权' }}</button>
            <button v-if="!item.enabled && pending !== item" class="tf-link" type="button"
              :disabled="busy || !view.members.length" @click="pending = item">{{ item.changed ? '重新授权' : '开启自动准备' }}</button>
          </div>
          <p v-if="item.changed">项目、身份或成员已变化，原授权已失效。</p>
          <div v-if="pending === item">
            <p>允许站点模型匹配以上成员并在你的个人项目中起草。24 小时内最多匹配 20 项，同时最多 2 项。暂停将停止排队和进行中的自动准备，保留已完成成果。</p>
            <div class="tf-row">
              <button class="tf-btn primary" type="button" :disabled="busy" @click="reload(item, true)">确认授权此项目</button>
              <button class="tf-link" type="button" @click="pending = undefined">取消</button>
            </div>
          </div>
        </div>
        <template v-if="view.activity.length">
          <strong>最近的进行中任务</strong>
          <button v-for="row in view.activity" :key="row.tenantId + '/' + row.taskId" type="button"
            class="tf-link task" @click="emit('inspect', { tenantId: row.tenantId, id: row.taskId })">
            {{ row.title }} · {{ labels[row.status] || row.reason }}
          </button>
        </template>
      </template>
    </div>
  </details>
  <Teleport to="body"><AgentCrewEditor v-if="manage" manage-only @close="manage = false; reload()"/></Teleport>
</template>

<style scoped>
.automatic-drafts { margin: -4px 0 12px; overflow-wrap: anywhere; }
.automatic-drafts summary { cursor: pointer; min-height: 34px; padding-block: 6px; }
.scope { padding: 12px; display: grid; gap: 8px; grid-template-columns: minmax(0,1fr); border-radius: 10px; background: var(--surface-subtle); }
.scope p { margin: 0; }
.scope .tf-row > * { min-width: 0; }
.scope-row { border-top: 1px solid var(--line); padding-top: 6px; }
.task { text-align: left; white-space: normal; }
</style>
