<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, shallowRef } from 'vue'
import { request } from '../api/client'
import type { Brief } from './types'
import { get, post } from './api'

const props = defineProps<{ tenant: string; result: NonNullable<Brief['projects']>; summary: string }>()
const labels = {
  CHECKING: '正在查询你的 WeTask 项目…',
  LOGIN_REQUIRED: '需要先用本人账号授权 WeTask。授权后点重新查询。',
  MISMATCH: 'WeTask 账号与当前工号不一致，请切换到本人账号。',
  UNMAPPED: '未找到本人对应的 WeTask 工号，请联系管理员核对人员映射。',
  UNAVAILABLE: '暂时无法读取个人项目，请重试。若仍未恢复，请管理员核对 WeTask 项目查询服务。',
  READY: '', PARTIAL: '',
}
type Lookup = { id: string; state: keyof typeof labels; items: { key: string; name: string }[] }
const remote = shallowRef<Lookup>()
const portal = ref('')
const keyword = ref('')
const count = ref(6)
const localCount = ref(6)
const state = computed(() => remote.value?.state ?? 'CHECKING')
const rows = computed(() => (remote.value?.items ?? []).filter(item =>
  (item.name + ' ' + item.key).toLowerCase().includes(keyword.value.trim().toLowerCase())))
const localRows = computed(() => props.result.items.filter(item =>
  item.name.toLowerCase().includes(keyword.value.trim().toLowerCase())))
function href(id: string) { return '#/team?' + new URLSearchParams({tenant: props.tenant, project: id}) }
const path = '/my-wetask-projects'
let timer: ReturnType<typeof setTimeout>
let closed = false
async function poll(id = '', deadline = Date.now() + 32000) {
  if (closed) return
  if (!id) { remote.value = undefined; count.value = 6 }
  try {
    const reply = id ? await get<Lookup>(props.tenant, path + '/' + encodeURIComponent(id)) : await post<Lookup>(props.tenant, path, {})
    if (closed) return
    if (!Object.hasOwn(labels, reply.state) || (id && reply.id !== id)) throw new Error()
    if (reply.state === 'CHECKING') {
      if (!reply.id || Date.now() >= deadline) throw new Error()
      timer = setTimeout(() => poll(reply.id, deadline), 1600)
    } else remote.value = reply
  } catch {
    if (!closed) remote.value = { id: '', state: 'UNAVAILABLE', items: [] }
  }
}
onMounted(() => {
  if (!props.result.personalLookup) return
  void poll()
  void request<Record<string,string>>('/api/auth/company-portals').then(data => {
    if (!data.wetask || closed) return
    const u = new URL(data.wetask)
    if (u.protocol === 'https:' && !u.username && !u.password && !u.hash && !u.search) portal.value = u.href
  }).catch(() => {})
})
onBeforeUnmount(() => { closed = true; clearTimeout(timer) })
</script>

<template>
  <div class="project-answer ux-surface">
    <input v-if="(remote?.items.length ?? 0) + result.items.length > 6" v-model="keyword" class="team-input"
      placeholder="筛选项目名称或编号" aria-label="筛选项目名称或编号" type="search" @input="count = localCount = 6">
    <section v-if="result.personalLookup" aria-label="我的 WeTask 项目">
      <template v-if="remote && (state === 'READY' || state === 'PARTIAL')">
        <strong>{{ state === 'PARTIAL' ? '我的 WeTask 项目 · 仅显示前 500 个' : '我的 WeTask 项目 · ' + remote.items.length + ' 个' }}</strong>
        <p v-if="!rows.length">{{ keyword ? '没有匹配的项目。' : '本次查询没有返回你参与的 WeTask 项目。' }}</p>
        <div v-for="p in rows.slice(0, count)" :key="p.key" class="project-row">
          <span>{{ p.name }}</span><span class="ux-caption">{{ p.key }}</span>
        </div>
        <button v-if="rows.length > count" type="button" class="team-link" @click="count += 20">显示更多 WeTask 项目</button>
      </template>
      <p v-else role="status">{{ labels[state] }}</p>
      <a v-if="portal && state !== 'CHECKING'" class="team-link" :href="portal" target="_blank" rel="noopener noreferrer">
        {{ state === 'LOGIN_REQUIRED' || state === 'MISMATCH' ? '打开 WeTask 授权页' : '打开 WeTask' }}
      </a>
      <button v-if="state !== 'CHECKING'" type="button" class="team-link" @click="poll()">重新查询</button>
    </section>
    <section aria-label="工作台项目">
      <strong>{{ summary.split('\n')[0] }}</strong>
      <a v-for="item in localRows.slice(0, localCount)" :key="item.id" class="project-row"
        :href="href(item.id)">
        <span>{{ item.name }}</span><span class="ux-caption">{{ item.connected ? '已连接 WeTask' : '查看项目' }} ›</span>
      </a>
      <button v-if="localRows.length > localCount" type="button" class="team-link" @click="localCount += 20">显示更多工作台项目</button>
    </section>
  </div>
</template>

<style scoped>
.project-answer { display:grid; min-width:0; gap:14px; overflow-wrap:anywhere; }
section { min-width:0; }
p { margin: 0; }
.project-row { display:flex; justify-content:space-between; align-items:center; gap: 8px; min-height: 38px; border-bottom: 1px solid var(--border, #e5eaf2); }
a { text-decoration:none; color:#215fc8; }
a:hover { text-decoration:underline; }
.team-link { display:inline-flex; align-items:center; min-height:36px; margin-right:12px }
.project-row span { min-width:0; }
.project-row span:last-child { text-align:right; flex:none; max-width:48%; }
</style>
