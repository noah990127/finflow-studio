<script setup lang="ts">
import { onMounted, ref } from 'vue'
import CompanyPortals from './CompanyPortals.vue'
import { api, type UserAccount } from '../api/client'
const props = defineProps<{ username: string; admin?: boolean }>()
const emit = defineEmits<{ close: [] }>()
const password = ref(''), current = ref(''), confirmation = ref(''), error = ref(''), message = ref(''), busy = ref(false)
const feedback = ref<Awaited<ReturnType<typeof api.supportFeedback>>>([])
const metrics = ref<Awaited<ReturnType<typeof api.experienceMetrics>>>()
const supportLabels: Record<string,string> = { OPEN: '待处理', IN_PROGRESS: '处理中', RESOLVED: '已解决' }
async function updateFeedback(item: typeof feedback.value[number]) { await perform(async () => { await api.updateSupportFeedback(item.id,item.status,item.resolution,item.revision); feedback.value=await api.supportFeedback() }) }
function loadMetrics(event: Event) { if ((event.target as HTMLDetailsElement).open) void perform(async () => { metrics.value = await api.experienceMetrics() }) }
const enterprise = ref<boolean>()
const accounts = ref<UserAccount[]>([]), invited = ref(''), link = ref(''), expires = ref('')
async function perform(action: () => Promise<void>) { if (busy.value) return; busy.value = true; error.value = ''; message.value = ''; try { await action() } catch (e) { error.value = e instanceof Error ? e.message : '操作未完成，请重试' } finally { busy.value = false } }
function loadFeedback(event: Event) { if ((event.target as HTMLDetailsElement).open) void perform(async () => { feedback.value = await api.supportFeedback() }) }
async function reload() {
  if (props.admin) {
    enterprise.value = false
    accounts.value = await api.accounts()
  } else enterprise.value = !!(await api.me()).enterprise
}
async function change() {
  if (password.value !== confirmation.value) { error.value = '两次新密码输入不一致'; return }
  await perform(async () => { await api.changePassword(current.value, password.value); current.value = ''; password.value = ''; confirmation.value = ''; message.value = '密码已更新，其他登录会话已失效。' })
}
async function invite(username: string, reset = false) {
  link.value = ''
  await perform(async () => { const result = await api.inviteAccount(username, reset); link.value = `${location.origin}${location.pathname}#/join?token=${encodeURIComponent(result.token)}`; expires.value = new Date(result.expiresAt).toLocaleString(); message.value = reset ? '已生成一次性重置链接' : '已生成邀请链接' })
}
async function toggle(account: UserAccount) { await perform(async () => { await api.setAccountEnabled(account.username, !account.enabled); await reload() }) }
onMounted(() => { void perform(reload) })
</script>
<template>
  <div class="account-backdrop" @click.self="emit('close')" @keydown.esc="emit('close')">
    <section class="account-settings" role="dialog" aria-modal="true" aria-labelledby="account-title">
      <header><h2 id="account-title">账号与隐私</h2><button class="text-button" @click="emit('close')">关闭</button></header>
      <p>{{ username }}{{ admin ? ' · 管理员' : '' }}</p>
      <p v-if="enterprise">已使用公司账号登录。请在公司认证中心管理账号安全，WeLink 和 WeTask 授权单独管理。</p>
      <form v-else-if="enterprise === false" @submit.prevent="change"><h3>修改密码</h3><input v-model="current" type="password" autocomplete="current-password" placeholder="当前密码" aria-label="当前密码" required maxlength="128"><input v-model="password" type="password" autocomplete="new-password" placeholder="新密码，至少 12 位" aria-label="新密码" required minlength="12" maxlength="128"><input v-model="confirmation" type="password" autocomplete="new-password" placeholder="再次输入新密码" aria-label="再次输入新密码" required minlength="12" maxlength="128"><button class="text-button" :disabled="busy">更新密码</button></form>
      <CompanyPortals/>
      <template v-if="admin"><h3>邀请体验用户</h3><form @submit.prevent="invite(invited.trim())"><input v-model="invited" placeholder="新账号名称" aria-label="邀请账号名称" pattern="[a-zA-Z0-9][a-zA-Z0-9_.-]{2,63}" required><button class="text-button" :disabled="busy">生成邀请链接</button></form><p v-if="link">链接仅可使用一次，有效期至 {{ expires }}。请私下发给对应用户。<input :value="link" readonly aria-label="一次性账号链接" @focus="($event.target as HTMLInputElement).select()"></p><details><summary>管理账号 · {{ accounts.length }}</summary><div v-for="account in accounts" :key="account.username" class="account-row"><span>{{ account.username }} · {{ account.enabled ? '可登录' : '已停用' }}</span><div><span v-if="account.enterprise">公司登录</span><button v-else-if="account.enabled" class="text-button" :disabled="busy" @click="invite(account.username, true)">重置密码</button><button v-if="account.username !== username" class="text-button" :disabled="busy" @click="toggle(account)">{{ account.enabled ? '停用' : '启用' }}</button></div></div></details></template>
      <details v-if="admin" @toggle="loadFeedback"><summary>用户反馈（最近 100 条）</summary><p v-if="!feedback.length">暂无反馈</p><article v-for="item in feedback" :key="item.id"><strong>{{ item.actor }} · {{ new Date(item.createdAt).toLocaleString() }}</strong><p>{{ item.note }}</p><small>执行编号：{{ item.runId }}</small><select v-model="item.status" aria-label="反馈处理状态"><option v-for="(label,value) in supportLabels" :key="value" :value="value">{{label}}</option></select><textarea v-model="item.resolution" rows="2" maxlength="2000" placeholder="填写处理结论，解决时至少5字" aria-label="反馈处理说明"/><button class="text-button" :disabled="busy" @click="updateFeedback(item)">保存处理结果</button><hr></article></details>
      <details v-if="admin" @toggle="loadMetrics"><summary>内测运行概况 · 最近7天</summary><template v-if="metrics"><p>执行记录 {{metrics.total}} 条 · 已结束 {{metrics.terminal}} 条 · 执行成功 {{metrics.completed}} 条<span v-if="metrics.terminal">（{{Math.round(metrics.completed/metrics.terminal*100)}}%）</span></p><p>耗时包含排队：中位数 {{metrics.medianSeconds == null ? '暂无' : metrics.medianSeconds+'秒'}} · 95%分位 {{metrics.p95Seconds == null ? '暂无' : metrics.p95Seconds+'秒'}}</p><p>已观测 {{metrics.usage.observedRuns}} 轮模型用量：输入 {{metrics.usage.inputTokens}}、缓存输入 {{metrics.usage.cachedInputTokens}}、输出 {{metrics.usage.outputTokens}} tokens。</p><small>{{metrics.usage.scope}}</small><p v-if="metrics.sampleLimited">记录较多，当前展示最近样本。</p><p>超过5分钟仍待处理：{{metrics.longRunning.length}} 条（最多展示10条）</p><p v-for="item in metrics.longRunning" :key="item.id">{{item.kind}} · {{item.status}} · {{item.id}}</p><details><summary>最近未完成执行</summary><p v-for="item in metrics.recentFailures" :key="item.id">{{item.id}}：{{item.error || item.status}}</p></details><button class="text-button" :disabled="busy" @click="perform(async () => { metrics = await api.experienceMetrics() })">刷新概况</button></template></details>
      <details><summary>资料如何使用</summary><p>项目资料与执行记录会保存在当前服务中。使用 AI 时，任务相关的文本、文件内容或网页信息可能发送给所配置的模型及工具服务。</p><p>浏览器任务可能使用已登录的网站账号。发送、提交前请核对目标对象和内容；停止任务不代表已经提交的操作会撤销。</p><p>不再需要的项目与资料可在工作台删除。删除工作台记录不代表第三方网站或模型服务同步删除；需要清理账号、登录凭据或备份时，请联系服务维护人员。</p></details>
      <p v-if="error" role="alert" class="account-error">{{ error }}</p><p v-if="message" role="status">{{ message }}</p>
    </section>
  </div>
</template>
<style scoped>
.account-backdrop{position:fixed;inset:0;background:#0f172a44;z-index:3000;display:flex;align-items:center;justify-content:center;padding:16px}.account-settings{background:white;border-radius:12px;padding:24px;width:min(520px,100%);max-height:85vh;overflow:auto;color:#475569;font-size:13px;box-shadow:0 20px 60px #0f172a22}header,.account-row{display:flex;align-items:center;justify-content:space-between;gap:12px}h2{font-size:18px;margin:0}h3{font-size:14px;margin:14px 0 0}form{display:grid;gap:10px}input,textarea,select{box-sizing:border-box;width:100%;border:1px solid #dbe3ee;border-radius:6px;padding:9px;font:inherit;color:inherit}p{line-height:1.7;overflow-wrap:anywhere}.account-row{padding:8px 0;flex-wrap:wrap}.account-row div{display:flex;gap:8px}details{margin-top:16px}summary{cursor:pointer}.account-error{color:#b91c1c}
</style>
