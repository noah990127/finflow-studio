<script setup lang="ts">
import { computed, onBeforeUnmount, ref } from 'vue'
import { get, post } from './api'
import { actionLabels, message } from './formSupport'
import type { ExternalCard } from './teamAgent'
import './forms.css'

const props = defineProps<{ tenant:string; card:ExternalCard; active:boolean; locked:boolean; question:string }>()
const emit = defineEmits<{ busy:[boolean]; changed:[string] }>()
const { card, tenant } = props
const path = '/assistant/connections/' + encodeURIComponent(card.id)
const action = card.action
const mail = action === 'SEND_MAIL'
const chat = action === 'SEND_WELINK'
const label = mail ? '发送邮件' : chat ? '发送 WeLink 消息' : action === 'CREATE' ? '新建 WeTask 工单' : 'WeTask · ' + actionLabels[action]
const emails = props.question.match(/[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}/g) ?? []
const target = ref(mail && emails.length === 1 ? emails[0] : chat && card.targets.length === 1 ? card.targets[0] : '')
const subject = ref(card.subject)
const text = ref(card.text)
const progress = ref<number | ''>(card.progress ?? '')
const saving = ref(false)
const error = ref('')
const state = ref('')
const disabled = computed(()=>props.locked || saving.value)
const states:Record<string,string> = {
  SKIP:'已跳过，没有提交。', QUEUED:'已提交，等待连接器处理。', LEASED:'正在处理，等待回执。', RUNNING:'正在处理，等待回执。',
  SENT:'已收到成功回执。', SUCCEEDED:'已收到成功回执。', CONFLICT:'记录已变更，请重新查询。',
  REVOKED:'授权已变化，请重新核对连接。', EXPIRED:'请求已过期，请核对来源。', FAILED:'执行失败，请核对来源。',
  UNCERTAIN:'结果待核实，请先检查原系统，避免重复操作。', UNKNOWN:'未能核对结果，请先检查原系统。'
}
let closed = false, timer:number|undefined, polls = 0
onBeforeUnmount(()=>{ closed = true; window.clearTimeout(timer) })
function update(value:string) {
  if (closed) return
  window.clearTimeout(timer)
  state.value = Object.hasOwn(states,value) ? value : 'UNKNOWN'
  if (['SENT','SUCCEEDED'].includes(value)) emit('changed',card.id)
  if (['QUEUED','LEASED','RUNNING'].includes(value) && polls++<35)
    timer = window.setTimeout(check,Math.min(7000,1000+polls*350))
}
async function check() {
  try { update((await get<{state:string}>(tenant,path)).state) }
  catch { update('UNKNOWN') }
}
async function confirm() {
  if (!props.active || state.value || disabled.value) return
  if ((mail || chat) && !target.value.trim()) { error.value='请核对发送目标'; return }
  if ((mail || action==='CREATE') && !subject.value.trim()) { error.value='请填写标题'; return }
  if ((mail || chat || ['BLOCK','SUBMIT'].includes(action)) && !text.value.trim()) { error.value='请补充正文或说明'; return }
  if (action==='PROGRESS' && (!Number.isInteger(progress.value) || Number(progress.value)<0 || Number(progress.value)>100)) {
    error.value='请填入 0 到 100 的整数进度'; return
  }
  saving.value = true
  emit('busy',true)
  error.value = ''
  try {
    const result = await post<{state:string}>(tenant,path+'/confirm',{confirmed:true,target:target.value.trim(),
      subject:subject.value.trim(), text:text.value.trim(), progress:action==='PROGRESS'?progress.value:null})
    update(result.state)
  } catch (e) {
    const code = (e as {status?:number})?.status
    if (code && code<500) error.value = message(e)
    else {
      try {
        const result = await get<{state:string}>(tenant,path)
        if (result.state==='REVIEW') error.value='尚未收到提交回执，请重新核对后再试。'
        else update(result.state)
      } catch { update('UNKNOWN') }
    }
  } finally {
    saving.value=false
    if (!closed) emit('busy',false)
  }
}
</script>
<template>
  <section v-if="active || state" class="external tf-form tf-stack ux-surface" :aria-label="label">
    <strong>{{ label }}</strong>
    <span v-if="!mail && !chat">{{ card.label }}</span>
    <template v-if="state">
      <span v-if="target && state!=='SKIP'">{{ target }}</span>
      <p role="status">{{ states[state] }}</p>
      <button v-if="['UNKNOWN','QUEUED','RUNNING','LEASED','UNCERTAIN'].includes(state)" type="button" class="tf-link" @click="check">核对回执</button>
    </template>
    <template v-else>
      <label v-if="mail" class="tf-field">收件邮箱<input type="email" v-model="target" maxlength="254" :disabled="disabled"/></label>
      <label v-if="chat" class="tf-field">发送目标<select v-model="target" :disabled="disabled">
        <option value="" disabled>请选择</option><option v-for="name in card.targets" :key="name" :value="name">{{ name }}</option>
      </select></label>
      <label v-if="mail || action==='CREATE'" class="tf-field">标题<input v-model="subject" maxlength="160" :disabled="disabled"/></label>
      <label v-if="action==='PROGRESS'" class="tf-field">实际进度（%）<input v-model.number="progress" type="number" min="0" max="100" :disabled="disabled"/></label>
      <label class="tf-field">{{ mail || chat ? '正文' : '说明' }}<textarea v-model="text" rows="3" maxlength="2000" :disabled="disabled"/></label>
      <p v-if="error" role="alert">{{ error }}</p>
      <footer class="tf-row">
        <button class="tf-btn primary" type="button" :disabled="disabled" @click="confirm">{{ saving ? '正在提交…' : '确认' + label }}</button>
        <button class="tf-link" type="button" :disabled="disabled" @click="state='SKIP'">跳过</button>
      </footer>
    </template>
  </section>
</template>
<style scoped>
.external { margin:10px 0; padding:12px; min-width:0; overflow-wrap:anywhere; border:1px solid var(--line,#dce3ef); border-radius:10px }
.external p { margin:0 }
</style>
