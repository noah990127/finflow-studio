<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { Monitor, Eye, Hand, Play, RefreshCw, Maximize, LoaderCircle } from 'lucide-vue-next'
import { api, type BrowserViewerState } from '../api/client'
import type RFB from '@novnc/novnc'

const props = defineProps<{ taskId: string }>()
const emit = defineEmits<{ ended: [taskId: string] }>()
const canvas = ref<HTMLDivElement | null>(null), root = ref<HTMLElement | null>(null)
const fallbackFullscreen = ref(false)
const state = ref<BrowserViewerState>({ available: false }), connected = ref(false), loading = ref(true), busy = ref(false), error = ref('')
const mode = computed(() => state.value.interactive ? 'control' : 'view')
const takeoverText = computed(() => state.value.takeoverRequested ? '等待接管' : state.value.takeoverMode ? '接管核对' : '接管协助')
const returnText = computed(() => state.value.preparationHandoff ? '未上传或提交，继续准备' : state.value.humanRecovery ? '交还并核验' : state.value.takeoverMode === 'fixed' ? '结束核对' : '交还 Agent')
const label = computed(() => state.value.humanRecovery ? (state.value.interactive ? '等待人工核对 · 现场保留' : '正在核验人工操作结果') : state.value.teaching ? '示教中 · 记录页面导航' : state.value.interactive ? '你正在操作' : state.value.takeoverRequested ? '等待安全暂停' : state.value.state === 'input-required' ? '等待确认' : 'Agent 正在操作')
let connection: RFB | undefined, connectionKey = '', generation = 0, timer: ReturnType<typeof setInterval> | undefined, polling = false, disposed = false, retryAt = 0
const terminal = new Set(['completed','failed','canceled','rejected'])
function disconnect() {
  generation++; const old = connection; connection = undefined; connectionKey = ''; connected.value = false
  old?.disconnect(); canvas.value?.replaceChildren()
}
async function connect() {
  if (disposed || !canvas.value || !state.value.available) return
  const key = `${mode.value}:${state.value.promptId ?? 0}`
  if (connection && connectionKey === key) return
  disconnect(); const current = generation; connectionKey = key; loading.value = true
  try {
    const ticket = await api.browserViewerTicket(props.taskId, mode.value)
    if (current !== generation || disposed || !canvas.value) return
    if (!/^\/browser-view\/socket\?ticket=[A-Za-z0-9_-]{32,100}$/.test(ticket.path) || ticket.mode !== mode.value) throw new Error('浏览器画面连接无效')
    const { default: Viewer } = await import('@novnc/novnc')
    if (current !== generation || disposed || !canvas.value) return
    const url = new URL(ticket.path, window.location.origin); url.protocol = window.location.protocol === 'https:' ? 'wss:' : 'ws:'
    const rfb = new Viewer(canvas.value, url.toString(), { shared: true }); connection = rfb
    rfb.viewOnly = mode.value !== 'control'; rfb.scaleViewport = true; rfb.resizeSession = false; rfb.qualityLevel = 5; rfb.compressionLevel = 5
    rfb.addEventListener('connect', () => { if (generation === current) { connected.value = true; loading.value = false; error.value = ''; if (mode.value === 'control') rfb.focus() } })
    rfb.addEventListener('disconnect', () => { if (generation !== current) return; connection = undefined; connected.value = false; loading.value = false; error.value = '实时画面连接已断开，正在检查任务状态'; retryAt=Date.now()+3000 })
    rfb.addEventListener('securityfailure', () => { if (generation === current) error.value = '浏览器画面授权已失效，请刷新状态' })
  } catch (e) { if (generation === current) { error.value = e instanceof Error ? e.message : '无法连接浏览器画面'; loading.value = false; retryAt=Date.now()+3000 } }
}
async function refresh() {
  if (polling || disposed || busy.value) return
  polling = true
  try {
    const next = await api.browserViewerStatus(props.taskId)
    if (disposed) return
    state.value = next
    if (next.state && terminal.has(next.state)) { disconnect(); emit('ended', props.taskId); return }
    if (!next.available) { disconnect(); loading.value = false; error.value = ''; return }
    if (Date.now()>=retryAt || connectionKey !== `${mode.value}:${state.value.promptId ?? 0}`) await connect()
  } catch (e) { if (!disposed) { disconnect(); loading.value = false; error.value = e instanceof Error ? e.message : '浏览器状态暂不可用' } }
  finally { polling = false }
}
async function action(command: 'takeover' | 'resume') {
  if (busy.value) return
  busy.value = true; error.value = ''
  try {
    if (command === 'resume') disconnect() // Server independently revokes all control sockets.
    await api.browserAgentControl(props.taskId, command, state.value.promptId)
  } catch (e) { error.value = e instanceof Error ? e.message : '操作未完成' }
  finally { busy.value = false; await refresh() }
}
async function fullscreen() { if (fallbackFullscreen.value) { fallbackFullscreen.value=false; return }; try { if (document.fullscreenElement) await document.exitFullscreen(); else if (root.value?.requestFullscreen) await root.value.requestFullscreen(); else fallbackFullscreen.value=true } catch { fallbackFullscreen.value=true } }
onMounted(() => { void refresh(); timer = setInterval(refresh, 2000) })
onBeforeUnmount(() => { disposed = true; clearInterval(timer); disconnect() })
</script>

