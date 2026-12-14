<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { Copy, RefreshCw } from 'lucide-vue-next'
import { get, write } from './api'
import { dateTime } from './labels'
import { message } from './formSupport'
import type { Project } from './types'

const props = defineProps<{ tenant: string; project: Project }>()
const emit = defineEmits<{ close: [] }>()
type Group = { id: string; label: string }
type Ticket = { code: string; expiresAt: string }
const path = '/projects/' + encodeURIComponent(props.project.id) + '/chat-groups'
const groups = ref<Group[]>([])
const ticket = ref<Ticket>()
const remove = ref('')
const label = ref('')
const busy = ref(false)
const failure = ref('')
const notice = ref('')
const now = ref(Date.now())
const seconds = computed(() => ticket.value ? Math.ceil((Date.parse(ticket.value.expiresAt) - now.value) / 1000) : 0)
const codeField = ref<HTMLInputElement>()
let timer: ReturnType<typeof setInterval> | undefined
let mounted = true

async function run(action: () => Promise<void>) {
  if (busy.value) return
  failure.value = notice.value = ''
  busy.value = true
  try { await action() } catch (error) {
    failure.value = message(error)
  } finally { busy.value = false }
}
async function refresh() {
  const result = await get<{ items: Group[] }>(props.tenant, path)
  groups.value = result.items
  if (ticket.value && groups.value.some(g => g.label === label.value.trim())) {
    ticket.value = undefined
    notice.value = '已关联到项目「' + props.project.name + '」'
    label.value = ''
  }
}
function issue() {
  if (!label.value.trim() || ticket.value) return
  void run(async () => {
    await refresh()
    if (groups.value.some(g => g.label === label.value.trim())) throw new Error('该名称已在使用，请换一个名称')
    const result = await write<Ticket>(props.tenant, path, { label: label.value.trim(), confirmed: true })
    if (mounted) ticket.value = result
  })
}
async function copy() {
  const code = ticket.value?.code
  if (!code || seconds.value <= 0) return
  try {
    await navigator.clipboard.writeText(code)
    notice.value = '已复制。仅交给企业机器人，勿在群内公开。'
  } catch {
    codeField.value?.select()
    notice.value = '请手动复制配对码。'
  }
}
function unlink(id: string) {
  void run(async () => {
    const result = await write<{ items: Group[] }>(props.tenant, path + '/' + encodeURIComponent(id) + '/unlink', { confirmed: true })
    groups.value = result.items
    remove.value = ''
    notice.value = '已解除关联。已提交的工作记录不变。'
  })
}
onMounted(() => {
  void run(refresh)
  timer = setInterval(() => {
    now.value = Date.now()
    if (ticket.value && seconds.value <= 0) {
      ticket.value = undefined
      notice.value = '配对码已过期，请重新生成。'
    } else if (ticket.value && !busy.value && !failure.value && Math.floor(now.value / 1000) % 5 === 0) {
      void run(refresh)
    }
  }, 1000)
})
onBeforeUnmount(() => { mounted = false; clearInterval(timer); ticket.value = undefined })
</script>

<template>
  <el-dialog :model-value="true" append-to-body title="关联 WeLink 群" width="min(510px, 94vw)" align-center
    :close-on-click-modal="false" :before-close="() => emit('close')">
    <div class="ux-surface tf-form tf-stack group-dialog">
      <strong>{{ project.name }}</strong>
      <p class="tf-meta">关联后，群成员可将选中的工作消息交给企业机器人，填入本项目的任务或进展草稿。群消息不会自动采集。发布前由本人核对。</p>
      <div v-for="g in groups" :key="g.id" class="bound">
        <span>{{ g.label }}</span>
        <button v-if="remove !== g.id" class="team-link" :disabled="busy" @click="remove = g.id">解除关联</button>
        <template v-else>
          <button class="team-link" @click="remove = ''">取消</button>
          <button class="tf-btn" :disabled="busy" @click="unlink(g.id)">确认解除</button>
        </template>
      </div>
      <label class="tf-field"><span>群备注</span>
        <input v-model="label" maxlength="80" autocomplete="off" :disabled="!!ticket || busy" placeholder="取一个方便识别的名称" />
      </label>
      <template v-if="ticket">
        <p class="tf-hint">用你本人的 WeLink 账号，在企业机器人的私密配对入口选择目标群并提供配对码。需具备该群管理权限。请勿发到群里。</p>
        <div class="bound">
          <input ref="codeField" :value="ticket.code" readonly autocomplete="off" aria-label="群配对码" @focus="codeField?.select()" />
          <button class="tf-btn" @click="copy"><Copy :size="14" />复制</button>
        </div>
        <p class="tf-meta">等待配对 · {{ dateTime(ticket.expiresAt) }} 失效。关闭窗口后配对码在有效期内仍可使用。</p>
      </template>
      <p v-else class="tf-meta">配对码 10 分钟内有效。重新生成会使你在此项目的旧码失效。</p>
      <p v-if="failure" role="alert" class="tf-error">{{ failure }}</p>
      <p v-if="notice" role="status" class="tf-hint">{{ notice }}</p>
      <div class="tf-buttons">
        <button class="tf-btn" :disabled="busy" @click="run(refresh)"><RefreshCw :size="14" />刷新关联</button>
        <button v-if="!ticket" class="tf-btn primary" :disabled="busy || !label.trim()" @click="issue">生成配对码</button>
        <button v-else class="tf-btn" @click="emit('close')">关闭</button>
      </div>
    </div>
  </el-dialog>
</template>

<style scoped>
.group-dialog { max-height: 67dvh; overflow: auto; padding: 4px; }
.bound { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.bound span, .bound input { flex: 1 1 160px; min-width: 0; overflow-wrap: anywhere; }
.bound input { padding: 10px; font-family: monospace; font-size: var(--font-body); border: 1px solid #d1dce5; border-radius: 7px; }
</style>
