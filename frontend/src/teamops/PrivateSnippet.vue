<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { MessageSquareText, ShieldCheck } from 'lucide-vue-next'
import { get, post } from './api'
import { cleanSnippet, openSnippet, receiveKey, type ProtectedSnippet } from './chatPrivacy'

const props = defineProps<{ tenant: string; chat?: boolean; current: string; max: number; disabled: boolean; composing?: boolean; projectId?: string; targets?: { id: string; name: string }[] }>()
const emit = defineEmits<{ insert: [text: string, projectId: string] }>()
const shown = ref(false)
const original = ref('')
const selected = ref('')
const waiting = ref(false)
const issue = ref('')
const bound = ref('')
const target = computed(() => props.targets?.find(p => p.id === bound.value))
const mismatch = computed(() => !!bound.value && (props.projectId !== bound.value
  && (!props.composing || !!props.projectId || !!props.current.trim() || !target.value)))
const browserCrypto = !!globalThis.crypto?.subtle && globalThis.isSecureContext
const full = computed(() => [props.current.trimEnd(), selected.value.trim()].filter(Boolean).join('\n'))
const valid = computed(() => !waiting.value && !mismatch.value && !!selected.value.trim() && full.value.length <= props.max
  && cleanSnippet(selected.value) === selected.value.trim())
let generation = 0
let active: { tenant: string; id: string } | undefined
let timer: ReturnType<typeof setTimeout> | undefined

function dismissSlot(slot: { tenant: string; id: string }) {
  void post(slot.tenant, '/chat-transfer/' + encodeURIComponent(slot.id) + '/close', {}).catch(() => {})
}
function stop() {
  generation++
  clearTimeout(timer)
  if (active) dismissSlot(active)
  active = undefined
  waiting.value = false
}
function clear() {
  stop()
  original.value = selected.value = issue.value = bound.value = ''
  shown.value = false
}
function insert() {
  if (!valid.value || props.disabled) return
  emit('insert', full.value, bound.value)
  clear()
}
async function receive() {
  if (waiting.value || original.value || selected.value) return
  const round = ++generation, tenant = props.tenant
  waiting.value = true
  issue.value = bound.value = ''
  function failed() {
    if (round !== generation) return
    stop()
    issue.value = '未能接收。请检查企业账号映射，或直接粘贴选中的文字。'
  }
  try {
    const keys = await receiveKey()
    if (round !== generation) return
    const slot = await post<{ id: string; expiresAt: string }>(tenant, '/chat-transfer', { publicKey: keys.publicKey })
    if (round !== generation) return dismissSlot({ tenant, id: slot.id })
    active = { tenant, id: slot.id }
    const deadline = Date.now() + 300000
    async function poll() {
      if (round !== generation) return
      try {
        const value = await get<ProtectedSnippet & { state: string; projectId?: string }>(tenant, '/chat-transfer/' + encodeURIComponent(slot.id))
        if (round !== generation) return
        if (value.state === 'WAITING' && Date.now() < deadline) {
          timer = setTimeout(poll, 2200)
        } else if (value.state === 'READY') {
          bound.value = value.projectId || ''
          if (mismatch.value) {
            stop()
            issue.value = '这条消息来自其他项目。请在对应项目的任务中重新接收，或先打开空白任务草稿。'
            return
          }
          const text = await openSnippet(slot.id, keys.privateKey, value)
          if (round !== generation) return
          stop()
          original.value = text
        } else {
          stop()
          issue.value = '本次接收已结束，请重新开启。'
        }
      } catch { failed() }
    }
    void poll()
  } catch { failed() }
}
watch(() => props.tenant, clear)
onBeforeUnmount(clear)
</script>

<template>
  <div class="tf-row">
    <button type="button" class="tf-link" :disabled="disabled" @click="shown = true">
      <MessageSquareText :size="15" />从 WeLink 摘取
    </button>
    <el-dialog :model-value="shown" append-to-body destroy-on-close title="从 WeLink 摘取" width="min(540px, 94vw)"
      :close-on-click-modal="false" @close="clear">
      <div class="ux-surface tf-form tf-stack clip-fields">
        <p class="tf-meta"><ShieldCheck :size="15" /> 只选择获准使用的工作内容。此处文字仅在本页处理，关闭即清除。</p>
        <p v-if="bound && !mismatch" class="tf-hint">群消息已关联「{{ target?.name || '本任务所在项目' }}」，请核对后填入。</p>
        <label class="tf-field">
          <span>选中的聊天内容</span>
          <textarea v-model="original" rows="4" :disabled="waiting" maxlength="8192" spellcheck="false"
            autocomplete="off" placeholder="在 WeLink 复制一段消息，粘贴到这里。无需授权读取剪贴板或聊天记录。" />
        </label>
        <template v-if="chat && !original && !selected">
          <p v-if="!browserCrypto" class="tf-meta">加密接收需要 HTTPS，仍可手动粘贴。</p>
          <div v-else-if="waiting" class="tf-hint" role="status">
            请在 5 分钟内将选中消息单独发送给获准的企业机器人。仅本窗口能解密本次消息。
            <button type="button" class="tf-link" @click="stop">停止接收</button>
          </div>
          <div v-else>
            <button type="button" class="tf-btn" @click="receive">接收一次机器人转交</button>
            <p class="tf-meta">企业机器人会先看到你主动转交的内容，再加密传给此窗口。</p>
          </div>
        </template>
        <p v-if="issue" role="alert" class="tf-error">{{ issue }}</p>
        <button v-if="original.trim()" type="button" class="tf-btn extract" @click="selected = cleanSnippet(original); original = ''; issue = ''">
          在本机遮盖敏感信息并预览
        </button>
        <label v-if="!waiting" class="tf-field">
          <span>准备填入的文字</span>
          <textarea v-model="selected" rows="4" spellcheck="false" autocomplete="off"
            placeholder="也可以直接用自己的话概括结论。请删去无关姓名、隐私和保密信息。" />
        </label>
        <p v-if="selected && cleanSnippet(selected) !== selected.trim()" class="tf-alert">
          文字中还有疑似敏感信息或特殊字符。
          <button type="button" class="tf-link" @click="selected = cleanSnippet(selected)">重新处理</button>
        </p>
        <p v-if="full.length > max" class="tf-error">加上已有内容已超过 {{ max }} 字，请精简。</p>
        <p class="tf-meta">仅辅助遮盖常见号码、邮箱、链接和凭据，可能遗漏。填写后请复核，{{ composing
          ? '整理任务时会提交到工作台，默认关闭模型。' : '确认更新后，任务可见范围内的成员能看到说明。' }}</p>
      </div>
      <template #footer>
        <div class="ux-surface tf-form tf-buttons">
          <button class="tf-btn" type="button" @click="clear">清除并关闭</button>
          <button class="tf-btn primary" type="button" :disabled="disabled || !valid" @click="insert">填入草稿</button>
        </div>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.clip-fields { max-height: 60dvh; overflow-y: auto; overscroll-behavior: contain; padding: 2px; gap: 10px; }
.extract { justify-self: start; }
.tf-meta svg { vertical-align: text-bottom; color: #217367; }
</style>
