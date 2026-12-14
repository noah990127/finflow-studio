<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { Lightbulb } from 'lucide-vue-next'
import type { Directory } from './types'
import { get } from './api'
import { inScope, message, person } from './formSupport'

const props = defineProps<{
  tenant: string; directory: Directory; unitId: string; projectId: string; query: string; excluded?: string[]; disabled?: boolean
}>()
const value = defineModel<string>({ required: true })
const options = computed(() => inScope(props.directory, props.unitId, props.projectId)
  .filter(m => !props.excluded?.includes(m.username))
  .map(m => ({ value: m.username, label: [m.displayName, m.username, m.position].filter(Boolean).join(' · ') })))
type Candidate = { username: string; reason: string; load: number }
const candidates = ref<Candidate[]>([])
const failure = ref('')
const selected = computed(() => candidates.value.find(c => c.username === value.value))
watch(() => [props.tenant, props.unitId, props.projectId, props.query], (_, __, invalidate) => {
  candidates.value = []
  failure.value = ''
  let active = true
  const timer = window.setTimeout(async () => {
    try {
      const result = await get<Candidate[]>(props.tenant, '/suggest', {
        unitId: props.unitId, projectId: props.projectId, q: props.query.trim().slice(0, 160),
      })
      if (active) candidates.value = result.filter(c => options.value.some(o => o.value === c.username))
    } catch (error) {
      if (active) failure.value = message(error)
    }
  }, 350)
  invalidate(() => { active = false; window.clearTimeout(timer) })
}, { immediate: true })
</script>

<template>
  <div class="tf-field">
    <span>负责人</span>
    <el-select-v2 :model-value="value || undefined" :disabled="disabled" clearable filterable :options="options"
      aria-label="负责人" placeholder="输入姓名或账号查找" no-data-text="本范围内没有可选成员"
      no-match-text="未找到成员" @update:model-value="value = $event || ''" />
    <small v-if="value && !options.some(o => o.value === value)" class="tf-error">该成员不在当前范围，请重新选择</small>
    <small v-else-if="selected" class="tf-meta">{{ selected.reason }}</small>
    <div v-else-if="!value && candidates.length" class="tf-row tf-meta">
      <Lightbulb :size="14" />建议
      <button v-for="c in candidates" :key="c.username" type="button" class="tf-link" :title="c.reason"
        :disabled="disabled" @click="value = c.username">{{ person(directory, c.username) }} · 在办 {{ c.load }}</button>
    </div>
    <small v-else-if="!value && failure" class="tf-meta">暂时无法推荐 · {{ failure }}</small>
  </div>
</template>
