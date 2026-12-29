<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, shallowRef } from 'vue'
import { desktopScopes, personalDesktop, recentDesktopScope, rememberDesktopScope, type DesktopScope } from './desktopScopes'
import { landingTenant } from './teamShortcuts'
import type { Directory } from './types'
import DesktopDevicePanel from './DesktopDevicePanel.vue'
import './forms.css'

const props = defineProps<{ directory?: Directory; actor: string; projectId?: string; requested?: string }>()
const emit = defineEmits<{ close: []; meeting: [id: string, tenant: string] }>()
const scopes = shallowRef<DesktopScope[]>([])
const selected = ref('')
const current = computed(() => props.directory?.tenant ?? scopes.value.find(s => s.id === selected.value))
const panel = ref<InstanceType<typeof DesktopDevicePanel>>()
const busy = computed(() => !!panel.value?.busy)
const error = ref('')
const loading = ref(false)
let generation = 0

async function load(requested = '') {
  if (props.directory || busy.value) return
  const token = ++generation
  loading.value = true
  scopes.value = []
  error.value = ''
  selected.value = ''
  try {
    const visible = await desktopScopes()
    if (generation !== token) return
    scopes.value = visible
    const id = landingTenant(visible, requested, recentDesktopScope(props.actor))
    if (!id) throw new Error('不能访问原来的配对范围。请重新选择并核对账号。')
    selected.value = id
  } catch (e) {
    if (generation === token) error.value = e instanceof Error ? e.message : '无法读取配对范围。'
  } finally {
    if (generation === token) loading.value = false
  }
}
function choose(event: Event) {
  const id = (event.target as HTMLSelectElement).value
  if (busy.value || !scopes.value.some(s => s.id === id)) return
  rememberDesktopScope(props.actor, id)
  void load(id)
}
onMounted(() => { if (!props.directory) void load(props.requested) })
onBeforeUnmount(() => { generation++ })
</script>

<template>
  <el-drawer :model-value="true" :title="projectId ? '从 WeLink 选择会议' : '桌面助手'" class="tf-drawer" append-to-body size="min(560px, 100vw)"
    :close-on-click-modal="false" :show-close="!busy" :close-on-press-escape="!busy" :before-close="() => emit('close')">
    <div v-if="!props.directory && (loading || error || scopes.length > 1)" class="ux-surface tf-form tf-stack picker">
      <label v-if="scopes.length > 1" class="tf-field">配对范围
        <select :value="selected" :disabled="busy || loading" @change="choose">
          <option disabled value="">请选择</option>
          <option v-for="s in scopes" :key="s.id" :value="s.id">{{ s.name }}</option>
        </select>
      </label>
      <p v-if="loading" role="status">正在核对账号和设备…</p>
      <p v-else-if="error" role="alert" class="tf-error">{{ error }}
        <button type="button" class="tf-link" @click="load(selected)">重新读取</button>
      </p>
    </div>
    <DesktopDevicePanel v-if="current && !loading && !error" :key="actor + ':' + current.id" ref="panel"
      :scope="current" :grouped="scopes.length > 1" :can-pair="current.id !== personalDesktop || scopes.length === 1"
      :directory="props.directory" :actor="actor" :project-id="projectId"
      @close="emit('close')" @meeting="emit('meeting', $event, current.id)"/>
  </el-drawer>
</template>

<style scoped>
.picker { margin-bottom: 16px; }
</style>
