<script setup lang="ts">
import { computed, ref, shallowRef, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { get, write } from './api'
import { dateTime, namesOf } from './labels'
import { message } from './formSupport'
import type { Directory } from './types'

const labels = { PENDING: '待主持人确认', ACTIVE: '已授权', EXPIRED: '已到期', INVALID: '身份或权限已变化', REVOKED: '已撤销' }
type Grant = { host: string; speaker: string; issuer: string; state: keyof typeof labels; version: number; expiresAt: string }
type Panel = { admin: boolean; hosts: string[]; speakers: string[]; grants: Grant[] }
const props = defineProps<{ directory: Directory; projectId: string; actor: string; revision: number }>()
const emit = defineEmits<{ changed: [] }>()
const tenant = props.directory.tenant.id
const path = '/projects/' + encodeURIComponent(props.projectId) + '/meeting-speakers'
const names = computed(() => namesOf(props.directory))
const person = (id: string) => names.value.person(id) === id ? id : names.value.person(id) + '（' + id + '）'
const panel = shallowRef<Panel>()
const open = ref(false)
const host = ref('')
const speaker = ref('')
const days = ref(30)
const busy = ref(false)
const error = ref('')
const retry = ref(0)
const previous = computed(() => panel.value?.grants.find(row => row.host === host.value && row.speaker === speaker.value))
const active = (row: Grant) => row.state === 'PENDING' || row.state === 'ACTIVE'
const selectable = computed(() => panel.value?.speakers.filter(id => id !== host.value) ?? [])
const valid = computed(() => panel.value?.hosts.includes(host.value) && selectable.value.includes(speaker.value)
  && Number.isInteger(days.value) && days.value >= 1 && days.value <= 90 && !(previous.value && active(previous.value)))

watch([open, () => props.revision, retry], async ([shown], _, invalidate) => {
  let current = true
  invalidate(() => { current = false })
  if (!shown) return
  try {
    const value = await get<Panel>(tenant, path)
    if (!current) return
    panel.value = value
    if (!host.value && value.hosts.includes(props.actor)) host.value = props.actor
    error.value = ''
  } catch (e) {
    if (current) { error.value = message(e); panel.value = undefined }
  }
})
async function save(action: 'NOMINATE' | 'ACCEPT' | 'REVOKE', row?: Grant) {
  if (busy.value || (action === 'NOMINATE' && !valid.value)) return
  busy.value = true
  error.value = ''
  try {
    await write<void>(tenant, path, {
      action, confirmed: true, host: row?.host ?? host.value, speaker: row?.speaker ?? speaker.value,
      version: row?.version ?? previous.value?.version ?? 0, days: row ? 0 : days.value,
    })
    ElMessage.success({ NOMINATE: '已提名，请主持人在这里确认', ACCEPT: '已授权，仅适用于之后的会议', REVOKE: '已撤销，已派任务保留' }[action])
    speaker.value = ''
    panel.value = undefined
    retry.value++
    emit('changed')
  } catch (e) { error.value = message(e) }
  finally { busy.value = false }
}
</script>

<template>
  <details @toggle="open = ($event.target as HTMLDetailsElement).open">
    <summary>授权其他参会人派单</summary>
    <div v-if="open" class="tf-stack">
      <p class="tf-meta">管理员提名、主持人确认后，已开启自动派单的本项目会议可识别该成员的明确交办。企业需逐句核验身份，主持人负责验收。</p>
      <p v-if="error" class="tf-error" role="alert">{{ error }} <button class="tf-link" :disabled="busy" @click="retry++">重新读取</button></p>
      <p v-else-if="!panel" class="tf-meta" role="status">正在读取授权…</p>
      <template v-if="panel">
        <p v-if="!panel.grants.length" class="tf-meta">尚未授权，默认仅识别主持人。</p>
        <article class="tf-stack grant" v-for="row in panel.grants" :key="row.host + '/' + row.speaker">
          <div class="tf-row">
            <strong>{{ person(row.speaker) }}</strong>
            <span class="tf-chip" :class="{ done: row.state === 'ACTIVE' }">{{ labels[row.state] }}</span>
          </div>
          <p class="tf-meta">主持人 {{ person(row.host) }} · 提名人 {{ person(row.issuer) }} <span class="ux-caption">截至 {{ dateTime(row.expiresAt) }}</span></p>
          <div v-if="active(row) || row.state === 'INVALID'" class="tf-row">
            <button v-if="row.host === actor && row.state === 'PENDING'" class="tf-btn primary" :disabled="busy"
              @click="save('ACCEPT', row)">确认授权并负责验收</button>
            <button class="tf-btn" :disabled="busy" @click="save('REVOKE', row)">撤销</button>
          </div>
        </article>
        <template v-if="panel.admin">
          <p v-if="!panel.speakers.length || !panel.hosts.length" class="tf-meta">请先核对项目状态和企业工号映射。管理员不能提名自己。</p>
          <template v-else>
            <label class="tf-field"><span>主持人</span>
              <el-select v-model="host" filterable :disabled="busy" aria-label="主持人" placeholder="搜索姓名或账号" @change="speaker = ''">
                <el-option v-for="id in panel.hosts" :key="id" :value="id" :label="person(id)" />
              </el-select>
            </label>
            <label class="tf-field"><span>可派单的参会人</span>
              <el-select v-model="speaker" filterable :disabled="busy || !host" aria-label="可派单的参会人" placeholder="搜索姓名或账号">
                <el-option v-for="id in selectable" :key="id" :value="id" :label="person(id)" />
              </el-select>
            </label>
            <label class="tf-field"><span>从提名日起有效天数（1 至 90 天）</span>
              <input v-model.number="days" type="number" min="1" max="90" :disabled="busy" />
            </label>
            <p v-if="previous && active(previous)" class="tf-meta">此组合已有授权记录。如需调整，请先撤销。</p>
            <div class="tf-row"><button class="tf-btn" :disabled="busy || !valid" @click="save('NOMINATE')">提交提名</button></div>
          </template>
        </template>
      </template>
    </div>
  </details>
</template>

<style scoped>
summary { min-height: 36px; cursor: pointer; }
summary:focus-visible { outline: 2px solid #215fc8; outline-offset: 2px; }
.grant { gap: 6px; border-left: 2px solid var(--el-border-color); padding-left: 12px; }
</style>
