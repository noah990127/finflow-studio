<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, shallowRef } from 'vue'
import { post } from './api'
import { message } from './formSupport'
import { bindsMeeting, checkedOperation, enablesAutomation, prepareMeeting, protectInvitation,
  type MeetingChange, type MeetingOperation } from './meetingOperation'
import './forms.css'

const props = defineProps<{ tenant: string; question: string; filters: Record<string,string>; initial?: MeetingOperation }>()
const emit = defineEmits<{ unresolved: []; device: []; finished: [message: string, summary?: string[]] }>()
const endpoint = '/assistant/meetings/'
const tenant = props.tenant
const plan = shallowRef<MeetingOperation>()
const pending = ref<''|'prepare'|'confirm'|'cancel'>('')
const issue = ref('')
const actions = {
  BIND: ['绑定 WeLink 会议', '确认绑定'], BIND_ENABLE: ['绑定周期会议并开启会后自动处理', '确认绑定并开启'],
  ENABLE: ['开启会后自动处理', '确认开启'], PAUSE: ['暂停会后自动处理', '确认暂停'], UNBIND: ['解除会议绑定', '确认解除绑定'],
} as const
const selected = computed(() => plan.value?.choices.find(item => item.id === plan.value?.choiceId))
const ready = computed(() => plan.value?.state === 'READY' && !pending.value && !issue.value)
const expired = ref(false)
const cancelFailed = ref(false)
let timer: ReturnType<typeof setTimeout>
let closed = false
const question = protectInvitation(props.question)
let polls = 0
let retry: MeetingChange = {}

function display(result: MeetingOperation) {
  plan.value = checkedOperation(result)
  if (result.state === 'NONE') {
    closed = true
    return emit('unresolved')
  }
  if (result.state === 'WAITING') {
    if (++polls > 24) issue.value = '电脑还未返回会议列表，请核对桌面助手后重试。'
    else timer = setTimeout(() => prepare(), 1500)
  } else if (result.state === 'READY' && result.expiresAt) {
    timer = setTimeout(() => {
      expired.value = true
      issue.value = '本次确认已过期，请关闭后重新发起。'
    }, Math.max(0, Date.parse(result.expiresAt) - Date.now()))
  }
}

async function prepare(change: MeetingChange = {}) {
  if (pending.value || closed || expired.value) return
  clearTimeout(timer)
  pending.value = 'prepare'
  cancelFailed.value = false
  issue.value = ''
  retry = change
  try {
    const body = prepareMeeting(await question, props.filters, plan.value, change)
    if (closed) return
    const result = await post<MeetingOperation>(tenant, endpoint + 'prepare', body)
    if (!closed) {
      display(result)
      retry = {}
    }
  } catch (error) {
    if (!closed) issue.value = message(error)
  } finally {
    pending.value = ''
  }
}

function finish(text: string, summary?: string[]) {
  closed = true
  clearTimeout(timer)
  emit('finished', text, summary)
}
async function decide(action: 'confirm' | 'cancel') {
  if (pending.value || closed || (action === 'confirm' && !ready.value)) return
  const previewId = plan.value?.previewId
  if (!previewId) return finish('已取消本次操作。')
  clearTimeout(timer)
  pending.value = action
  try {
    const result = await post<{message:string}>(tenant, endpoint + action, { previewId, confirmed: true })
    if (!closed) finish(result.message, action === 'confirm' ? plan.value?.summary : undefined)
  } catch (error) {
    cancelFailed.value = action === 'cancel'
    if (!closed) issue.value = message(error)
  } finally {
    pending.value = ''
  }
}

onMounted(() => {
  if (props.initial) display(props.initial)
  else void prepare()
})
onBeforeUnmount(() => {
  closed = true
  clearTimeout(timer)
})
</script>

