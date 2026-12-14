<script setup lang="ts">
import { computed } from 'vue'
import { unitPath } from './formSupport'
import { indexUnits } from './directory'
import type { Directory } from './types'

const props = defineProps<{ directory: Directory; fixed?: boolean; disabled?: boolean }>()
const unitId = defineModel<string>('unitId', { required: true })
const projectId = defineModel<string>('projectId', { required: true })
const all = computed(() => ['ADMIN', 'LEADER'].includes(props.directory.tenant.role))
const unitOptions = computed(() => indexUnits(props.directory.units, []).rows
  .filter(u => all.value || props.directory.managedUnits.includes(u.id))
  .map(u => ({ value: u.id, label: u.path })))
const projectOptions = computed(() => props.directory.projects
  .filter(p => all.value || props.directory.managedProjects.includes(p.id) || props.directory.managedUnits.includes(p.unitId))
  .map(p => ({ value: p.id, label: p.name })))
const project = computed(() => props.directory.projects.find(p => p.id === projectId.value))

function setProject(value?: string) {
  projectId.value = value || ''
  if (!value) return
  unitId.value = props.directory.projects.find(p => p.id === value)?.unitId || ''
}
</script>

<template>
  <p v-if="fixed" class="tf-meta">{{ unitPath(directory, unitId) }}<template v-if="project"> · {{ project.name }}</template></p>
  <div v-else class="tf-grid">
    <div class="tf-field"><span>归属组织</span>
      <el-select-v2 :model-value="unitId || undefined" :disabled="!!project || disabled" :clearable="all" filterable
        :options="unitOptions" :placeholder="project || all ? unitPath(directory, unitId) : '选择部门或团队'"
        aria-label="归属组织" no-data-text="暂无可管理的组织" no-match-text="未找到组织" @update:model-value="unitId = $event || ''" />
    </div>
    <div class="tf-field"><span>关联项目</span>
      <el-select-v2 :model-value="projectId || undefined" :disabled="disabled" clearable filterable
        :options="projectOptions" placeholder="可不关联项目" aria-label="关联项目"
        no-data-text="暂无可管理的项目" no-match-text="未找到项目" @update:model-value="setProject" />
    </div>
  </div>
</template>
