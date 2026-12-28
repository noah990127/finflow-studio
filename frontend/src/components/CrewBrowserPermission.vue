<script setup lang="ts">
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { api } from '../api/client'
import { get } from '../teamops/api'
import type { Tenant } from '../teamops/types'
import type { DesktopDevice } from '../teamops/welink'
import { browserActions, browserDevice, browserGrant, type BrowserGrant, type ToolGrant } from '../domain/crewBrowser'
import BrowserTaskControls from './BrowserTaskControls.vue'

const props = defineProps<{ disabled: boolean; tenantId?: string; suggested?: boolean; suggestedPage?: string }>()
// Undefined means no request. Null means an incomplete choice, which blocks starting the run.
const grant = defineModel<BrowserGrant | null>()
const device = shallowRef<ReturnType<typeof browserDevice>>()
const draft = ref<ToolGrant>({ tools: [], browserUrl: '' })
const details = ref<HTMLDetailsElement>()
const loading = ref(false)
const issue = ref('')
let generation = 0

const selection = computed(() => !draft.value.tools.length ? undefined : !device.value ? null : browserGrant({
  tenantId: device.value.tenantId, deviceId: device.value.deviceId, grantVersion: device.value.grantVersion,
  url: draft.value.browserUrl, tools: draft.value.tools, confirmed: true,
}, props.tenantId) ?? null)
const label = computed(() => {
  if (selection.value === null) return '请补全授权'
  if (!selection.value) return '让 AI 自主完成网页目标'
  const tools = selection.value.tools
  return tools.filter(key => key !== 'BROWSER' || !tools.includes('BROWSER_GOAL')).map(key => key === 'BROWSER' ? '读取指定页面' : browserActions.find(a => a.key === key)?.name).join('、')
})
watch(selection, next => { grant.value = next })
watch(() => props.tenantId, () => {
  generation++
  loading.value = false
  device.value = undefined
  issue.value = ''
  draft.value = { tools: [], browserUrl: '' }
  if (details.value?.open) void check()
})
onBeforeUnmount(() => {
  generation++
  grant.value = undefined
})
async function check() {
  if (loading.value || props.disabled) return
  const current = ++generation
  loading.value = true
  issue.value = ''
  try {
    const status = await api.desktopBrowser('status')
    if (current !== generation) return
    if (status.mode !== 'desktop' || !status.unified || !status.tenant || !status.paired)
      throw new Error('请在桌面助手中配对本机并授权浏览器。')
    if (props.tenantId && props.tenantId !== status.tenant)
      throw new Error('已授权浏览器属于其他组织。请先在当前组织为本机授权。')
    if (!status.online) throw new Error('本机浏览器离线，请检查桌面助手的连接。')
    const [organizations, devices] = await Promise.all([
      get<Tenant[]>('', '/tenants'), get<DesktopDevice[]>(status.tenant, '/devices/summary'),
    ])
    if (current !== generation) return
    const found = browserDevice(status, organizations, devices, props.tenantId)
    if (!found) throw new Error('无法核实设备或授权版本，请在本机桌面助手重新授权浏览器。')
    device.value = found
  } catch (error) {
    if (current === generation) issue.value = error instanceof Error ? error.message : '暂时无法核对浏览器授权。'
  } finally { if (current === generation) loading.value = false }
}
function toggle(event: Event) {
  if ((event.target as HTMLDetailsElement).open && !device.value) void check()
}
</script>

<template>
  <details ref="details" :open="suggested || !!draft.tools.length" @toggle="toggle">
    <summary>本机浏览器 · {{ label }}</summary>
    <p v-if="loading" role="status">正在核对设备和组织…</p>
    <p v-else-if="issue" role="alert">{{ issue }}
      <button type="button" :disabled="disabled" @click="check">重新检测</button>
    </p>
    <template v-else-if="device">
      <strong>{{ device.organization }} · {{ device.device }}</strong>
      <BrowserTaskControls v-model="draft" single :disabled="disabled" :suggested-page="suggestedPage"/>
    </template>
  </details>
  <p v-if="selection" class="grant">点「开始协作」仅授权本次任务从 <strong>{{ selection.url }}</strong> 开始。工作台模型会收到相关摘录，成果可能引用这些内容。</p>
  <p v-else-if="suggested && !loading && !issue && selection !== null">尚未授权本机浏览器，直接开始不会访问或操作网页。</p>
</template>

<style scoped>
summary, button { cursor: pointer; min-height: 36px; padding-block: 8px; }
summary { overflow-wrap: anywhere; }
strong { display: block; margin-bottom: 8px; overflow-wrap: anywhere; font-weight: 500; }
.grant strong { display: inline; }
p { margin: 0; }
button { color: var(--el-color-primary); border: 0; background: transparent; font: inherit; }
:is(summary,button):focus-visible { outline: 2px solid var(--el-color-primary); outline-offset: 2px; }
</style>
