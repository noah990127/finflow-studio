<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref, computed } from 'vue'
import { Copy } from 'lucide-vue-next'
import { api } from '../api/client'
import { invitationNames } from './directory'
import { dateTime } from './labels'

const emit = defineEmits<{ close: [], accounts: [] }>()
type Result = { username: string, status: string, expiresAt?: string, copied?: boolean }
const stage = ref<'input' | 'checking' | 'review' | 'working' | 'done'>('input')
const text = ref('')
const rows = ref<Result[]>([])
const errors = ref<string[]>([])
const confirmed = ref(false)
const copied = ref('')
const issued = computed(() => rows.value.filter(row => row.expiresAt).length)
const stop = ref(false)
const canCopy = !!navigator.clipboard?.writeText

// Never put secrets in Vue state, the DOM, logs or storage. Avoid auth retries on an uncertain response.
const tokens = new Map<string, string>()
let active = true
function discard() {
  active = false
  tokens.clear()
}
function close() {
  discard()
  emit('close')
}
onMounted(() => window.addEventListener('pagehide', close))
onBeforeUnmount(() => {
  window.removeEventListener('pagehide', close)
  discard()
})

async function check() {
  if (stage.value !== 'input' || !canCopy) return
  errors.value = invitationNames(text.value).errors
  if (errors.value.length) return
  stage.value = 'checking'
  try {
    const list = invitationNames(text.value, await api.accounts())
    if (list.errors.length) {
      errors.value = list.errors
      stage.value = 'input'
      return
    }
    rows.value = list.names.map(username => ({ username, status: '待确认' }))
    confirmed.value = false
    stage.value = 'review'
  } catch {
    errors.value = ['无法核对现有账号，请稍后再试。尚未生成邀请。']
    stage.value = 'input'
  }
}

async function issue() {
  if (!active || stage.value !== 'review' || !confirmed.value) return
  stage.value = 'working'
  text.value = ''
  for (const row of rows.value) {
    if (!active) return
    if (stop.value) {
      row.status = '未执行'
      continue
    }
    row.status = '生成中'
    try {
      const { token, expiresAt } = await api.inviteAccount(row.username, false)
      if (!active) return
      if (!token || !expiresAt) throw new Error()
      tokens.set(row.username, token)
      row.expiresAt = expiresAt
      row.status = '已生成'
    } catch (e) {
      const status = (e as { status?: number }).status
      if (status === 400 || status === 409) {
        row.status = '未生成，请核对账号状态'
      } else {
        row.status = '结果未确认，请核查后处理'
        stop.value = true
      }
    }
  }
  stage.value = 'done'
}

async function copy(row: Result) {
  const token = tokens.get(row.username)
  if (!token || !active || copied.value) return
  copied.value = row.username
  errors.value = []
  try {
    await navigator.clipboard.writeText(location.origin + location.pathname + '#/join?token=' + encodeURIComponent(token))
    row.copied = true
  } catch {
    errors.value = ['复制未完成，请允许本页面写入剪贴板后再试。']
  } finally {
    copied.value = ''
  }
}
</script>

<template>
  <el-dialog :model-value="true" title="邀请新账号" width="min(560px, 94vw)" align-center
    :close-on-click-modal="false" :show-close="stage === 'input'" :close-on-press-escape="stage === 'input'"
    @close="close">
    <div class="invite">
      <template v-if="stage === 'input' || stage === 'checking'">
        <p>每行一个平台账号，一次最多 50 个。完成注册后，在「批量添加」中加入组织。</p>
        <label>新账号名单
          <textarea v-model="text" class="team-input" rows="6" :disabled="stage === 'checking'" maxlength="10000"
            autocomplete="off" spellcheck="false" placeholder="粘贴一列账号，不含表头" @input="errors = []" />
        </label>
        <small>每个账号 3～64 位，以字母或数字开头，可含点、短横线和下划线。</small>
        <p v-if="!canCopy" class="team-alert">当前浏览器无法安全复制链接。请通过 HTTPS 访问并允许剪贴板写入。</p>
      </template>
      <template v-else>
        <b v-if="stage === 'review'">请核对这 {{ rows.length }} 个平台账号</b>
        <b v-else role="status">{{ stage === 'done' ? '处理结束' : '正在生成' }} · 已生成 {{ issued }} / {{ rows.length }}</b>
        <div class="results">
          <div v-for="row in rows" :key="row.username" class="result">
            <div>
              <b>{{ row.username }}</b>
              <small v-if="row.expiresAt">有效期至 {{ dateTime(row.expiresAt) }}</small>
            </div>
            <button v-if="row.expiresAt" class="team-link" :disabled="!!copied" :aria-label="'复制 ' + row.username + ' 的邀请链接'" @click="copy(row)">
              <Copy :size="14"/>{{ row.copied ? '已复制' : '复制链接' }}
            </button>
            <small v-else>{{ row.status }}</small>
          </div>
        </div>
        <p>每条一次性链接都是秘密凭证，只能私下发给对应本人。系统不会自动发送，关闭窗口后无法再次查看。</p>
        <label v-if="stage === 'review'" class="confirm">
          <input v-model="confirmed" type="checkbox" />
          已核对名单，知悉这些账号之前尚未使用的邀请链接会立即失效
        </label>
        <small v-if="stop">已停止后续邀请，失败和未执行的账号不会自动重试。</small>
      </template>
      <div v-if="errors.length" role="alert" class="errors"><div v-for="(error,i) in errors" :key="i">{{ error }}</div></div>
    </div>
    <template #footer>
      <div class="buttons">
        <template v-if="stage === 'input' || stage === 'checking'">
          <button class="team-link" @click="close(); emit('accounts')">管理已有账号</button>
          <button class="team-btn primary" :disabled="!text.trim() || !canCopy || stage === 'checking'" @click="check">
            {{ stage === 'checking' ? '正在核对' : '核对名单' }}
          </button>
        </template>
        <template v-else-if="stage === 'review'">
          <button class="team-btn" @click="stage = 'input'">返回修改</button>
          <button class="team-btn primary" :disabled="!confirmed" @click="issue">确认生成 {{ rows.length }} 条链接</button>
        </template>
        <button v-else-if="stage === 'working'" class="team-btn" :disabled="stop" @click="stop = true">停止后续邀请</button>
        <button v-else class="team-btn primary" :disabled="!!copied" @click="close">清空并关闭</button>
      </div>
    </template>
  </el-dialog>
</template>

<style scoped>
.invite { display: grid; gap: 12px; max-height: 68dvh; overflow: auto; padding: 4px; overflow-wrap: anywhere; }
label, small { display: block; }
p { margin: 0; line-height: 1.65; }
textarea { margin-top: 6px; }
small { font-size: 12px; color: #63748a; }
.confirm { display: flex; align-items: flex-start; gap: 8px; line-height: 1.6; }
.results { max-height: 34dvh; overflow: auto; border-block: 1px solid var(--line); }
.result, .buttons { display: flex; align-items: center; gap: 12px; justify-content: space-between; }
.result { padding: 10px 4px; }
.result + .result { border-top: 1px solid #edf1f6; }
.result button { flex: none; }
.buttons { flex-wrap: wrap; }
.buttons > :only-child { margin-left: auto; }
.errors { max-height: 21dvh; overflow: auto; color: #ae352b; }
</style>