<template>
  <section ref="root" class="live-browser" :class="{'live-fallback-fullscreen':fallbackFullscreen}" aria-label="实时浏览器">
    <header class="live-header">
      <div class="live-title"><Monitor :size="19"/><div><h2>实时浏览器</h2><span>{{ state.available ? label : '等待浏览器画面' }}</span></div></div>
      <div class="live-actions">
        <button v-if="state.available && !state.interactive" type="button" :disabled="busy || !state.canTakeover || state.takeoverRequested" :title="state.takeoverMode === 'fixed' ? '当前阶段仅能人工核对，交还后不会自动执行剩余提交' : state.takeoverMode === 'verification' ? '暂停并人工核对当前页面' : '在安全操作边界暂停 Agent'" @click="action('takeover')"><Hand :size="15"/>{{ takeoverText }}</button>
        <button v-if="state.interactive" type="button" class="live-primary" :disabled="busy" @click="action('resume')"><Play :size="15"/>{{ returnText }}</button>
        <button type="button" title="刷新画面" aria-label="刷新画面" @click="disconnect(); retryAt=0; refresh()"><RefreshCw :size="16"/></button>
        <button type="button" title="全屏查看" aria-label="全屏查看" @click="fullscreen"><Maximize :size="16"/></button>
      </div>
    </header>
    <div class="live-content">
      <div ref="canvas" class="vnc-canvas" :class="{visible:connected}" />
      <div v-if="!connected" class="live-placeholder"><LoaderCircle v-if="loading" :size="25" class="live-spin"/><Monitor v-else :size="28"/><strong>{{ error || (loading ? '正在连接远程浏览器…' : '浏览器正在准备或收尾') }}</strong><small>关闭画面不会停止正在执行的业务。</small></div>
    </div>
    <footer><Eye :size="14"/><span>{{ state.preparationHandoff ? '仅协助调整草稿，未人工上传或提交时可交还。随后外部操作需要明确确认。' : state.humanRecovery ? (state.interactive ? '已暂停并保留浏览器；请核对现场，交还后核验，不会自动重复上传或提交。' : '正在核验当前现场，不会自动重复提交。') : state.teaching ? '已开启示教：记录普通链接导航，不记录输入、登录或提交。交还后 Agent 继续。' : state.interactive ? (state.takeoverMode === 'fixed' ? '人工核对期间保留当前画面；结束后不自动继续剩余固定操作。' : state.takeoverMode === 'verification' ? '人工核对当前页面，交还后仅继续只读核验。' : '你可以直接在画面内操作；交还后 Agent 才会继续。') : state.takeoverRequested ? '当前步骤结束后开放接管，等待期间保持只读。' : state.state === 'input-required' ? '请在 Agent 对话中完成确认，画面保持只读。' : state.teachingResult?.unsupported ? '人工协助的未录制操作不会被自动重放；是否继续以当前任务状态为准。' : state.teachingResult ? `已记录 ${state.teachingResult.count} 个示教导航步骤 · Agent 正在继续` : '实时查看 · Agent 操作期间画面只读' }}</span></footer>
  </section>
</template>

<style scoped>
.live-browser{display:flex;flex-direction:column;min-width:0;height:100%;min-height:420px;background:#f5f8fc;color:#344b65;overflow:hidden}
.live-header{display:flex;align-items:center;justify-content:space-between;gap:12px;padding:12px 16px;background:white;border-bottom:1px solid #dce5ee;flex-wrap:wrap}
.live-title{display:flex;align-items:center;gap:9px;min-width:0}.live-title svg{color:#236dcc;flex:none}.live-title h2{font-size:15px;margin:0;font-weight:600}.live-title span{font-size:12px;color:#718399}
.live-actions{display:flex;gap:7px;align-items:center;flex-wrap:wrap}.live-actions button{display:flex;gap:5px;align-items:center;justify-content:center;height:32px;padding:0 9px;border:1px solid #d5e0ec;border-radius:5px;color:#516981;background:#fff;font-size:12px;cursor:pointer}.live-actions button:disabled{opacity:.5;cursor:not-allowed}.live-actions .live-primary{color:#fff;background:#216ac8;border-color:#216ac8}
.live-content{position:relative;flex:1;min-height:240px;display:grid;place-items:center;background:#e8edf3;overflow:hidden}.vnc-canvas{position:absolute;inset:0;opacity:0;pointer-events:none}.vnc-canvas.visible{opacity:1;pointer-events:auto}.vnc-canvas :deep(canvas){outline:none}
.live-placeholder{z-index:1;display:grid;justify-items:center;gap:12px;padding:24px;text-align:center;color:#718399;font-size:13px}.live-placeholder svg{color:#6c89ab}.live-placeholder small{font-size:12px;color:#8292a4}.live-spin{animation:live-spin 1s linear infinite}@keyframes live-spin{to{transform:rotate(360deg)}}
footer{display:flex;align-items:center;gap:7px;padding:10px 16px;background:#fff;border-top:1px solid #dce5ee;color:#718399;font-size:12px}.live-browser:fullscreen{height:100dvh;min-height:0}.live-fallback-fullscreen{position:fixed;inset:0;z-index:2900;height:100dvh;min-height:0}
</style>
