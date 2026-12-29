<script setup lang="ts">
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { api } from '../api/client'
import { get } from '../teamops/api'
import { desktopScopes, personalDesktop, type DesktopScope } from '../teamops/desktopScopes'
import type { DesktopDevice } from '../teamops/welink'
import { browserActions, browserDevice, browserGrant, changeSystemMode, systemMemory, validSystemRevision,
  type BrowserGrant, type ToolGrant } from '../domain/crewBrowser'
import type { CrewDevice, CrewSystems } from '../domain/crewSystems'
import BrowserTaskControls from './BrowserTaskControls.vue'
import CrewSystemLibrary from './CrewSystemLibrary.vue'

const props = defineProps<{ disabled: boolean; tenantId?: string; suggested?: boolean; suggestedPage?: string }>()
const emit = defineEmits<{ busy: [value: boolean] }>()
// Undefined means no request. Null means an incomplete choice, which blocks starting the run.
const grant = defineModel<BrowserGrant | null>()
const policy = defineModel<ToolGrant>('policy')
const automatic = computed(() => !!policy.value)
const manual = ref<ToolGrant>({ tools: [], browserUrl: '' })
const draft = computed({
  get: () => policy.value ?? manual.value,
  set: (value: ToolGrant) => { if (automatic.value) policy.value = value; else manual.value = value },
})
const device = shallowRef<CrewDevice>()
const tenant = ref('')
const offlineTenants = shallowRef<DesktopScope[]>([])
const library = shallowRef<CrewSystems>()
const loading = ref(false)
const editing = ref(false)
const issue = ref('')
const libraryIssue = ref('')
const details = ref<HTMLDetailsElement>()
const expanded = ref(!!props.suggested)
let generation = 0
let optedOut = false

const active = computed(() => library.value?.systems.filter(s => s.active) ?? [])
const available = computed(() => !!device.value && active.value.length > 0)
const memory = computed(() => draft.value.tools.includes(systemMemory))
const stale = computed(() => memory.value && (!available.value || draft.value.browserUrl !== library.value?.revision))
const selection = computed(() => automatic.value || !manual.value.tools.length ? undefined : !device.value || stale.value ? null : browserGrant({
  tenantId: device.value.tenantId, deviceId: device.value.deviceId, grantVersion: device.value.grantVersion,
  url: manual.value.browserUrl, tools: manual.value.tools, confirmed: true,
}, props.tenantId) ?? null)
const label = computed(() => {
  if (memory.value && library.value) return '已学 ' + library.value.skills.length + ' 项技能'
  if (selection.value === null) return '请补全授权'
  if (!selection.value) return '本机浏览器'
  const tools = selection.value.tools
  return tools.filter(key => key !== 'BROWSER' || !tools.includes('BROWSER_GOAL')).map(key => key === 'BROWSER' ? '读取指定页面' : browserActions.find(a => a.key === key)?.name).join('、')
})
watch(selection, next => { if (!automatic.value) grant.value = next })
watch(() => props.suggested, value => { if (value && !memory.value) expanded.value = true })
watch(stale, value => { if (value && !loading.value) expanded.value = true })
watch(() => editing.value || (automatic.value ? stale.value : loading.value), value => emit('busy', value), { immediate: true })
watch(() => props.tenantId, () => {
  ++generation
  device.value = library.value = undefined
  tenant.value = ''
  offlineTenants.value = []
  loading.value = editing.value = false
  manual.value = { tools: [], browserUrl: '' }
  void check()
}, { immediate: true })
onBeforeUnmount(() => {
  generation++
  emit('busy', false)
  if (!automatic.value) grant.value = undefined
})

