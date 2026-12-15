<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, shallowRef } from 'vue'
import { Copy, Laptop, RefreshCw } from 'lucide-vue-next'
import { get, post, write } from './api'
import { message } from './formSupport'
import { dateTime } from './labels'
import type { Directory } from './types'
import {
  operationNames, packageLinks, pairingApproval, pending, runtimeLabel, selectedDesktop, stateNames, usableList,
  type AgentPackage, type DesktopDevice, type DesktopJob, type DesktopState, type Pairing,
} from './welink'
import WeLinkInstaller from './WeLinkInstaller.vue'
import WeLinkTasks from './WeLinkTasks.vue'
import './forms.css'

const props = defineProps<{ directory: Directory; actor: string; projectId?: string }>()
const emit = defineEmits<{ close: []; meeting: [id: string] }>()
const tenant = props.directory.tenant.id
const origin = location.origin
const packages = shallowRef<ReturnType<typeof packageLinks>>([])
const state = shallowRef<DesktopState>()
const active = computed(() => state.value?.devices.filter(device => device.state === 'ACTIVE') ?? [])
const waiting = computed(() => state.value?.devices.filter(device => device.state === 'PENDING') ?? [])
const revoked = computed(() => state.value?.devices.filter(device => device.state === 'REVOKED') ?? [])
const selected = ref('')
const device = computed(() => active.value.find(item => item.id === selected.value))
const mode = computed(() => device.value && runtimeLabel(device.value))
const owner = ref<HTMLElement>()
const pairing = shallowRef<Pairing>()
const copied = ref('')
const adding = ref(false)
const checked = shallowRef<DesktopDevice>()
const removing = ref('')
const now = ref(Date.now())
const justApproved = shallowRef<{ id: string; until: number }>()
const connecting = computed(() => device.value && !device.value.online && !device.value.lastSeenAt
  && justApproved.value?.id === device.value.id && now.value < justApproved.value.until)
const busy = ref(false)
const loading = ref(false)
const readError = ref('')
const failure = ref('')
const tasks = ref<InstanceType<typeof WeLinkTasks>>()
const more = ref(false)
const history = computed(() => state.value?.jobs.filter(job => !props.projectId || job.kind === 'LIST'
  || (job.kind === 'IMPORT' && job.projectId === props.projectId)) ?? [])
const jobs = computed(() => history.value.slice(0, more.value ? undefined : 4))
let timer: ReturnType<typeof setTimeout>
let generation = 0
let closed = false

async function load() {
  clearTimeout(timer)
  if (closed || document.hidden) return
  const marker = ++generation
  loading.value = true
  try {
    const result = await get<DesktopState>(tenant, '/devices')
    if (marker !== generation) return
    now.value = Date.now()
    if (pairing.value && (Date.parse(pairing.value.expiresAt) <= now.value ||
      result.devices.some(d => d.state === 'PENDING' && !waiting.value.some(w => w.id === d.id)))) {
      pairing.value = undefined
      adding.value = false
    }
    const first = !state.value
    state.value = result
    selected.value = selectedDesktop(active.value, selected.value, first)
    if (!waiting.value.some(d => d.id === checked.value?.id && d.fingerprint === checked.value.fingerprint)) {
      checked.value = undefined
    }
    readError.value = ''
  } catch (e) {
    if (marker !== generation) return
    readError.value = message(e)
    if ([401, 403, 404].includes((e as { status: number }).status)) {
      state.value = pairing.value = checked.value = undefined
    }
  } finally {
    if (marker === generation) {
      loading.value = false
      const watching = pairing.value || waiting.value.length || state.value?.jobs.some(pending) || device.value?.online === false
      if (!closed && !document.hidden && !readError.value) timer = setTimeout(load, watching ? 3000 : 12000)
    }
  }
}
function visibility() {
  if (!busy.value) void load()
}
onMounted(() => {
  document.addEventListener('visibilitychange', visibility)
  void load()
  // Most installations distribute the helper separately.
  void get<{ items: AgentPackage[] }>(tenant, '/devices/packages')
    .then(result => { if (!closed) packages.value = packageLinks(tenant, result.items) })
    .catch(() => { packages.value = [] })
})
onBeforeUnmount(() => {
  closed = true
  generation++
  clearTimeout(timer)
  document.removeEventListener('visibilitychange', visibility)
})