<template>
  <section class="ux-surface tf-form tf-stack operation" aria-label="WeLink 会议操作" :aria-busy="!!pending">
    <h3 class="ux-section-title">{{ plan?.kind ? actions[plan.kind][0] : 'WeLink 会议' }}</h3>
    <p v-if="!issue" role="status">{{ pending === 'prepare' ? '正在核对项目和会议…' : pending ? '正在提交…' : plan?.message }}</p>
    <template v-if="plan && !expired">
      <div class="fields">
        <label v-if="plan.projects.length" class="tf-field">项目
          <select :value="plan.chosenProjectId" :disabled="!!pending"
            @change="prepare({chosenProjectId: ($event.target as HTMLSelectElement).value})">
            <option disabled value="">请选择项目</option>
            <option v-for="item in plan.projects" :key="item.id" :value="item.id">{{ item.name }}</option>
          </select>
        </label>
        <label v-if="plan.devices.length" class="tf-field">执行电脑
          <select :value="plan.deviceId" :disabled="!!pending"
            @change="prepare({deviceId: ($event.target as HTMLSelectElement).value})">
            <option disabled value="">请选择电脑</option>
            <option v-for="item in plan.devices" :key="item.id" :value="item.id">{{ item.name }}</option>
          </select>
        </label>
        <label v-if="bindsMeeting(plan) && plan.devices.length" class="tf-field">会议日期
          <input type="date" :value="plan.date" :disabled="!!pending"
            @change="prepare({date: ($event.target as HTMLInputElement).value})">
        </label>
        <label v-if="plan.choices.length" class="tf-field">会议
          <select :value="plan.choiceId" :disabled="!!pending"
            @change="prepare({choiceId: ($event.target as HTMLSelectElement).value})">
            <option disabled value="">请选择会议</option>
            <option v-for="item in plan.choices" :key="item.id" :value="item.id">{{ item.name }}</option>
          </select>
        </label>
        <label v-if="plan.kind === 'BIND' && selected?.series" class="tf-field">绑定范围
          <select :value="plan.scope" :disabled="!!pending"
            @change="prepare({scope: ($event.target as HTMLSelectElement).value as MeetingOperation['scope']})">
            <option disabled value="">请选择范围</option>
            <option value="OCCURRENCE">仅本次会议</option>
            <option value="SERIES">整个周期</option>
          </select>
        </label>
      </div>
      <div v-if="enablesAutomation(plan) && selected && plan.chosenProjectId" class="tf-row">
        <label class="tf-check"><input type="checkbox" :checked="plan.allowModel" :disabled="!!pending"
          @change="prepare({allowModel: ($event.target as HTMLInputElement).checked})">允许组织模型整理纪要</label>
        <label class="tf-check"><input type="checkbox" :checked="plan.autoAssign" :disabled="!!pending || (!plan.assignmentAvailable && !plan.autoAssign)"
          @change="prepare({autoAssign: ($event.target as HTMLInputElement).checked})">自动派发已核验的明确交办</label>
        <p v-if="!plan.assignmentAvailable" class="tf-meta">启用自动派单需要管理员先配置可信签名。</p>
      </div>
      <div v-if="plan.state === 'READY' && !issue && pending !== 'prepare'" class="tf-hint" aria-live="polite">
        <p v-for="(line,index) in plan.summary" :key="index">{{ line }}</p>
      </div>
    </template>
    <p v-if="issue" class="tf-error" role="alert">{{ issue }}</p>
    <div v-if="!expired" class="tf-row">
      <button v-if="plan?.kind && plan.state === 'READY' && !issue" type="button" class="tf-btn primary"
        :disabled="!ready" @click="decide('confirm')">{{ actions[plan.kind][1] }}</button>
      <button v-if="issue || plan?.state === 'BLOCKED'" type="button" class="tf-btn" :disabled="!!pending"
        @click="polls = 0; prepare(retry)">重新核对</button>
      <button v-if="plan?.state === 'BLOCKED' && plan.projects.length && !plan.devices.length" type="button" class="tf-btn" :disabled="!!pending"
        @click="emit('device')">打开桌面助手</button>
      <button v-if="plan?.state === 'CHOOSE' && !bindsMeeting(plan) && plan.deviceId && !plan.choices.length"
        type="button" class="tf-btn" :disabled="!!pending" @click="prepare()">查看已有绑定</button>
      <button v-if="plan && bindsMeeting(plan) && plan.deviceId && plan.date && plan.state !== 'WAITING'" type="button" class="tf-link"
        :disabled="!!pending" @click="polls = 0; prepare({load: true})">{{ plan.choices.length ? '刷新会议列表' : '查询本机会议' }}</button>
      <button v-if="!cancelFailed" type="button" class="tf-link" :disabled="!!pending" @click="decide('cancel')">取消</button>
      <button v-else type="button" class="tf-link" @click="finish('已关闭本次核对，请在项目连接中查看当前设置。')">关闭</button>
    </div>
    <div v-else><button type="button" class="tf-link" @click="finish('本次确认已过期。')">关闭</button></div>
  </section>
</template>

<style scoped>
.operation { gap: 8px; padding-top: 8px; }
.fields { display: grid; grid-template-columns: repeat(auto-fit,minmax(min(100%, 180px),1fr)); gap: 8px; }
.tf-check { min-height: 36px; }
.tf-hint p + p { margin-top: 4px; }
.operation :is(input,select,button):focus-visible { outline: 2px solid var(--el-color-primary); outline-offset: 2px; }
</style>
