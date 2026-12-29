<script setup lang="ts">
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { X } from 'lucide-vue-next'
import { request } from '../api/client'
import { inviteBody, type OfficePerson, type OfficeSource } from '../domain/officeCollaboration'
import { officeBase } from '../stores/officeRooms'

type Choice = { id: string; name: string }
const props = defineProps<{ source: OfficeSource; busy: boolean }>()
const emit = defineEmits<{ invite: [body: NonNullable<ReturnType<typeof inviteBody>>] }>()
const tenant = ref(''), project = ref(''), filter = ref(''), checked = ref(false)
const tenants = shallowRef<Choice[]>([]), projects = shallowRef<Choice[]>([])
const people = shallowRef<OfficePerson[]>([]), selected = shallowRef<OfficePerson[]>([])
const issue = ref(''), retry = ref(0), loading = ref(false)
const body = computed(() => inviteBody(props.source, tenant.value, project.value, selected.value, checked.value))
const choices = computed(() => people.value.filter(person => !selected.value.some(item => item.username === person.username)))
function choose(person: OfficePerson) {
  if (selected.value.length >= 20 || !choices.value.some(row => row.username === person.username)) return
  selected.value = [...selected.value, person]
  checked.value = false
}
function remove(person: OfficePerson) {
  selected.value = selected.value.filter(item => item.username !== person.username)
  checked.value = false
}
function send() {
  if (!body.value || props.busy || loading.value || issue.value) return
  emit('invite', body.value)
  checked.value = false
}
watch(tenant, () => {
  projects.value = []
  project.value = ''
}, { flush: 'sync' })
watch([tenant, project], () => {
  selected.value = []
  checked.value = false
  filter.value = ''
}, { flush: 'sync' })
let controller: AbortController | undefined
let timer: number
watch([tenant, project, filter, retry], ([tenant, project, text]) => {
  window.clearTimeout(timer)
  controller?.abort()
  const { signal } = controller = new AbortController()
  people.value = []
  issue.value = ''
  loading.value = true
  timer = window.setTimeout(async () => {
    try {
      const options = { signal, cache: 'no-store' as const }
      if (!tenant) {
        const items = await request<Choice[]>('/api/teamops/tenants', options)
        if (signal.aborted) return
        tenants.value = items
        if (items.length === 1) selectTenant(items[0].id)
      } else if (!project) {
        const items = await request<Choice[]>('/api/assistant/canvases/review-projects?' + new URLSearchParams({tenant}), options)
        if (signal.aborted) return
        projects.value = items
        if (items.length === 1) selectProject(items[0].id)
      } else {
        const rows = await request<OfficePerson[]>(officeBase + '/people?' + new URLSearchParams({tenant,project,q:text.trim()}), options)
        if (!signal.aborted) people.value = rows
      }
    } catch (e) {
      if (!signal.aborted) issue.value = e instanceof Error ? e.message : '加载成员失败'
    } finally {
      if (!signal.aborted) loading.value = false
    }
  }, text ? 250 : 0)
}, { immediate: true })
function selectTenant(id: string) { tenant.value = id }
function selectProject(id: string) { project.value = id }
onBeforeUnmount(() => {
  window.clearTimeout(timer)
  controller?.abort()
})
</script>
<template>
  <form @submit.prevent="send">
    <fieldset :disabled="busy">
      <div class="scope">
        <label>组织
          <select v-model="tenant" aria-label="协同组织" :disabled="!tenants.length">
            <option disabled value="">选择组织</option>
            <option v-for="item in tenants" :key="item.id" :value="item.id">{{item.name}}</option>
          </select>
        </label>
        <label>共同项目
          <select v-model="project" aria-label="协同项目" :disabled="!projects.length">
            <option disabled value="">选择项目</option>
            <option v-for="item in projects" :key="item.id" :value="item.id">{{item.name}}</option>
          </select>
        </label>
      </div>
      <template v-if="project">
        <label>邀请同事 · 已选 {{ selected.length }} / 20
          <input type="search" v-model="filter" autocomplete="off" placeholder="按姓名或工号搜索" maxlength="60" @keydown.enter.prevent/>
        </label>
        <div v-if="selected.length" class="selected">
          <button type="button" v-for="person in selected" :key="person.username"
            :aria-label="'移除 ' + person.username" @click="remove(person)">
            {{person.displayName}} · {{person.username}} <X :size="14"/>
          </button>
        </div>
        <div v-if="choices.length" class="candidates">
          <button type="button" v-for="person in choices" :key="person.username" :disabled="selected.length >= 20"
            :aria-label="'邀请 ' + person.displayName + ' ' + person.username" @click="choose(person)">
            <span>{{ person.displayName }} <small class="ux-caption">{{ person.username }}</small></span> <span>添加</span>
          </button>
        </div>
      </template>
      <p v-if="loading" role="status">正在读取协作范围…</p>
      <p v-else-if="issue" role="alert">{{issue}} <button type="button" @click="retry++">重试</button></p>
      <p v-else-if="!tenants.length || tenant && !projects.length">暂无共同项目。请先加入有效的团队项目。</p>
      <p v-else-if="project && !people.length">没有可邀请的项目成员，请核对工号或成员权限。</p>
      <p class="ux-caption">仅向所选同事开放 8 小时，不共享个人项目或对话。同事可下载原件。结束协同后，已下载的副本无法收回。</p>
      <label class="confirm">
        <input type="checkbox" v-model="checked" :disabled="!selected.length"/>
        <span>确认将第 {{ source.version }} 版的完整原件（含批注、隐藏内容）交给以上同事共同编辑。保存后会生成新版本。</span>
      </label>
      <button class="primary-button" type="submit" :disabled="!body || loading || !!issue">确认邀请并进入编辑</button>
    </fieldset>
  </form>
</template>
<style scoped>
fieldset,.scope,.selected { display:flex; gap:12px; flex-wrap:wrap; border:0; padding:0; min-width:0; margin:0; }
fieldset { flex-direction:column; flex-wrap:nowrap; }
.scope label { flex:1 1 174px; }
label { display:grid; gap:4px; min-width:0; }
label.confirm { display:flex; align-items:flex-start; gap:8px; }
.confirm input { margin:4px 0; flex-shrink:0; }
select,input[type=search] { width:100%; min-width:0; min-height:38px; border:1px solid var(--line); border-radius:6px; background:white; padding:6px; }
.candidates { max-height:min(180px,24dvh); overflow:auto; border-block:1px solid var(--line); }
.candidates button,.selected button { display:flex; align-items:center; gap:8px; background:white; border:none; color:#1856a5; padding:6px 8px; text-align:left; }
.candidates button { width:100%; justify-content:space-between; }
.candidates button span:first-child { min-width:0; flex:1; color:var(--text-strong); }
.selected { gap:6px; }
.candidates button:hover,.selected button { background:var(--surface-hover); border-radius:6px; }
p { margin:0; }
</style>
