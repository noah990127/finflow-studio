<script setup lang="ts">
import { Eye, EyeOff, LockKeyhole, LogIn, UserRound } from 'lucide-vue-next'
import { ref } from 'vue'
import { api, type AuthUser } from '../api/client'

const emit = defineEmits<{ login: [user: AuthUser] }>()
const invitationToken = new URLSearchParams(location.hash.split('?')[1] || '').get('token') || ''
const confirmation = ref('')
const username = ref('')
const password = ref('')
const showPassword = ref(false)
const error = ref('')
const submitting = ref(false)

async function submit() {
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
          <p>{{ invitationToken ? '设置密码后进入工作台，链接仅可使用一次。' : '输入账号信息继续你的工作。' }}</p>
        </header>

        <label v-if="!invitationToken">
          <span>账号</span>
          <div class="login-input" :class="{ invalid: error }">
            <UserRound :size="18" aria-hidden="true" />
            <input v-model="username" autocomplete="username" autofocus placeholder="请输入账号" @input="error = ''">
          </div>
        </label>

        <label>
          <span>密码</span>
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
        <button class="login-submit" type="submit" :disabled="submitting">
          <LogIn :size="18" />
          {{ submitting ? '正在处理' : invitationToken ? '设置密码并进入' : '登录' }}
        </button>
        <small class="login-session-note">登录有效期届满后需要重新登录；共用设备使用后请主动退出。</small>
      </form>
    </section>
  </main>
</template>
