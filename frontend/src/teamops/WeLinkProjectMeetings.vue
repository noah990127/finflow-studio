<script setup lang="ts">
import { computed, defineAsyncComponent, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { Laptop } from 'lucide-vue-next'
import { get, write } from './api'
import { message } from './formSupport'
import { dateTime } from './labels'
import type { Directory } from './types'
import { importProjects, sourceLabel, type DesktopState, type MeetingBinding } from './welink'
import './forms.css'

const WeLinkAssistant = defineAsyncComponent(() => import('./WeLinkAssistant.vue'))
const props = defineProps<{ directory: Directory; actor: string; projectId: string; revision?: number }>()
const emit = defineEmits<{ meeting: [id: string] }>()
const project = computed(() => importProjects(props.directory).find(p => p.id === props.projectId))
const assistant = ref(false)
const items = shallowRef<(MeetingBinding & { device: string })[]>()
const more = ref(false)
const removing = ref('')
const busy = ref(false)
const error = ref('')
let generation = 0

async function refresh() {
  if (busy.value) return
  const current = ++generation
  const selected = project.value
  if (!selected || assistant.value) return
  error.value = ''
  try {
    const panel = await get<DesktopState>(props.directory.tenant.id, '/devices')
    if (current !== generation) return
    items.value = (panel.bindings ?? [])
      .filter(item => item.projectId === selected.id && item.unitId === selected.unitId)
      .map(item => {
        const device = panel.devices.find(d => d.id === item.deviceId)
        return { ...item, device: device ? device.name + ' · ' + sourceLabel(device.meetingSource) : '历史设备' }
      })
    if (!items.value.some(item => item.id === removing.value)) removing.value = ''
  } catch (e) {
    if (current !== generation) return
    items.value = undefined
    error.value = (e as { status?: number }).status === 403 ? '当前账号无法使用桌面助手，请联系管理员核对部署和权限。' : message(e)
  }
}

watch([() => props.actor, () => props.directory.tenant.id, () => project.value?.id], () => {
  items.value = undefined
  assistant.value = more.value = false
  removing.value = error.value = ''
})
watch([project, () => props.revision, assistant], refresh, { immediate: true })
onBeforeUnmount(() => { generation++ })

async function remove(item: MeetingBinding) {
  if (busy.value || item.id !== removing.value || item.projectId !== project.value?.id) return
  busy.value = true
  const current = ++generation
  error.value = ''
  try {
    const path = '/devices/' + encodeURIComponent(item.deviceId) + '/bindings/' + encodeURIComponent(item.id) + '/remove'
    await write(props.directory.tenant.id, path, { confirmed: true })
    if (current !== generation) return
    items.value = items.value?.filter(entry => entry.id !== item.id)
    removing.value = ''
  } catch (e) {
    if (current === generation) error.value = message(e)
  } finally {
    busy.value = false
  }
  if (!error.value) await refresh()
}
</script>

<template>
  <section class="ux-surface tf-form tf-stack welink-project-meetings" aria-label="我的 WeLink 会议">
    <div class="tf-row tf-between">
      <h3 class="tf-row ux-section-title"><Laptop :size="17"/>我的 WeLink 会议</h3>
      <button v-if="project && items" class="tf-btn primary" aria-haspopup="dialog" :disabled="busy"
        @click="removing = ''; assistant = true">从 WeLink 选择会议</button>
    </div>
    <p v-if="!project" class="tf-meta">仅可为你管理的进行中项目绑定会议。</p>
    <template v-else>
      <p v-if="error" class="tf-error" role="alert">{{ error }} <button class="tf-link" @click="refresh">刷新绑定</button></p>
      <p v-else-if="!items" role="status">正在读取会议绑定…</p>
      <p v-else-if="!items.length" class="tf-meta">通过本人电脑的桌面助手选择一次会议或整个周期。会议来源可选本机 WeLink CLI 或转写文件夹。</p>
      <p v-else class="tf-meta">绑定按电脑分别生效。导入转写仍需你逐场确认。</p>
      <div v-for="item in items?.slice(0, more ? undefined : 4)" :key="item.id" class="tf-stack bound">
        <div class="tf-row tf-between">
          <div class="subject">
            <strong>{{ item.title }}</strong>
            <p class="ux-caption">{{ item.scope === 'SERIES' ? '整个周期 · 选自' : '本次会议 ·' }} {{ dateTime(item.heldAt) }} · {{ item.device }}</p>
          </div>
          <button v-if="removing !== item.id" class="tf-link" :disabled="busy" @click="removing = item.id">解除绑定</button>
        </div>
        <template v-if="removing === item.id">
          <p>{{ item.scope === 'SERIES' ? '解除整个周期的绑定？单次绑定不受影响。' : '解除本次绑定？若已有周期绑定，本次将沿用周期设置。' }}已导入的草稿会保留。</p>
          <div class="tf-buttons">
            <button class="tf-btn" :disabled="busy" @click="removing = ''">取消</button>
            <button class="tf-btn danger" :disabled="busy" @click="remove(item)">确认解除</button>
          </div>
        </template>
      </div>
      <button v-if="items && items.length > 4" class="tf-link expand" :aria-expanded="more" :disabled="busy"
        @click="more = !more; removing = ''">{{ more ? '收起' : '查看全部绑定（' + items.length + '）' }}</button>
      <WeLinkAssistant v-if="assistant" :directory="directory" :actor="actor" :project-id="projectId"
        @close="assistant = false" @meeting="assistant = false; emit('meeting', $event)"/>
    </template>
  </section>
</template>

<style scoped>
.welink-project-meetings, .bound { gap: 8px; }
.subject { flex: 1 1 160px; min-width: 0; }
.expand { justify-self: start; }
</style>
