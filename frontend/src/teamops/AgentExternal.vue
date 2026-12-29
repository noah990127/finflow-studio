<script setup lang="ts">
import { computed, onBeforeUnmount, ref } from 'vue'
import { get, post } from './api'
import { mailTarget, operationName, receiptStates as states, receiptPhase } from './agentReceipt'
import { message } from './formSupport'
import type { ExternalCard } from './teamAgent'
import './forms.css'

const props = defineProps<{ tenant:string; card:ExternalCard; active:boolean; locked:boolean; question:string }>()
const emit = defineEmits<{ busy:[boolean]; changed:[string] }>()
const { card, tenant } = props
const path = '/assistant/connections/' + encodeURIComponent(card.id)
const action = card.action
const mail = action === 'SEND_MAIL'
const chat = action === 'SEND_WELINK'
const label = operationName(action)
const target = ref(mail ? mailTarget(props.question) : chat && card.targets.length === 1 ? card.targets[0] : '')
const subject = ref(card.subject)
const text = ref(card.text)
const progress = ref<number | ''>(card.progress ?? '')
const saving = ref(false)
const error = ref('')
const state = ref('')
const disabled = computed(()=>props.locked || saving.value)
let closed = false, timer:number|undefined, polls = 0
const checking = ref(false)
function visibility() {
  window.clearTimeout(timer)
  if (!document.hidden && receiptPhase(state.value)==='pending') void check()
}
document.addEventListener('visibilitychange', visibility)
onBeforeUnmount(()=>{
  closed = true
  document.removeEventListener('visibilitychange', visibility)
  window.clearTimeout(timer)
})
function update(value:string) {
  if (closed) return
  window.clearTimeout(timer)
  state.value = Object.hasOwn(states,value) ? value : 'UNKNOWN'
  if (['SENT','SUCCEEDED'].includes(value)) emit('changed',card.id)
  if (!document.hidden && receiptPhase(value)==='pending' && polls++<35)
    timer = window.setTimeout(check,Math.min(7000,1000+polls*350))
}
async function check() {
  if (closed || checking.value || receiptPhase(state.value)==='finished') return
  window.clearTimeout(timer)
  checking.value=true
  try { update((await get<{state:string}>(tenant,path)).state) }
  catch { update('UNKNOWN') }
  finally { checking.value=false }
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
      <span v-if="state!=='SKIP'" class="ux-caption">操作回执 · 编号 {{ card.id.slice(7,15) }}</span>
      <button v-if="receiptPhase(state)==='pending' || ['UNKNOWN','UNCERTAIN'].includes(state)" type="button" class="tf-link" :disabled="checking" @click="check">核对回执</button>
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
