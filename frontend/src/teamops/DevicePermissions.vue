<script setup lang="ts">
import { computed, ref, onMounted, onBeforeUnmount } from 'vue'
import { api } from '../api/client'
import type { DesktopDevice, DesktopGrants } from './welink'

// The parent keys this editor by device and grant revision. Polling preserves
// unsaved choices, but a concurrent authorization change invalidates them.
const props = defineProps<{ device: DesktopDevice; grants: DesktopGrants }>()
const emit = defineEmits<{ change: [next: DesktopGrants]; save: [next: DesktopGrants] }>()
const connection = ref('正在确认浏览器连接…')
let timer: ReturnType<typeof setInterval>
async function checkBrowser() {
  if (!props.grants.browser || document.hidden) return
  try {
    const status = await api.desktopBrowser('status')
    connection.value = status.unified && status.online && status.device === props.device.id
      ? '本机浏览器已连接' : '等待浏览器连接。长时间未连接时，请核对助手版本和本机运行环境。'
  } catch { connection.value = '暂时无法确认浏览器连接，请检查工作台网络。' }
}
onMounted(() => {
  if (props.grants.browser) {
    void checkBrowser()
    timer = setInterval(checkBrowser, 10000)
  }
})
onBeforeUnmount(() => clearInterval(timer))
const draft = ref({ ...props.grants })
const changed = computed(() => (['meetings', 'send', 'browser'] as const).some(k => draft.value[k] !== props.grants[k]))
</script>

<template>
  <fieldset class="tf-stack grants" @change="emit('change', { ...draft })">
    <legend>这台电脑可以做什么</legend>
    <p class="ux-caption">这里的设置对你在所有工作台的操作生效。团队资料与 Agent 授权仍按组织隔离。</p>
    <label class="tf-check">
      <input type="checkbox" v-model="draft.meetings"/>
      {{ device.meetingSource === 'CLI' ? '读取 WeLink 会议和转写' : '读取专用文件夹中的会议转写' }}
    </label>
    <label v-if="device.available?.includes('SEND')" class="tf-check">
      <input type="checkbox" v-model="draft.send"/>发送消息到 {{ device.targets.join('、') }}
    </label>
    <label class="tf-check"><input type="checkbox" v-model="draft.browser"/>在本机独立浏览器操作网页</label>
    <p v-if="device.state === 'PENDING'" class="ux-caption">只勾选需要的权限，之后可随时调整。</p>
    <p v-else-if="grants.browser && draft.browser" role="status">{{ connection }}</p>
    <p v-if="draft.browser" class="ux-caption">仅供本人使用，网站仍需单独授权。你可以在电脑上接管操作。</p>
    <p v-if="grants.meetings && !draft.meetings">将取消待处理的会议任务，周期会议自动处理需要重新开启。</p>
    <p v-if="(grants.send && !draft.send) || (grants.browser && !draft.browser)">将停止派发对应任务，已提交的操作无法撤回。</p>
    <div v-if="device.state === 'ACTIVE' && changed" class="tf-row">
      <button class="tf-btn primary" @click="emit('save', { ...draft })">保存权限</button>
      <button class="tf-btn" @click="draft = { ...grants }">取消</button>
    </div>
    <p v-else-if="device.state === 'ACTIVE' && !draft.meetings && !draft.browser && !draft.send" class="ux-caption">会议、消息和浏览器权限均已关闭。桌面提醒可单独设置。</p>
  </fieldset>
</template>

<style scoped>
.grants { min-width:0; padding:12px; border:1px solid var(--line); border-radius:8px; overflow-wrap:anywhere; }
legend { font-weight:600; }
</style>
