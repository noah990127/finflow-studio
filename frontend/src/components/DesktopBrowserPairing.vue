<script setup lang="ts">
import { ref, onMounted, onBeforeUnmount } from 'vue'
import { api } from '../api/client'

const info = ref<Awaited<ReturnType<typeof api.desktopBrowser>>>()
function deviceLink(tenant?: string) {
  return '#/team?' + new URLSearchParams({ entry: 'device', tenant: tenant ?? '' })
}
const code = ref('')
const error = ref('')
const pending = ref(false)
const busy = ref(false)
const confirm = ref(false)
let timer: ReturnType<typeof setInterval>
let closed = false
async function update(action: 'status' | 'pair' | 'revoke' = 'status') {
  if (busy.value || closed) return
  busy.value = true
  try {
    const next = await api.desktopBrowser(action, code.value.trim())
    if (closed) return
    info.value = next
    error.value = ''
    if (action === 'pair') {
      pending.value = true
      code.value = ''
    }
    if (next.paired || action === 'revoke') pending.value = false
    if (action === 'revoke') confirm.value = false
  } catch (e) {
    error.value = (e as Error).message
  } finally {
    busy.value = false
  }
}
onMounted(() => {
  void update()
  timer = setInterval(() => {
    if (info.value?.mode === 'desktop' && !document.hidden && !code.value && !confirm.value) void update()
  }, 4000)
})
onBeforeUnmount(() => { closed = true; clearInterval(timer) })
</script>

<template>
  <section v-if="info?.mode === 'desktop' || error" class="ux-surface desktop" aria-label="本机浏览器">
    <div class="row">
      <strong>本机浏览器</strong>
      <span class="ux-caption">{{ info?.online ? '已连接' : info?.paired ? '电脑离线' : pending ? '待确认' : info?.unified ? '未授权' : '未配对' }}</span>
    </div>
    <template v-if="info?.unified">
      <p>{{ info.online ? '网页操作在你的电脑上进行，可随时接管。' : info.paired ? '网页操作已授权，等待电脑连接。请确认已登录电脑，桌面助手未暂停。' : '在桌面助手开启网页操作，已配对电脑无需再次安装。' }}</p>
      <div class="row"><a class="team-btn" :href="deviceLink(info.tenant)">管理桌面助手</a></div>
    </template>
    <p v-else-if="pending">请在电脑上的浏览器助手核对账号并确认。若已超时，取消后重新配对。</p>
    <form v-else-if="info && !info.paired" @submit.prevent="update('pair')">
      <p>打开电脑上的浏览器助手，输入它显示的配对码。网页操作会在这台电脑的独立窗口中进行。</p>
      <div class="row">
        <input v-model="code" placeholder="16 位配对码" aria-label="浏览器配对码" maxlength="16" autocomplete="off" spellcheck="false" />
        <button class="team-btn primary" :disabled="busy || code.trim().length !== 16">连接电脑</button>
      </div>
    </form>
    <p v-else-if="info?.paired">{{ info.online ? '请在独立窗口登录网站。任务执行时可暂停接管。' : '请在配对电脑上启动浏览器助手。离线时不会改到服务器执行。' }}</p>
    <div v-if="!info?.unified && (info?.paired || pending)" class="row">
      <span v-if="confirm">断开将中止本机任务，已提交的操作不会撤回。</span>
      <button v-if="confirm" :disabled="busy" @click="update('revoke')">确认断开</button>
      <button :disabled="busy" @click="confirm = !confirm">{{ confirm ? '返回' : pending ? '取消配对' : '解除绑定' }}</button>
    </div>
    <p v-if="error" role="alert">{{ error }}</p>
  </section>
</template>

<style scoped>
.desktop { display:grid; gap:8px; padding:12px 0; border-bottom:1px solid var(--line); overflow-wrap:anywhere; }
.row { display:flex; align-items:center; flex-wrap:wrap; gap:8px; }
form { display:grid; gap:8px; min-width:0; }
input { min-width:0; flex:1 1 160px; padding:7px; border:1px solid var(--line); border-radius:6px; background:transparent; color:inherit; }
p { margin:0; }
</style>
