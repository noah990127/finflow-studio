<script setup lang="ts">
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { get } from '../teamops/api'
import { onPermissionChange, permissionPath, type PermissionView } from '../teamops/agentPermissions'
import AgentPermissions from '../teamops/AgentPermissions.vue'
import type { Tenant } from '../teamops/types'
import { crewReadable, proposedSources, proposedTopic } from '../domain/crewGoal'
import { allowsQuery, type Crew } from '../domain/agentCrew'
import { validCrewTopic, type CrewGrant } from '../domain/agentCrewRun'

const props = defineProps<{ tenantId?: string; goal: string; members: Crew[]; disabled: boolean }>()
const grant = defineModel<CrewGrant | null>()
const active = ref(false)
const teams = shallowRef<Tenant[]>([])
const tenant = ref('')
const view = shallowRef<PermissionView>()
const organization = computed(() => teams.value.find(t => t.id === tenant.value)?.name)
const options = computed(() => {
  const current = view.value
  return current?.remembered ? current.options.filter(o => current.active.includes(o.id) && crewReadable(o) && allowsQuery(props.members,o.id)) : []
})
const selected = ref<string[]>([])
const keyword = ref('')
const confirmed = ref(false)
const managing = ref(false)
const error = ref('')
const busy = ref(false)
let generation = 0

async function load(reset = false) {
  const seq = ++generation
  view.value = undefined
  selected.value = []
  confirmed.value = managing.value = false
  error.value = ''
  if (!active.value) return
  busy.value = true
  try {
    if (reset) {
      keyword.value = proposedTopic(props.goal)
      const list = await get<Tenant[]>('', '/tenants')
      if (seq !== generation) return
      teams.value = list
      tenant.value = props.tenantId ?? (list.length === 1 ? list[0].id : '')
      if (!list.length || (tenant.value && !organization.value)) throw new Error()
    }
    if (!tenant.value) return
    const current = await get<PermissionView>(tenant.value, permissionPath)
    if (seq !== generation) return
    view.value = current
    selected.value = proposedSources(props.goal, options.value)
  } catch {
    if (seq === generation) error.value = '未能读取组织或授权，请先核对工作台账号。'
  } finally {
    if (seq === generation) busy.value = false
  }
}
const unsubscribe = onPermissionChange(event => {
  if (active.value && event.tenant === tenant.value) void load()
})
onBeforeUnmount(() => { generation++; unsubscribe(); grant.value = undefined })
watch([active, () => props.tenantId, () => props.members], () => { void load(true) }, { flush: 'sync' })
watch([keyword, selected, managing, () => props.goal], () => { confirmed.value = false }, { flush: 'sync' })
const ready = computed(() => !managing.value && view.value?.remembered && selected.value.length > 0
  && selected.value.every(id => options.value.some(o => o.id === id)) && validCrewTopic(keyword.value))
watch([active, ready, confirmed], () => {
  grant.value = !active.value ? undefined : !ready.value || !confirmed.value || !view.value ? null : {
    tenantId: tenant.value, revision: view.value.revision, selected: [...selected.value], keyword: keyword.value, confirmed: true,
  }
}, { flush: 'sync' })
</script>

<template>
  <fieldset class="crew-sources" :disabled="disabled">
    <label><input v-model="active" type="checkbox"/>按主题查询 WeTask、邮件或会议纪要</label>
    <template v-if="active">
      <p v-if="error" role="alert">{{ error }} <button type="button" @click="load(true)">重试</button></p>
      <p v-else-if="busy" role="status">正在核对可用来源…</p>
      <template v-else>
        <label v-if="!tenantId && teams.length > 1">所属组织
          <select v-model="tenant" @change="load()">
            <option value="">请选择</option>
            <option v-for="team in teams" :key="team.id" :value="team.id">{{ team.name }}</option>
          </select>
        </label>
        <p v-else>{{ organization }}</p>
        <template v-if="view">
          <p>仅可选已记住授权且所有成员都允许的来源。本次委派只查询勾选来源，不使用本机浏览器，不执行发送或写入。</p>
          <button type="button" @click="managing = !managing">{{ managing ? '返回选择来源' : '管理工作台授权' }}</button>
          <AgentPermissions v-if="managing" :key="tenant" :tenant="tenant" :actor="view.actor" :organization="organization ?? ''"/>
          <p v-else-if="!options.length">暂无可用来源，请检查连接、成员工具范围或保存授权。本次对话的临时授权不会沿用。</p>
          <template v-else>
            <label v-for="option in options" :key="option.id">
              <input v-model="selected" type="checkbox" :value="option.id"/>
              {{ option.id === 'wetask' ? 'WeTask 工单' : option.label }}{{ option.id.startsWith('device/') ? ' · 会议纪要' : '' }}
            </label>
            <label>查询主题<input v-model="keyword" maxlength="64" placeholder="项目名或工单号" autocomplete="off"/></label>
            <p v-if="!validCrewTopic(keyword)">请填写 2 到 64 个字符的具体主题，可含文字、数字、空格、点、下划线和连字符。</p>
            <label><input v-model="confirmed" :disabled="!ready" type="checkbox"/>允许以本人身份查询一次，向站点模型提供脱敏摘录。主题和成果保留在个人协作记录中。</label>
          </template>
        </template>
      </template>
    </template>
  </fieldset>
</template>

<style scoped>
.crew-sources { display:grid; gap:8px; min-width:0; margin:0; padding:10px; background:#f5f8fc; border:0; border-radius:10px }
label { display:flex; align-items:center; gap:8px; overflow-wrap:anywhere }
input[type=checkbox] { flex:none; width:16px; height:16px }
input:not([type=checkbox]),select { min-width:0; flex:1; padding:6px; border-radius:6px; border:1px solid #cad5e3 }
button { justify-self:start }
p { margin:0 }
</style>
