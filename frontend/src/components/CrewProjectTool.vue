<script setup lang="ts">
import { computed, onBeforeUnmount, ref, shallowRef } from 'vue'
import { request } from '../api/client'
import { teamReportTools, type TeamReport, type TeamReportProject, type TeamReportTool } from '../domain/agentCrewRun'

type Options = { projects: TeamReportProject[]; tools: { name: TeamReportTool; label: string }[] }
const props = defineProps<{ root: string; team: boolean; disabled: boolean }>()
const report = defineModel<TeamReport>()
const options = shallowRef<Options>()
const controller = new AbortController()
const loading = ref(false)
const issue = ref('')
const index = ref(-1)
const project = computed(() => options.value?.projects[index.value])
const selected = computed(() => options.value?.tools.find(tool => tool.name === report.value?.tool))
const expanded = ref(!!report.value)
function toggle(event: Event) {
  expanded.value = (event.currentTarget as HTMLDetailsElement).open
  if (expanded.value) void load()
}

async function load() {
  if (loading.value || options.value) return
  loading.value = true
  issue.value = ''
  try {
    const data = await request<Options>(props.root + '/project-tools', { signal: controller.signal })
    if (controller.signal.aborted) return
    options.value = { ...data, tools: data.tools.filter(tool => teamReportTools.includes(tool.name)) }
    const active = report.value
    index.value = active ? data.projects.findIndex(p => p.tenantId === active.tenantId && p.projectId === active.projectId
      && p.version === active.version && p.access === active.access) : data.projects.length === 1 ? 0 : -1
    if (active && (index.value < 0 || !selected.value)) {
      report.value = undefined
      issue.value = '项目授权有变化，请重新选择。'
    }
  } catch (error) {
    if (!controller.signal.aborted) issue.value = error instanceof Error ? error.message : '无法读取项目，请重试。'
  } finally { loading.value = false }
}
function pick(event: Event) {
  const tool = options.value?.tools.find(t => t.name === (event.target as HTMLSelectElement).value)
  const p = project.value
  report.value = p && tool ? {
    tenantId: p.tenantId, projectId: p.projectId, access: p.access, version: p.version, tool: tool.name,
  } : undefined
}
onBeforeUnmount(() => controller.abort())
</script>

<template>
  <details class="project-tool" :open="expanded" @toggle="toggle">
    <summary>
      <template v-if="selected && project">项目统计 · {{ selected.label }}<span class="collapsed"> · {{ project.projectName }}</span></template>
      <template v-else>使用团队项目统计（可选）</template>
    </summary>
    <p v-if="issue" role="alert">{{ issue }}
      <button v-if="!options" type="button" :disabled="disabled || loading" @click="load">重试</button>
    </p>
    <p v-if="loading" role="status">正在读取可用项目…</p>
    <p v-else-if="options && !options.projects.length">
      {{ team ? '当前任务没有可读取统计的启用项目。' : '当前账号暂无可见的启用项目。' }}
    </p>
    <template v-else-if="options">
      <label v-if="options.projects.length > 1">团队项目
        <select v-model="index" :disabled="disabled" aria-label="选择团队项目" @change="report = undefined">
          <option :value="-1">选择一个项目</option>
          <option v-for="(item, i) in options.projects" :key="item.tenantId + '/' + item.projectId" :value="i">
            {{ item.tenantName }} · {{ item.projectName }}
          </option>
        </select>
      </label>
      <template v-if="project">
        <p>{{ project.tenantName }} · {{ project.projectName }} · {{ project.access === 'MANAGE' ? '管理范围' : '成员可见范围' }}</p>
        <label>授权统计
          <select :value="report?.tool || ''" :disabled="disabled" aria-label="授权项目统计" @change="pick">
            <option value="">不使用项目统计</option>
            <option v-for="item in options.tools" :key="item.name" :value="item.name">{{ item.label }}</option>
          </select>
        </label>
        <p>仅将本次统计的时间和数量发给模型。成果可能包含这些数字。{{ project.access === 'MEMBER' ? '只统计你可见的任务或手工目标。' : '' }}</p>
      </template>
    </template>
  </details>
</template>

<style scoped>
.project-tool { overflow-wrap: anywhere; }
details[open] .collapsed { display: none; }
summary { display: list-item; color: #165eb6; padding: 8px 0; cursor: pointer; }
label { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
select { min-width: 0; width: 100%; box-sizing: border-box; flex: 1 1 175px; max-width: 100%; min-height: 36px;
  padding: 5px 8px; border: 1px solid #c2cedd; border-radius: 7px; background: white; text-overflow: ellipsis; }
p { margin: 6px 0; }
p[role=alert] { color: #a53030; }
button { min-height: 36px; color: #165eb6; border: none; background: transparent; cursor: pointer; }
:focus-visible { outline: 2px solid #215fc8; outline-offset: 2px; }
</style>