// Prevent an earlier poll from overwriting a newer authorization or queue change.
async function mutate(action: () => Promise<unknown>) {
  if (busy.value || readError.value || closed) return false
  generation++
  clearTimeout(timer)
  loading.value = false
  busy.value = true
  failure.value = ''
  try {
    await action()
    return true
  } catch (e) {
    failure.value = message(e)
    owner.value?.scrollIntoView({ block: 'start' })
    return false
  } finally {
    await load()
    busy.value = false
  }
}

function pair() {
  return mutate(async () => {
    copied.value = ''
    pairing.value = await post<Pairing>(tenant, '/devices/pairing', { confirmed: true })
  })
}
async function copyCode() {
  if (!pairing.value) return
  try {
    await navigator.clipboard.writeText(pairing.value.code)
    copied.value = '已复制'
  } catch { copied.value = '请选中配对码手动复制' }
}
const path = (id: string) => '/devices/' + encodeURIComponent(id)
function approve(item: DesktopDevice) {
  if (checked.value?.id !== item.id) return
  const fingerprint = checked.value.fingerprint
  return mutate(async () => {
    await post(tenant, path(item.id) + '/approve', pairingApproval(item, fingerprint))
    selected.value = item.id
    justApproved.value = { id: item.id, until: Date.now() + 15000 }
    checked.value = undefined
    adding.value = false
  })
}
function revoke(id: string) {
  return mutate(async () => {
    await post(tenant, path(id) + '/revoke', { confirmed: true })
    removing.value = ''
    checked.value = undefined
  })
}
async function queue(id: string, command: object) {
  if (id !== device.value?.id) return false
  return mutate(() => write(tenant, path(id) + '/jobs', command))
}
async function bind(id: string, command: object) {
  if (!props.projectId || id !== device.value?.id) return false
  return mutate(() => write(tenant, path(id) + '/bindings', command))
}
function cancel(id: string) {
  return mutate(() => post(tenant, '/devices/jobs/' + encodeURIComponent(id) + '/cancel', { confirmed: true }))
}
function viewList(job: DesktopJob) {
  if (job.deviceId !== device.value?.id) return
  tasks.value?.viewList(job.date)
  owner.value?.scrollIntoView({ block: 'start' })
}
async function addDevice() {
  adding.value = true
  await nextTick()
  owner.value?.scrollIntoView({ block: 'start' })
}
</script>

