<script setup lang="ts">
import { computed, nextTick, ref, shallowRef, watch } from 'vue'
import { get } from './api'
import { message } from './formSupport'
import { dateTime } from './labels'
import { actions, quantity, remaining, type Entry, type Objective } from './objectives'
import TeamPager from './TeamPager.vue'

const props = defineProps<{
  tenant: string; path: string; item: Objective; revision: number; person: (id: string) => string
}>()
const expanded = ref(false)
const details = ref<HTMLDetailsElement>()
const page = ref(1)
const retry = ref(0)
const failure = ref('')
type History = {
  items: Entry[]; total: number
  deadline?: { actual: number | null; gap: number | null; target: number; dueAt: string } | null
}
const history = shallowRef<History>()
const deadline = computed(() => history.value?.deadline)
function toggle(event: Event) {
  expanded.value = (event.currentTarget as HTMLDetailsElement).open
  if (!expanded.value) page.value = 1
}

watch([expanded, page, retry, () => props.revision, () => props.item.version, () => props.item.actual],
  async ([open, selected], previous, invalidate) => {
    let current = true
    invalidate(() => { current = false })
    if (!open || selected !== previous[1]) history.value = undefined
    if (!open) return
    failure.value = ''
    try {
      const path = props.path + '/' + encodeURIComponent(props.item.id) + '/history'
      const result = await get<History>(props.tenant, path, { page: selected })
      if (!current) return
      const opening = !history.value
      history.value = result
      if (opening) {
        await nextTick()
        if (current) details.value?.scrollIntoView({ block: 'nearest' })
      }
    } catch (e) {
      if (current) { history.value = undefined; failure.value = message(e) }
    }
  })
</script>

<template>
  <details ref="details" @toggle="toggle">
    <summary>依据与历史</summary>
    <p v-if="failure" role="alert" class="tf-error">{{ failure }} <button class="tf-link" @click="retry++">重试</button></p>
    <p v-else-if="!history" role="status">正在读取记录…</p>
    <template v-else>
      <div v-if="deadline" class="deadline">
        <p v-if="deadline.actual == null || deadline.gap == null">截止前没有填报记录，无法计算到期差距。</p>
        <p v-else>
          截止时实际值 <strong>{{ quantity(deadline.actual, item.unit) }}</strong> · 目标 {{ quantity(deadline.target, item.unit) }}
          · {{ remaining({ baseline: item.baseline, target: deadline.target, gap: deadline.gap, unit: item.unit }) }}
        </p>
        <p class="ux-caption">{{ dateTime(deadline.dueAt) }} 截止 · 按当前目标日期前最后一次数据计算</p>
      </div>
      <ol>
        <li v-for="entry in history.items" :key="entry.taskId || entry.version">
          <p><strong>{{ actions[entry.action] }}</strong> · {{ person(entry.actor) }} · {{ dateTime(entry.createdAt) }}</p>
          <p v-if="entry.action === 'CREATE' || entry.action === 'EDIT'">
            {{ entry.name }} · 基线 {{ quantity(entry.baseline, entry.unit) }} · 目标 {{ quantity(entry.target, entry.unit) }}
            · {{ dateTime(entry.dueAt) }} 截止<span v-if="entry.reporter"> · {{ person(entry.reporter) }} 填报</span>
          </p>
          <p v-if="item.source === 'MANUAL' && !entry.hasReport">当时尚无实测值</p>
          <p v-else>实际值 {{ quantity(entry.actual, entry.unit) }}<span v-if="entry.action === 'REPORT'"> · 数据时间 {{ dateTime(entry.observedAt) }}</span></p>
          <p v-if="entry.evidence" class="tf-pre">{{ entry.evidence }}</p>
          <p class="ux-caption">版本 {{ entry.version }}<span v-if="entry.taskId"> · 任务编号 {{ entry.taskId }}</span></p>
        </li>
      </ol>
      <TeamPager :page="page" :total="history.total" :size="50" @change="page = $event" />
    </template>
  </details>
</template>

<style scoped>
details { min-width: 0; }
details[open] { width: 100%; }
summary { min-height: 36px; padding: 7px 0; }
.deadline { display: grid; gap: 4px; margin-bottom: 12px; }
ol { list-style: none; padding: 0 12px; background: var(--surface-subtle); border-radius: 8px; max-height: 40dvh; overflow: auto; }
li { padding: 12px 0; display: grid; gap: 4px; }
li + li { border-top: 1px solid var(--line); }
</style>
