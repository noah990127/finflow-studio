<script setup lang="ts">
import { computed, ref, shallowRef, watch } from 'vue'
import { ChevronRight } from 'lucide-vue-next'
import { get } from './api'
import { dateTime, filterLabels, namesOf, statusLabels } from './labels'
import { executionProgress, progressTotals, type Directory, type TaskPage } from './types'
import { message } from './formSupport'

const props = defineProps<{ directory: Directory; projectId: string; revision: number }>()
defineEmits<{ close: []; task: [id: string] }>()
const names = computed(() => namesOf(props.directory))
const filters = ['OPEN', 'PRIORITY', 'RISK', 'WAITING_REPLY', 'ACCEPTED']
const filter = ref('OPEN')
const result = shallowRef<TaskPage>()
const error = ref('')
const retry = ref(0)
const totals = computed(() => progressTotals(result.value?.groups ?? []))
const progress = computed(() => executionProgress(totals.value))
watch([() => props.projectId, filter, () => props.revision, retry], async ([projectId, selected], previous, invalidate) => {
  let active = true
  invalidate(() => { active = false })
  if (projectId !== previous[0] || selected !== previous[1]) result.value = undefined
  error.value = ''
  if (!projectId || !props.directory.managedProjects.includes(projectId)) return
  try {
    const data = await get<TaskPage>(props.directory.tenant.id, '/tasks', { projectId, filter: selected, size: 8 })
    if (active) result.value = data
  } catch (e) {
    if (active) { result.value = undefined; error.value = message(e) }
  }
}, { immediate: true })
</script>

<template>
  <el-dialog :model-value="true" append-to-body title="会前简报" width="min(580px, 94vw)" align-center
    :before-close="() => $emit('close')">
    <section class="tf-form ux-surface prep">
      <h3 class="ux-section-title">{{ names.project(projectId) }}</h3>
      <p v-if="error" class="tf-error" role="alert">{{ error }} <button class="tf-link" @click="retry++">重试</button></p>
      <p v-else-if="!result" role="status">正在汇总项目进展…</p>
      <template v-else>
        <p>总进展 {{ progress == null ? '—' : progress + '%' }}　已验收 {{ totals.accepted }} / {{ totals.formal }} 项</p>
        <div class="tf-row">
          <button v-for="item in filters" :key="item" class="tf-btn" :class="{ primary: filter === item }"
            :aria-pressed="filter === item" @click="filter = item">{{ filterLabels[item] }} {{ result.counts[item] }}</button>
        </div>
        <p v-if="!result.items.length">当前项目暂无「{{ filterLabels[filter] }}」事项。</p>
        <p v-else class="ux-caption">截至 {{ dateTime(result.asOf) }} · 仅汇总你可见的项目任务，当前显示 {{ result.items.length }} / {{ result.total }} 项</p>
        <button v-for="item in result.items" :key="item.id" class="entry" @click="$emit('task', item.id)">
          <strong>{{ item.title }}</strong>
          <span>{{ names.person(item.owner) }} · {{ statusLabels[item.status] }}<template v-if="item.dueAt"> · {{ dateTime(item.dueAt) }} 截止</template></span>
          <span v-if="item.lastNote" class="note">{{ item.lastNote }}</span>
          <ChevronRight :size="16" />
        </button>
      </template>
    </section>
  </el-dialog>
</template>

<style scoped>
.prep { display: grid; gap: 8px; max-height: 68dvh; overflow: auto; padding: 3px; }
.entry { min-height: 36px; display: grid; grid-template-columns: minmax(0, 1fr) auto; gap: 4px 8px; text-align: left; background: none; border: 0; border-top: 1px solid var(--el-border-color); padding: 12px 4px; color: var(--text-body); cursor: pointer; }
.entry > * { grid-column: 1; overflow-wrap: anywhere; }
.entry svg { grid-area: 1 / 2 / 3; align-self: center; }
.entry:hover { background: var(--surface-hover); }
.note { display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden; }
</style>