function choose(enabled: boolean) {
  if (enabled && !available.value) return
  optedOut = !enabled
  draft.value = changeSystemMode(draft.value, enabled ? library.value?.revision : undefined)
  if (!enabled) expanded.value = true
}
function update(value: CrewSystems) {
  if (!value || !validSystemRevision(value.revision) || !Array.isArray(value.systems) || !Array.isArray(value.skills)
    || (tenant.value === personalDesktop && value.systems.some(s => s?.kind !== 'WEB'))) {
    library.value = undefined
    libraryIssue.value = '无法核实常用系统，请刷新后重试。'
    return
  }
  library.value = value
  // A directory mutation must never broaden a standing WeTask grant, even if
  // the user just saved a new site. Require a separate, explicit snapshot.
  if (automatic.value || optedOut || (!memory.value && draft.value.tools.length)) return
  if (available.value) choose(true)
  else if (memory.value) manual.value = { tools: [], browserUrl: '' }
}

function skip() {
  ++generation
  loading.value = false
  optedOut = true
  device.value = library.value = undefined
  manual.value = { tools: [], browserUrl: '' }
  issue.value = '本次已跳过检测。'
}

async function loadLibrary(current: number) {
  try {
    if (tenant.value) {
      const data = await get<CrewSystems>(tenant.value, '/crew-systems')
      if (current === generation) update(data)
    }
  } catch (error) {
    if (current === generation) libraryIssue.value = error instanceof Error ? error.message : '暂时无法读取常用系统。'
  } finally { if (current === generation) loading.value = false }
}
function manageOffline(event: Event) {
  if (loading.value || editing.value || device.value || props.tenantId) return
  const id = (event.target as HTMLSelectElement).value
  if (!offlineTenants.value.some(org => org.id === id)) return
  tenant.value = id
  library.value = undefined
  libraryIssue.value = ''
  loading.value = true
  void loadLibrary(++generation)
}

async function check() {
  if (loading.value) return
  const current = ++generation
  const previous = device.value
  loading.value = true
  issue.value = libraryIssue.value = ''
  device.value = library.value = undefined
  offlineTenants.value = []
  tenant.value = ''
  try {
    const [visible, probe] = await Promise.allSettled([desktopScopes(), api.desktopBrowser('status')])
    if (current !== generation) return
    if (visible.status === 'rejected') throw visible.reason
    const scopes = visible.value
    // An offline or removed device must never select another catalog by list order.
    if (props.tenantId) {
      if (props.tenantId === personalDesktop || !scopes.some(s => s.id === props.tenantId))
        throw new Error('当前任务的组织授权已变化，请核对账号和所属组织。')
      tenant.value = props.tenantId
    } else offlineTenants.value = scopes
    if (probe.status === 'rejected') throw probe.reason
    const status = probe.value
    if (status.mode !== 'desktop' || !status.unified || !status.tenant || !status.paired)
      throw new Error('请在桌面助手中配对本机并授权浏览器。')
    if (props.tenantId && props.tenantId !== status.tenant)
      throw new Error('该浏览器未在当前组织授权。请在桌面助手中核对设备和权限。')
    if (!scopes.some(s => s.id === status.tenant))
      throw new Error('无法访问该设备的授权范围，请在桌面助手中重新核对。')
    tenant.value = status.tenant
    if (!status.online) throw new Error('本机浏览器离线，请检查桌面助手的连接。')
    const devices = await get<DesktopDevice[]>(status.tenant, '/devices/summary')
    if (current !== generation) return
    const found = browserDevice(status, scopes, devices, props.tenantId)
    if (!found) throw new Error('无法核实设备或授权版本，请在本机桌面助手重新授权浏览器。')
    device.value = found
  } catch (error) {
    if (current !== generation) return
    issue.value = error instanceof Error ? error.message : '暂时无法核对浏览器授权。'
  }
  // A one-off URL and its permissions belong to the original device and scope.
  if (previous && (!device.value || previous.deviceId !== device.value.deviceId || previous.tenantId !== device.value.tenantId
    || previous.grantVersion !== device.value.grantVersion)) {
    manual.value = { tools: [], browserUrl: '' }
    optedOut = true
  }
  await loadLibrary(current)
}
</script>

