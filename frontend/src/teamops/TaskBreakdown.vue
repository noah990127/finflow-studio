<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ChevronRight } from 'lucide-vue-next'
import { indexUnits } from './directory'
import { namesOf, scopeOf } from './labels'
import { executionProgress, type Directory, type Group, type TaskScope } from './types'
import TeamPager from './TeamPager.vue'
const props = defineProps<{ directory: Directory; groups: Group[]; unitId?: string }>()
defineEmits<{ drill: [scope: TaskScope, filter: string] }>()
const dimensions = { unit: '部门', project: '项目', owner: '负责人' }
const dimension = ref<Group['dimension']>('unit')
const names = computed(() => namesOf(props.directory))
const paths = computed(() => indexUnits(props.directory.units, []))
const order = computed(() => props.groups
  .filter(group => group.dimension === dimension.value)
  .filter(group => {
    if (dimension.value !== 'unit' || !props.unitId || props.unitId === '~') return true
    const row = paths.value.rows.find(unit => unit.id === group.unitId)
    return group.unitId === props.unitId || row?.ancestors.includes(props.unitId)
  })
  .sort((a, b) => b.risk - a.risk || b.total - a.total || names.value.group(a).localeCompare(names.value.group(b), 'zh-CN')))
const page = ref(1)
const size = 8
const visible = computed(() => order.value.slice((page.value - 1) * size, page.value * size)
  .map(item => ({ item, progress: executionProgress(item) })))
watch([dimension, () => props.unitId], () => { page.value = 1 })
watch(order, rows => { if (rows.length <= (page.value - 1) * size) page.value = 1 })
function name(group: Group) {
  if (group.dimension !== 'unit') return names.value.group(group)
  return group.unitId ? paths.value.labels.get(group.unitId) || names.value.group(group) : '组织直属'
}
</script>
<template>
  <aside class="team-box">
    <header>
      <h2 class="team-heading">进展分布</h2>
      <div>
        <button v-for="(label,key) in dimensions" :key="key" type="button"
          :aria-pressed="key === dimension" @click="dimension = key">{{ label }}</button>
      </div>
    </header>
    <p class="team-muted">
      进展按正式任务等权平均，按风险数量排序。{{ dimension === 'unit' ? '上级已包含下级。' : '' }}
    </p>
    <div v-if="!visible.length" class="team-empty">当前范围暂无任务</div>
    <article v-for="{item, progress} in visible" :key="item.unitId + item.projectId + item.owner">
      <button class="group" @click="$emit('drill', scopeOf(item), 'ALL')" :title="'查看' + name(item) + '的全部 ' + item.total + ' 项任务'">
        <span class="main"><strong>{{ name(item) }}</strong><ChevronRight :size="14"/></span>
        <span class="sub">
          <span class="bar"><i :style="{width: (progress ?? 0) + '%'}"/></span>
          <b>{{ progress == null ? '—' : progress + '%' }}</b>
          <span>已验收 {{ item.accepted }} / {{ item.formal }}</span>
        </span>
      </button>
      <button v-if="item.risk" class="risk" :aria-label="name(item) + '有 ' + item.risk + ' 项风险任务'" @click="$emit('drill', scopeOf(item), 'RISK')">
        {{ item.risk }} 风险
      </button>
    </article>
    <TeamPager :page="page" :size="size" :total="order.length" @change="page = $event"/>
  </aside>
</template>
<style scoped>
aside { align-self: start; padding: 17px 19px 6px; }
header, header > div, article, .main, .sub { display: flex; align-items: center; }
header { justify-content: space-between; gap: 10px; flex-wrap: wrap; }
header > div { border-radius: 7px; padding: 3px; background: #f1f4f9; }
header button { border: 0; border-radius: 5px; padding: 4px 9px; font-size: 12px; background: transparent; color: #62738e; }
header button[aria-pressed="true"] { background: #fff; color: #215fc8; font-weight: 650; box-shadow: 0 1px 4px #253f6614; }
p { font-size: 12px; margin: 12px 0; line-height: 1.7; }
article { border-top: 1px solid #edf1f5; gap: 16px; }
.group { flex: 1; min-width: 0; background: none; text-align: left; border: 0; padding: 15px 0; }
.group:hover { color: #215fc8; }
.main { gap: 5px; }
.main strong { overflow: hidden; font-weight: 580; text-overflow: ellipsis; white-space: nowrap; }
.main svg { color: #8a99ae; flex-shrink: 0; }
.sub { font-size: 12px; gap: 5px 8px; color: #5a6c86; margin-top: 7px; font-variant-numeric: tabular-nums; flex-wrap: wrap; overflow-wrap: anywhere; }
.sub b { color: #215fc8; font-weight: 580; }
.bar { display: block; max-width: 150px; flex: 1 0 32px; height: 5px; overflow: hidden; background: #e7edf5; border-radius: 8px; }
.bar i { display: block; background: #3674d4; height: 100%; border-radius: 8px; }
.risk { border: 0; color: #ad4929; background: #fff2eb; font-size: 12px; padding: 4px 7px; border-radius: 5px; max-width: 40%; overflow-wrap: anywhere; }
.risk:hover { color: #923411; background: #ffe4d5; }
</style>
