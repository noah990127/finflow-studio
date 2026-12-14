<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { CalendarClock } from 'lucide-vue-next'
import { ElMessage } from 'element-plus'
import { get, write } from './api'
import { dateTime, namesOf } from './labels'
import { message, timeZone, toLocal } from './formSupport'
import { deputies, interval, reviewScopes, type Availability } from './staffing'
import type { Directory } from './types'
import './forms.css'

const props = defineProps<{ directory: Directory; account: string }>()
const emit = defineEmits<{ changed: [] }>()
const tenant = computed(() => props.directory.tenant.id)
const names = computed(() => namesOf(props.directory))
const current = ref<Availability>()
const open = ref(false), loading = ref(false), saving = ref(false), issue = ref('')
const state = ref<'LEAVE' | 'BUSY'>('LEAVE')
const start = ref(''), end = ref(''), deputy = ref(''), scope = ref(''), delegate = ref(false)
const scopes = computed(() => reviewScopes(props.directory, props.account))
const selected = computed(() => scopes.value.find(s => s.value === scope.value))
const options = computed(() => deputies(props.directory, props.account, selected.value))
const active = computed(() => current.value?.endsAt && Date.parse(current.value.endsAt) > Date.now())
let ticket = 0

function preset(hours: number) {
  const now = Date.now()
  start.value = toLocal(new Date(now).toISOString())
  end.value = toLocal(new Date(now + hours * 3600_000).toISOString())
}

watch([tenant, () => props.account], () => {
  ++ticket
  current.value = undefined
  open.value = saving.value = loading.value = false
  issue.value = ''
})

async function show() {
  const run = ++ticket
  open.value = loading.value = true
  issue.value = ''
  current.value = undefined
  try {
    const window = await get<Availability>(tenant.value, '/availability')
    if (run !== ticket) return
    current.value = window
    state.value = active.value && window.state === 'BUSY' ? 'BUSY' : 'LEAVE'
    if (active.value) {
      start.value = toLocal(window.startsAt)
      end.value = toLocal(window.endsAt)
    } else preset(24)
    delegate.value = !!(active.value && window.deputy && window.delegationValid)
    deputy.value = delegate.value ? window.deputy : ''
    scope.value = delegate.value ? (window.projectId ? 'project/' + window.projectId : 'unit/' + window.unitId) : ''
  } catch (error) {
    if (run === ticket) issue.value = message(error)
  } finally {
    if (run === ticket) loading.value = false
  }
}

async function save(clear = false) {
  if (saving.value || !current.value) return
  const run = ++ticket
  issue.value = ''
  saving.value = true
  try {
    const authorization = !clear && delegate.value
    if (authorization && (!selected.value || !options.value.some(o => o.value === deputy.value))) {
      throw new Error('请选择验收范围和有管理权的代理人')
    }
    const saved = await write<Availability>(tenant.value, '/availability', {
      state: clear ? 'AVAILABLE' : state.value, version: current.value.version, confirmed: true,
      ...(!clear ? interval(start.value, end.value) : {}),
      ...(authorization ? { deputy: deputy.value, unitId: selected.value?.unitId, projectId: selected.value?.projectId } : {}),
    })
    if (run !== ticket) return
    current.value = saved
    open.value = false
    ElMessage.success(clear ? '已取消安排并恢复接单' : '已保存忙闲与代理安排')
    emit('changed')
  } catch (error) {
    if (run === ticket) issue.value = message(error)
  } finally {
    if (run === ticket) saving.value = false
  }
}
</script>

<template>
  <div class="tf-form tf-row">
    <button class="tf-link" type="button" @click="show"><CalendarClock :size="15"/>我的忙闲与代理</button>
  </div>
  <el-drawer v-model="open" append-to-body title="我的忙闲与代理" class="tf-drawer" size="min(460px, 100vw)"
    :show-close="!saving" :close-on-click-modal="!saving" :close-on-press-escape="!saving">
    <div class="ux-surface tf-form tf-stack">
      <p v-if="loading" class="tf-meta" role="status">正在读取安排…</p>
      <template v-else-if="current">
        <p v-if="active" class="tf-hint">当前安排 · {{ current.state === 'BUSY' ? '忙碌' : '休假' }}　
          {{ dateTime(current.startsAt) }} 至 {{ dateTime(current.endsAt) }}
          <template v-if="current.deputy"> · {{ current.delegationValid ? names.person(current.deputy) + ' 代理验收' : '权限已变更，代理失效' }}</template>
        </p>
        <div class="tf-row">
          <button v-for="s in (['LEAVE', 'BUSY'] as const)" :key="s" class="tf-btn" :class="{primary: state === s}"
            type="button" :aria-pressed="state === s" @click="state = s">{{ s === 'LEAVE' ? '休假' : '忙碌' }}</button>
          <button type="button" class="tf-link" @click="preset(2)">接下来 2 小时</button>
          <button type="button" class="tf-link" @click="preset(24)">24 小时</button>
        </div>
        <label class="tf-field"><span>开始时间</span><input type="datetime-local" v-model="start" /></label>
        <label class="tf-field"><span>结束时间</span><input type="datetime-local" v-model="end" /></label>
        <p class="tf-meta">按 {{ timeZone }} 计算。期间影响新任务推荐，不改变原有分工。其他成员看不到你选择的是休假还是忙碌。</p>
        <label class="tf-check"><input type="checkbox" v-model="delegate" />委托他人代理验收</label>
        <template v-if="delegate">
          <div class="tf-field"><span>授权范围</span>
            <el-select-v2 v-model="scope" :options="scopes" filterable aria-label="授权范围"
              placeholder="选择一个项目或部门" @change="deputy = ''" />
          </div>
          <div v-if="selected" class="tf-field"><span>代理人</span>
            <el-select-v2 v-model="deputy" :options="options" filterable aria-label="代理人"
              placeholder="选择已有管理权的成员" no-data-text="没有可选代理人" />
          </div>
          <p class="tf-hint">授权期间，代理人可在个人待办验收或退回该范围内由你验收的任务。仅限其已有管理范围，不能代理验收本人参与的工作。到期自动失效。</p>
        </template>
        <p v-else-if="active && current.deputy" class="tf-alert">保存后将撤销原有代理授权。</p>
      </template>
      <p v-if="issue" class="tf-error" role="alert">{{ issue }} <button class="tf-link" @click="show">重新读取</button></p>
      <div v-if="current" class="tf-buttons">
        <button v-if="active" type="button" class="tf-link danger" :disabled="saving" @click="save(true)">取消安排并撤销代理</button>
        <button type="button" class="tf-btn primary" :disabled="saving" @click="save()">{{ delegate ? '保存并授权' : '保存安排' }}</button>
      </div>
    </div>
  </el-drawer>
</template>
