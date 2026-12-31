<script setup lang="ts">
import { computed, nextTick, ref, watch } from 'vue'
import { ArrowLeft, ArrowUpRight, Building2, Folder, Link2, Search, UserRound, Zap } from 'lucide-vue-next'
import { canAssignTasks, choicesFor, type Choice, type Destination } from './teamShortcuts'
import type { Directory } from './types'

const props = defineProps<{ directory: Directory; admin: boolean; connections: boolean }>()
const emit = defineEmits<{ close: []; back: []; choose: [target: Destination] }>()
const icons = { person: UserRound, unit: Building2, action: Zap, project: Folder, query: Search }
const text = ref('')
const input = ref<HTMLInputElement>()
const results = ref<HTMLElement>()
const count = ref(12)
const all = computed(() => choicesFor(props.directory, props.admin, text.value, props.connections))
const visible = computed(() => all.value.slice(0, count.value))
watch([text, () => props.directory], () => { count.value = 12; results.value?.scrollTo(0, 0) })
watch(() => props.connections, () => {
  text.value = ''
  void nextTick(() => input.value?.focus())
})
function go(row: Choice) {
  if (all.value.includes(row)) emit('choose', row.target)
}
function keys(e: KeyboardEvent) {
  if (e.isComposing || e.ctrlKey || e.metaKey || e.altKey) return
  if (e.key === 'Enter' && e.target === input.value && text.value.trim() && visible.value[0]) {
    e.preventDefault()
    go(visible.value[0])
  }
  if (!['ArrowDown', 'ArrowUp'].includes(e.key) || !input.value || !results.value) return
  const rows = [input.value, ...results.value.querySelectorAll<HTMLButtonElement>('button')]
  const current = rows.indexOf(e.target as HTMLInputElement)
  if (current < 0) return
  e.preventDefault()
  rows[(current + (e.key === 'ArrowDown' ? 1 : -1) + rows.length) % rows.length]?.focus()
}
</script>

<template>
  <el-dialog :model-value="true" :title="connections ? '选择要连接的项目' : '快速查找'" append-to-body align-center
    width="min(580px,95vw)" :before-close="() => emit('close')" @opened="input?.focus()">
    <div class="ux-surface finder" @keydown="keys">
      <div class="lookup">
        <Search :size="17"/>
        <input ref="input" v-model="text" maxlength="200" type="search" autocomplete="off" autofocus
          :aria-label="connections ? '搜索可管理的项目' : '查找团队工作'"
          :placeholder="connections ? '输入项目名称或负责人' : canAssignTasks(directory) ? '搜索任务、人名、项目，或输入「绑定例会」' : '搜索任务、人名、项目，或输入「我的周报」'">
      </div>
      <div class="caption ux-caption" role="status">
        <span>{{ directory.tenant.name }}</span>
        <span>{{ !text.trim() && !connections ? '常用操作' : all.length + ' 个选项' }}</span>
      </div>
      <div ref="results" class="choices">
        <button v-for="row in visible" :key="row.key" class="choice" @click="go(row)">
          <component :is="connections ? Link2 : icons[row.type]" :size="17"/>
          <span><strong>{{ row.label }}</strong><small class="ux-caption">{{ row.detail }}</small></span>
          <ArrowUpRight :size="15"/>
        </button>
        <p v-if="!visible.length">没有匹配的可管理项目。请核对名称和项目权限。</p>
        <button v-if="all.length > count" class="team-link" @click="count += 24">显示更多</button>
      </div>
      <button v-if="connections" class="team-link back" @click="emit('back')"><ArrowLeft :size="14"/>返回查找</button>
      <p v-else class="tip ux-caption">用 ↑ ↓ 选择，回车打开。只查当前组织内你有权查看的内容。</p>
    </div>
  </el-dialog>
</template>

<style scoped>
.finder { color: var(--text-body); display: flex; flex-direction: column; max-height: 70dvh; gap: 10px; overflow-wrap: anywhere; }
.lookup, .choice, .caption { display: flex; align-items: center; gap: 12px; }
.lookup { padding: 0 12px; color: #557699; border: 1px solid #c4d3e7; border-radius: 10px; flex: none; }
.lookup:focus-within { border-color: #6699ed; box-shadow: var(--focus-ring); }
.lookup input { width: 100%; min-width: 0; height: 44px; border: none; padding: 0; background: none; outline: none; color: var(--text-strong); font-size: var(--font-body,14px); }
.caption { justify-content: space-between; padding: 0 4px; }
.caption span:last-child, .choice svg { flex: none; }
.choices { min-height: 0; overflow: auto; overscroll-behavior: contain; padding: 2px; }
.choice { width: 100%; border: 0; border-radius: 9px; background: transparent; text-align: left; padding: 9px; color: #42618e; }
.choice span { flex: 1; min-width: 0; }
.choice strong { color: var(--text-strong); font-size: var(--font-body,14px); font-weight: 550; }
.choice small { display: block; margin-top: 2px; color: #61728a; }
.choice:hover, .choice:focus-visible, .finder:has(input:focus:not(:placeholder-shown)) .choice:first-child { background: #edf4ff; }
.finder button:focus-visible { outline: 2px solid #215fc8; outline-offset: -2px; }
.finder .team-link { min-height: 36px; padding: 4px; }
.back { align-self: flex-start; flex: none; }
.tip { margin: 0; border-top: 1px solid #e6eaf1; padding: 10px 4px 0; }
@media(max-width:540px) { .tip { display: none; } .lookup { gap: 6px; padding: 0 8px; } }
</style>
