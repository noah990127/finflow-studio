<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { History } from 'lucide-vue-next'
import { get } from './api'
import { indexUnits } from './directory'
import { message, timeZone, toInstant } from './formSupport'
import { namesOf, roleLabels } from './labels'
import type { Directory, Member, Project, Unit } from './types'

interface Revision {
  version: number
  actor: string
  effectiveAt: string
  until?: string
  snapshot: Member | Project | Unit
}
type Timeline = { items: Revision[], more: boolean }

const props = defineProps<{ directory: Directory }>()
const open = ref(false)
const kind = ref<'member' | 'unit' | 'project'>('member')
const key = ref('')
const at = ref('')
const revisions = ref<Revision[]>([])
const more = ref(false)
const loading = ref(false)
const failure = ref('')
let epoch = 0
const labels = computed(() => namesOf(props.directory))
const choices = computed(() => {
  const { members, units, projects } = props.directory
  switch (kind.value) {
    case 'unit': return indexUnits(units, []).rows.map(u => ({ label: u.path, value: u.id }))
    case 'project': return projects.map(p => ({ label: p.name + ' · ' + labels.value.unit(p.unitId), value: p.id }))
    default: return members.map(m => ({ label: m.displayName + ' · ' + m.username, value: m.username }))
  }
})
function person(id: string) {
  const name = labels.value.person(id)
  return name === id ? name : name + '（' + id + '）'
}
const clock = new Intl.DateTimeFormat('zh-CN', {
  year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23',
})
async function load(append = false) {
  const marker = ++epoch
  failure.value = ''
  loading.value = false
  if (!append) {
    more.value = false
    revisions.value = []
  }
  if (!open.value || !key.value) return
  loading.value = true
  try {
    // A minute selection includes every change in that minute, including sub-second updates.
    const instant = toInstant(at.value)
    const before = append ? revisions.value.at(-1)?.version : 0
    const result = await get<Timeline>(props.directory.tenant.id, '/org-history', {
      kind: kind.value, key: key.value, before: before || 0,
      at: instant ? instant.replace(':00.000Z', ':59.999999Z') : '',
    })
    if (marker !== epoch) return
    revisions.value = append ? revisions.value.concat(result.items) : result.items
    more.value = result.more
  } catch (err) {
    if (marker !== epoch) return
    failure.value = message(err)
    if ([401,403].includes((err as {status?: number}).status || 0)) revisions.value = []
  } finally { if (marker === epoch) loading.value = false }
}
watch(() => props.directory.tenant.id, () => { open.value = false })
watch(kind, () => { key.value = '' })
watch(open, value => { if (!value) { key.value = ''; at.value = '' } })
watch([open, key, at], () => { void load() })
</script>

<template>
  <button class="team-link" type="button" @click="open = true"><History :size="15" />变更历史</button>
  <el-dialog v-if="open" :model-value="true" title="组织变更历史" width="min(640px, 94vw)" align-center @close="open = false">
    <section class="org-history ux-surface">
      <div class="history-filter">
        <select v-model="kind" aria-label="记录类型" class="team-input">
          <option value="member">成员</option><option value="unit">部门与团队</option><option value="project">项目</option>
        </select>
        <el-select-v2 v-model="key" :options="choices" filterable aria-label="查询对象" placeholder="搜索并选择对象"
          no-data-text="暂无记录" no-match-text="没有匹配的记录" />
      </div>
      <div class="time-filter">
        <label>截至 <input v-model="at" type="datetime-local" class="team-input" /></label>
        <button v-if="at" class="team-link" @click="at = ''">查看最新</button>
      </div>
      <p class="hint">按{{ timeZone }}时间查询，包含选中分钟。关联部门及人员采用当前名称。</p>
      <p v-if="loading" role="status">正在读取历史…</p>
      <div v-else-if="failure" role="alert">{{ failure }} <button class="team-link" @click="load()">重试</button></div>
      <p v-else-if="key && !revisions.length">截至该时间暂无记录。</p>
      <ol v-if="revisions.length">
        <li v-for="entry in revisions" :key="entry.version">
          <strong>第 {{ entry.version }} 版 · {{ clock.format(new Date(entry.effectiveAt)) }} 生效</strong>
          <p class="hint">操作人 {{ person(entry.actor) }} · {{ entry.until ? clock.format(new Date(entry.until)) + ' 失效' : '当前有效' }}</p>
          <template v-if="'username' in entry.snapshot">
            <p>{{ entry.snapshot.displayName }} · {{ entry.snapshot.position || '未指定岗位' }} · {{ roleLabels[entry.snapshot.role] }} · {{ entry.snapshot.enabled ? '已启用' : '已停用' }}</p>
            <p>主部门 {{ labels.unit(entry.snapshot.unitId) }} · 直属上级 {{ entry.snapshot.manager ? person(entry.snapshot.manager) : '未指定' }}</p>
            <p v-if="entry.snapshot.teamIds.length">兼任 {{ entry.snapshot.teamIds.map(labels.unit).join('、') }}</p>
            <p v-if="entry.snapshot.skills.length">技能 {{ entry.snapshot.skills.join('、') }}</p>
          </template>
          <template v-else-if="'parentId' in entry.snapshot">
            <p>{{ entry.snapshot.name }} · {{ entry.snapshot.kind === 'TEAM' ? '团队' : '部门' }} · 上级 {{ labels.unit(entry.snapshot.parentId) }}</p>
          </template>
          <template v-else>
            <p>{{ entry.snapshot.name }} · {{ labels.unit(entry.snapshot.unitId) }} · {{ person(entry.snapshot.owner) }} 负责</p>
            <p v-if="entry.snapshot.plan?.unitIds?.length">参与部门 {{ entry.snapshot.plan.unitIds.map(labels.unit).join('、') }}</p>
            <p v-if="entry.snapshot.plan?.acceptance">验收说明 {{ entry.snapshot.plan.acceptance }}</p>
            <details><summary>项目成员 {{ entry.snapshot.memberIds.length }} 人</summary>{{ entry.snapshot.memberIds.map(person).join('、') }}</details>
          </template>
        </li>
      </ol>
      <button v-if="more && !failure" :disabled="loading" class="team-link" @click="load(true)">查看更早版本</button>
    </section>
  </el-dialog>
</template>

<style scoped>
.org-history { display: grid; gap: 12px; overflow-wrap: anywhere; font-size: 14px; max-height: 70dvh; overflow-y: auto; }
.history-filter { display: grid; grid-template-columns: auto minmax(0,1fr); align-items: center; gap: 8px; }
.time-filter { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.time-filter input { max-width: 100%; }
ol { padding: 0; margin: 0; list-style: none; }
li { border-top: 1px solid var(--line); padding: 12px 0; }
p, details { margin: 4px 0; line-height: 1.55; }
.hint { color: var(--text-muted); font-size: 12px; }
summary { cursor: pointer; }
</style>