<template>
  <div class="browser-permission">
    <label v-if="!loading && (available || memory)" class="switch">
      <input type="checkbox" :checked="memory" :disabled="disabled || editing" @change="choose(!memory)"/>
      按目标选择常用系统
    </label>
    <template v-if="memory && !loading">
      <p v-if="stale" role="alert">
        系统或授权有变化。请核对后重新授权，或取消勾选。
        <button v-if="available" type="button" :disabled="disabled || editing" @click="choose(true)">使用当前系统列表</button>
      </p>
      <p v-else>可按需使用{{ active.map(s => s.name).join('、') }}。相关摘录会发给工作台模型，重要操作需你确认。</p>
    </template>
    <p v-else-if="available && !loading">勾选后可使用{{ active.map(s => s.name).join('、') }}，并清除指定网页授权。</p>
    <p v-else-if="!loading && library?.systems.length" role="status">{{ device ? '常用系统需重新授权' : '请检查本机连接和授权' }}，当前无法自动选用。</p>
    <p v-if="loading" role="status">正在核对常用系统和本机授权…
      <button v-if="!automatic" type="button" :disabled="disabled" @click="skip">本次跳过</button>
    </p>
    <details ref="details" :open="expanded" @toggle="expanded = !!details?.open">
      <summary>常用系统与技能 · {{ editing ? '请完成或取消编辑' : label }}</summary>
      <p v-if="!loading && (issue || libraryIssue)" role="alert">{{ issue }} {{ libraryIssue }}
        <button type="button" :disabled="disabled || editing" @click="check">重新检测</button>
      </p>
      <template v-if="!loading">
        <strong v-if="device">{{ device.organization }} · {{ device.device }}</strong>
        <label v-else-if="offlineTenants.length">离线管理
          <select :value="tenant" :disabled="disabled || editing" @change="manageOffline">
            <option disabled value="">选择范围以查看或移除授权</option>
            <option v-for="org in offlineTenants" :key="org.id" :value="org.id">{{ org.name }}</option>
          </select>
        </label>
        <CrewSystemLibrary v-if="library" :key="tenant" :tenant="tenant" :library="library" :device="device"
          :suggestion="memory ? suggestedPage : draft.browserUrl || suggestedPage" :disabled="disabled"
          @changed="update" @editing="editing = $event" @refresh="check"/>
        <button v-if="memory && !editing" type="button" :disabled="disabled" @click="choose(false)">改为指定网页</button>
        <template v-if="!memory && !editing && (device || automatic)">
          <strong>指定网页{{ automatic ? '' : '（仅本次）' }}</strong>
          <BrowserTaskControls v-model="draft" :single="!automatic" :disabled="disabled" :suggested-page="suggestedPage"/>
        </template>
      </template>
    </details>
    <p v-if="selection && !memory && !editing">点「开始协作」仅授权本次任务从 <b>{{ selection.url }}</b> 开始。工作台模型会收到相关摘录，成果可能引用这些内容。</p>
    <p v-else-if="suggested && !memory && !editing && !loading && !issue && selection === undefined">尚未授权本机浏览器，直接开始不会访问或操作网页。</p>
  </div>
</template>

<style scoped>
.browser-permission { display: grid; grid-template-columns: minmax(0,1fr); gap: 6px; overflow-wrap: anywhere; }
details { border: 1px solid var(--line); border-radius: 8px; padding: 4px 10px; }
summary, button, .switch { cursor: pointer; min-height: 36px; padding-block: 8px; box-sizing: border-box; }
.switch { display: flex; align-items: center; gap: 8px; font-weight: 600; }
.switch input { flex: none; width: 16px; height: 16px; margin: 0; }
select { display: block; box-sizing: border-box; max-width: 100%; min-height: 36px; font: inherit; }
strong { display: block; margin-block: 8px; font-weight: 500; }
p { margin: 0; }
[role="alert"] { color: #834509; }
button { color: var(--el-color-primary); border: 0; background: transparent; font: inherit; }
:is(summary,button,input):focus-visible { outline: 2px solid var(--el-color-primary); outline-offset: 2px; }
</style>
