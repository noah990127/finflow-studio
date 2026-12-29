<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref } from 'vue'
import { get, post } from './api'
import { announcePermissions, permissionPath, releaseOnce, type PermissionView } from './agentPermissions'

const props = defineProps<{ tenant: string; actor: string; organization: string; prompt?: boolean }>()
const emit = defineEmits<{ ready: [view: PermissionView]; changed: [remembered: boolean] }>()
const view = ref<PermissionView>()
const selected = ref<string[]>([])
const remember = ref(true)
const busy = ref(false)
const failed = ref('')
const sources: Record<string,string> = { MESSAGE:'消息草稿', WELINK:'日程', DESKTOP_NOTES:'纪要' }
const labels: Record<string,string> = { notes:'已发布会议纪要', wetask:'WeTask', outlook:'Outlook' }
let closed = false
onBeforeUnmount(() => { closed = true })
function otherDevice(id: string) {
  return id.startsWith('device/') && selected.value.some(k=>k.startsWith('device/') && k!==id)
}
async function load() {
  const retry = !!failed.value
  view.value = undefined
  failed.value = ''
  try {
    const current = await get<PermissionView>(props.tenant, permissionPath)
    if (closed) return
    if (current.actor !== props.actor) {
      failed.value = '登录账号已变化，请刷新工作台。'
      return
    }
    if (current.remembered) remember.value = true
    view.value = current
    selected.value = [...current.active, ...current.inactive]
    if (props.prompt && current.remembered && !retry) emit('ready',current)
  } catch { failed.value = '无法核对授权，请重新读取。' }
}
onMounted(load)
async function apply(revoke = false) {
  const old = view.value
  if (!old || busy.value) return
  const once = props.prompt && !remember.value && !revoke
  const tenant = props.tenant
  busy.value = true
  try {
    const current = await post<PermissionView>(tenant,permissionPath,{
      revision:old.revision, catalog:old.catalog, confirmed:true,
      mode: revoke ? 'REVOKE' : once ? 'ONCE' : 'REMEMBER', selected: revoke ? [] : selected.value,
    })
    if (closed && once) releaseOnce(tenant,current.revision)
    if (!closed) {
      if (props.prompt) emit('ready',current)
      else emit('changed',current.remembered)
    }
    if (!once) announcePermissions({tenant,revision:current.revision})
  } catch {
    failed.value = '未能确认保存结果，授权或可用连接可能已变更。请重新读取后核对。'
  } finally { busy.value = false }
}
</script>

<template>
  <section class="permissions ux-surface" aria-label="工作台 Agent 授权">
    <p v-if="failed" role="alert">{{ failed }} <button class="tf-link" type="button" @click="load">重新读取</button></p>
    <p v-else-if="!view" role="status">核对授权中…</p>
    <template v-else>
      <p v-if="prompt && view.remembered" role="status">已有保存的授权，请重新核对选择。</p>
      <strong>{{ prompt ? '允许工作台 Agent 按需使用资料？' : '管理 Agent 授权' }}</strong>
      <p>仅限本人在「{{ organization }}」的个人和团队对话。工作台模型会收到脱敏问题、当前对话最近四轮和有权查看的工作摘要，包含可见项目已发布的标准与方法节选。不会读取个人流程私稿。</p>
      <div v-if="view.options.length || view.inactive.length" class="choices">
        <label v-for="o in view.options" :key="o.id">
          <input v-model="selected" type="checkbox" :aria-label="o.label" :value="o.id" :disabled="busy || otherDevice(o.id)"/>
          {{ o.label }}{{ o.id.startsWith('device/') ? '（'+o.sources.map(s=>sources[s]).join('、')+'）' : '' }}
          <span v-if="view.changed.includes(o.id)" class="ux-caption">范围已变化，请重新选择</span>
        </label>
        <label v-for="id in view.inactive" :key="id">
          <input v-model="selected" type="checkbox" :value="id" :disabled="busy || otherDevice(id)"/>
          {{ labels[id] || '原 WeLink 设备' }}（暂不可用，可取消）
        </label>
      </div>
      <p class="ux-caption">勾选后可跨项目查询、核对该来源近 24 小时的操作状态并准备草稿。写入和发送仍需逐项确认。</p>
      <label v-if="prompt && !view.remembered"><input v-model="remember" type="checkbox" :disabled="busy"/>记住我的选择</label>
      <p v-if="prompt && !view.remembered && !remember" class="ux-caption">仅本次对话有效，最长 8 小时。</p>
      <p v-if="!prompt" class="ux-caption">{{ view.remembered ? '已记住授权' : '尚未记住授权' }}。保存或撤销后需重新开始对话。撤销不会解绑账号或取消已提交的操作。</p>
      <div class="actions">
        <button type="button" class="team-btn" :disabled="busy" @click="apply()">{{ prompt ? '允许并继续' : '保存授权' }}</button>
        <button v-if="!prompt" type="button" class="tf-link revoke" :disabled="busy" @click="apply(true)">撤销全部授权</button>
      </div>
    </template>
  </section>
</template>

<style scoped>
.permissions { margin-block:10px; padding:12px; background:#f6f8fc; border-radius:10px; overflow-wrap:anywhere; line-height:1.55 }
p { margin:6px 0 }
.choices, .actions { display:flex; gap:4px 16px; align-items:center; flex-wrap:wrap }
label { display:flex; align-items:center; gap:6px; min-height:36px }
input { flex:none; width:16px; height:16px }
.actions { margin-top:6px }
button { min-height:36px }
.revoke { color:#a03327 }
</style>
