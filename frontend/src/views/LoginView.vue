<script setup lang="ts">
import { Eye, EyeOff, LockKeyhole, LogIn, UserRound } from 'lucide-vue-next'
import { computed, onMounted, ref } from 'vue'
import { api, request, type AuthUser } from '../api/client'

const emit = defineEmits<{ login: [user: AuthUser] }>()
const invitationToken = new URLSearchParams(location.hash.split('?')[1] || '').get('token') || ''
const confirmation = ref('')
const username = ref('')
const password = ref('')
const showPassword = ref(false)
const error = ref(location.hash === '#/sso-error' ? '公司登录未完成。请重试，仍无法登录时请管理员核对账号映射和授权。' : '')
const mode = ref<'loading' | 'company' | 'local' | 'unavailable'>(invitationToken ? 'local' : 'loading')
const local = ref(false)
const showLocal = computed(() => mode.value === 'local' || local.value)
const submitting = ref(false)

async function discover() {
  mode.value = 'loading'
  try {
    const status = await request<{ enabled: boolean }>('/api/auth/sso/status', { cache: 'no-store' }, 6000)
    mode.value = status.enabled ? 'company' : 'local'
  } catch (e) {
    mode.value = (e as { status?: number }).status === 404 ? 'local' : 'unavailable'
  }
}
onMounted(() => { if (!invitationToken) void discover() })

async function company() {
  if (submitting.value) return
  error.value = ''
  submitting.value = true
  try {
    const result = await request<{ url: string }>('/api/auth/sso/start', {
      method: 'POST', headers: { 'X-Studio-Login': '1' },
    })
    const url = new URL(result.url)
    if (url.protocol !== 'https:' || url.username || url.password) throw new Error()
    // Use this tab for the company page. Authentication data never passes through this form.
    location.assign(url.href)
  } catch {
    error.value = '暂时无法打开公司登录，请稍后重试。'
    submitting.value = false
  }
}

async function submit() {
  if (!showLocal.value) return
  if (submitting.value) return
  error.value = ''
  if ((!invitationToken && !username.value.trim()) || !password.value) {
    error.value = '请输入账号和密码'
    return
  }
  if (invitationToken && (password.value.length < 12 || password.value !== confirmation.value)) { error.value = '请设置至少 12 位密码，并确保两次输入一致'; return }
  submitting.value = true
  try {
    const user = invitationToken ? await api.acceptInvite(invitationToken, password.value) : await api.login(username.value.trim(), password.value)
    emit('login', user)
  } catch (reason) {
    error.value = reason instanceof Error ? reason.message : '登录没有完成，请稍后重试'
    password.value = ''
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <main class="login-page">
    <section class="login-brand-panel" aria-label="Nexus studio">
      <div class="login-brand-mark">N</div>
      <div class="login-brand-copy">
        <span>Nexus studio</span>
        <h1>把资料、数据和分析<br>组织成可交付的成果</h1>
        <p>在一个安静、连续的工作空间里，完成研究、分析、工作流编排和结果生成。</p>
      </div>
      <div class="login-brand-footer">
        <span>个人与团队工作台</span>
        <small>AI 处理可能向所配置的模型服务发送任务相关资料</small>
      </div>
    </section>

    <section class="login-form-panel">
      <form class="login-form" novalidate @submit.prevent="submit">
        <header>
          <span>{{ invitationToken ? '欢迎使用 Nexus' : '欢迎回来' }}</span>
          <h2>{{ invitationToken ? '设置账号密码' : '登录工作台' }}</h2>
          <p v-if="mode === 'company'">请在公司认证页面完成验证。无需在工作台输入公司密码。</p>
          <p v-else-if="mode === 'local'">{{ invitationToken ? '设置密码后进入工作台，链接仅可使用一次。' : '输入账号信息继续你的工作。' }}</p>
          <p v-else-if="mode === 'loading'" role="status">正在检查登录方式…</p>
          <p v-else role="alert">无法读取登录方式。<button class="login-option" type="button" @click="discover">重试</button></p>
        </header>

        <button v-if="mode === 'company'" type="button" class="login-submit" :disabled="submitting" @click="company">
          <LogIn :size="18" />公司账号登录
        </button>
        <button v-if="mode === 'company' || mode === 'unavailable'" type="button" class="login-option"
          :disabled="submitting" :aria-expanded="local" @click="local = !local; password = ''; error = ''">
          {{ local ? '收起本地登录' : '使用工作台本地账号' }}
        </button>

        <label v-if="showLocal && !invitationToken">
          <span>账号</span>
          <div class="login-input" :class="{ invalid: error }">
            <UserRound :size="18" aria-hidden="true" />
            <input v-model="username" autocomplete="username" autofocus placeholder="请输入账号" @input="error = ''">
          </div>
        </label>

        <label v-if="showLocal">
          <span>{{ mode === 'company' ? '工作台本地密码' : '密码' }}</span>
          <div class="login-input" :class="{ invalid: error }">
            <LockKeyhole :size="18" aria-hidden="true" />
            <input v-model="password" :type="showPassword ? 'text' : 'password'" :autocomplete="invitationToken ? 'new-password' : 'current-password'" maxlength="128" placeholder="请输入密码" @input="error = ''">
            <button type="button" :title="showPassword ? '隐藏密码' : '显示密码'" @click="showPassword = !showPassword">
              <EyeOff v-if="showPassword" :size="17" />
              <Eye v-else :size="17" />
            </button>
          </div>
        </label>

        <label v-if="invitationToken"><span>再次输入密码</span><div class="login-input"><LockKeyhole :size="18"/><input v-model="confirmation" type="password" autocomplete="new-password" maxlength="128" placeholder="再次输入密码"></div></label>
        <p v-if="error" class="login-error" role="alert">{{ error }}</p>
        <button v-if="showLocal" class="login-submit" type="submit" :disabled="submitting">
          <LogIn :size="18" />
          {{ submitting ? '正在处理' : invitationToken ? '设置密码并进入' : '登录' }}
        </button>
        <small class="login-session-note">{{ mode === 'company' ? '共用设备使用后，请分别退出工作台和公司账号。' : '共用设备使用后请主动退出。' }}</small>
      </form>
    </section>
  </main>
</template>

<style scoped>
.login-option { min-height: 36px; border: 0; color: #2054a8; background: none; cursor: pointer; margin-top: 8px; }
.login-form :is(.login-option, .login-submit):focus-visible { outline: 2px solid #215fc8; outline-offset: 2px; }
</style>