<template>
  <el-drawer :model-value="true" :title="projectId ? '从 WeLink 选择会议' : 'WeLink 桌面助手'" class="tf-drawer" append-to-body size="min(560px, 100vw)"
    :close-on-click-modal="false" :show-close="!busy" :close-on-press-escape="!busy" :before-close="() => emit('close')">
    <div class="ux-surface tf-form tf-stack welink-assistant">
      <div ref="owner" class="tf-row tf-between identity">
        <div>当前账号 · <strong>{{ actor }}</strong><p class="ux-caption">{{ directory.tenant.name }}</p></div>
        <button class="team-icon" title="刷新助手状态" aria-label="刷新助手状态" :disabled="busy || loading" @click="load">
          <RefreshCw :size="16"/>
        </button>
      </div>
      <p v-if="readError" class="tf-error" role="alert">
        {{ readError }} <button class="tf-link" :disabled="loading" @click="load">重新读取</button>
      </p>
      <p v-else-if="!state" role="status">正在读取助手状态…</p>
      <p v-if="failure" class="tf-error" role="alert">{{ failure }} <button class="tf-link" @click="failure = ''; load()">刷新状态</button></p>
      <div v-if="state" class="tf-stack" :inert="busy || !!readError">
        <section v-if="(!active.length && !waiting.length) || adding || pairing" class="tf-stack">
          <h3 class="ux-section-title">连接你的电脑</h3>
          <p>配对时开启登录自启，以后登录电脑时助手会自动在后台运行。打开工作台即可使用。</p>
          <p>默认从专用文件夹导入转写，生成私密纪要草稿，不读取聊天记录。</p>
          <div class="tf-stack tf-card">
            <WeLinkInstaller :packages="packages"/>
            <p>在助手中输入工作台地址和设备名，再粘贴 20 位一次性配对码。请勿转发配对码。</p>
            <strong v-if="origin.startsWith('https://')" class="address">{{ origin }}</strong>
            <p v-else class="tf-alert">桌面助手需要 HTTPS 地址。请向管理员获取本工作台的安全访问地址。</p>
            <template v-if="pairing">
              <div class="tf-row">
                <strong class="pairing-code">{{ pairing.code }}</strong>
                <button class="tf-btn" @click="copyCode"><Copy :size="15"/>复制配对码</button>
                <span role="status">{{ copied }}</span>
              </div>
              <p role="status">等待电脑连接，配对码于 {{ dateTime(pairing.expiresAt) }} 失效。</p>
            </template>
            <div v-else class="tf-row">
              <button class="tf-btn primary" @click="pair">生成配对码</button>
              <button v-if="active.length" class="tf-btn" @click="adding = false">取消</button>
            </div>
          </div>
        </section>
        <section v-for="item in waiting" :key="item.id" class="tf-card tf-stack">
          <h3 class="ux-section-title">核对设备 · {{ item.name }}</h3>
          <p>允许{{ item.capabilities.map(kind => operationNames[kind]).join('、') }}。配对后授权有效期为 90 天，可随时撤销。</p>
          <p v-if="item.targets.length">接收对象 · {{ item.targets.join('、') }}</p>
          <p>请核对助手显示的组织、账号、设备指纹和权限。如有差异，请拒绝配对。</p>
          <code class="fingerprint">{{ item.fingerprint }}</code>
          <p>核对无误后，在助手中输入 <strong>YES</strong> 授权并开启登录自启，再在此确认配对。助手提示已在后台运行后即可关闭窗口。</p>
          <p>也可输入 <strong>ONCE</strong>，仅本次在前台运行，使用期间请保持助手窗口打开。</p>
          <label class="tf-check">
            <input type="checkbox" :checked="checked?.id === item.id" @change="checked = checked?.id === item.id ? undefined : item"/>
            我已核对设备指纹
          </label>
          <div class="tf-buttons">
            <button class="tf-btn" @click="revoke(item.id)">拒绝配对</button>
            <button class="tf-btn primary" :disabled="checked?.id !== item.id || checked.fingerprint !== item.fingerprint" @click="approve(item)">确认配对</button>
          </div>
        </section>
        <label v-if="active.length > 1 || (active.length && !device)" class="tf-field"><span>当前电脑</span>
          <select v-model="selected" @change="removing = ''">
            <option disabled value="">选择本次操作的电脑</option>
            <option v-for="item in active" :key="item.id" :value="item.id">{{ item.online ? '在线' : '离线' }} · {{ item.fingerprint.slice(-8) }} · {{ item.name }}</option>
          </select>
        </label>
        <template v-if="device">
          <section class="tf-stack">
            <div class="tf-row" role="status">
              <strong class="device-name"><Laptop :size="18"/>{{ device.name }}</strong>
              <span class="tf-chip" :class="device.online ? 'done' : 'warn'">{{ device.online ? '在线' : '离线' }}</span>
              <span v-if="mode" class="ux-caption">{{ mode }}</span>
              <span v-if="device.lastSeenAt" class="ux-caption">最近连接 {{ dateTime(device.lastSeenAt) }}</span>
            </div>
            <p v-if="connecting" class="tf-hint" role="status">配对已确认，正在等待助手连接。若已选择登录自启，请等助手提示已在后台运行后再关闭窗口。</p>
            <p v-else-if="!device.online" class="tf-hint">请确认这台电脑已登录并联网。若已暂停，请按「设备管理」中的说明恢复。助手上线后会处理未过期的排队操作。</p>
            <details v-if="!connecting && !adding && !pairing && (!device.online || device.runtimeMode !== 'LOGIN')" :key="'setup-' + device.id">
              <summary>如何开启登录自启？</summary>
              <div class="tf-stack">
                <p>在这台电脑上启动一次新版助手。若助手正在前台运行，请先退出。授权有效期内无需重新配对。</p>
                <WeLinkInstaller :packages="packages"/>
                <p>核对组织、账号、设备指纹和权限后，在助手中输入 <strong>YES</strong>。设置完成后即可关闭窗口，以后登录电脑时助手会自动在后台运行。</p>
              </div>
            </details>
            <details :key="device.id">
              <summary>设备管理</summary>
              <div class="tf-stack">
                <p>在电脑上打开助手设置，可查看转写文件夹、暂停或恢复助手、关闭登录自启。Windows 双击 <code>Settings.cmd</code>，macOS 和 Linux 在解压目录运行 <code>./local-agent settings</code>。</p>
                <p>已授权 · {{ device.capabilities.map(kind => operationNames[kind]).join('、') }}</p>
                <p class="ux-caption">授权有效期至 {{ dateTime(device.expiresAt) }}</p>
                <code class="fingerprint">{{ device.fingerprint }}</code>
                <template v-if="removing === device.id">
                  <p>撤销「{{ device.name }}」的授权将取消排队中的操作。已开始发送的消息可能无法撤回，重新连接需再次配对。</p>
                  <div class="tf-row">
                    <button class="tf-btn" @click="removing = ''">取消</button>
                    <button class="tf-btn danger" @click="revoke(device.id)">确认撤销</button>
                  </div>
                </template>
                <div v-else class="tf-row">
                  <button v-if="!adding && !pairing" class="tf-btn" @click="addDevice">配对另一台电脑</button>
                  <button class="tf-link danger" @click="removing = device.id">撤销授权</button>
                </div>
              </div>
            </details>
          </section>
          <WeLinkTasks ref="tasks" :key="device.id" :directory="directory" :jobs="state.jobs" :device="device" :now="now" :queue="queue"
            :project-id="projectId" :bindings="state.bindings ?? []" :bind="bind"/>
        </template>
        <section v-if="jobs.length" class="tf-stack tf-section">
          <h3 class="ux-section-title">最近操作</h3>
          <article v-for="job in jobs" :key="job.id">
            <div class="tf-row tf-between">
              <strong>{{ operationNames[job.kind] }}<template v-if="job.title || job.date || job.target"> · {{ job.title || job.date || job.target }}</template></strong>
              <span role="status" class="tf-chip" :class="{ done: job.state === 'SUCCEEDED', warn: ['FAILED','UNCERTAIN','EXPIRED'].includes(job.state) }">
                {{ stateNames[job.state] }}
              </span>
            </div>
            <p class="ux-caption">
              {{ state.devices.find(d => d.id === job.deviceId)?.name || '历史设备' }} · {{ dateTime(job.createdAt) }}
              <template v-if="job.state === 'QUEUED'"> · {{ dateTime(job.expiresAt) }} 到期</template>
            </p>
            <p v-if="job.state === 'UNCERTAIN'" class="tf-alert">请先在 WeLink 核对执行结果，避免重复提交。</p>
            <p v-else-if="job.state === 'FAILED'" class="tf-error">请在电脑上检查助手配置和 WeLink 数据源。</p>
            <p v-if="job.receipt">{{ job.receipt }}</p>
            <button v-if="job.state === 'QUEUED'" class="tf-link" @click="cancel(job.id)">取消排队</button>
            <button v-else-if="job.kind === 'IMPORT' && job.state === 'SUCCEEDED' && job.meetingId" class="tf-link"
              @click="emit('meeting', job.meetingId)">打开草稿</button>
            <button v-else-if="device && usableList(job, device, now)" class="tf-link" @click="viewList(job)">查看列表</button>
          </article>
          <button v-if="history.length > 4" class="tf-link" @click="more = !more">{{ more ? '收起' : '查看更多操作' }}</button>
        </section>
        <details v-if="revoked.length" class="tf-section">
          <summary>已撤销的设备 · {{ revoked.length }}</summary>
          <p v-for="item in revoked" :key="item.id">{{ item.name }} · {{ dateTime(item.createdAt) }} 配对</p>
        </details>
      </div>
    </div>
  </el-drawer>
</template>

<style scoped>
.welink-assistant .tf-row > * { min-width: 0; }
.identity > div { flex: 1; }
.device-name { display: flex; gap: 8px; align-items: center; }
.welink-assistant .team-icon { flex-shrink: 0; }
.address, .pairing-code, .fingerprint { user-select: all; }
.pairing-code { font-size: var(--font-section); letter-spacing: .08em; }
.fingerprint { padding: 8px; border-radius: 6px; background: var(--surface-subtle); }
article { display: grid; grid-template-columns: minmax(0, 1fr); justify-items: start; gap: 6px; }
article > .tf-row { width: 100%; }
</style>
