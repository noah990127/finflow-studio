<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { X, Clock3, RefreshCw, ChevronDown, Info } from 'lucide-vue-next'
import { workSchedule, type ScheduleState, type ScheduleType } from '../api/business'
import { dailyCron, scheduleLocal, scheduleTime, scheduleStatusLabels } from '../domain/scheduling'

const props=defineProps<{projectId:string;sessionId:string;title:string;definitionId?:string;verified:boolean;running:boolean}>()
const emit=defineEmits<{close:[];changed:[]}>()
const state=ref<ScheduleState>({history:[]}), loading=ref(true), saving=ref(false), error=ref('')
const choices=[{id:'INTERVAL',label:'每隔一段时间'},{id:'DAILY',label:'每天'},{id:'WEEKLY',label:'每周'},{id:'ONCE',label:'指定日期执行一次'},{id:'CRON',label:'高级计划'}] as const
const period=ref<typeof choices[number]['id']>('DAILY'), interval=ref(60), time=ref('09:00'), timezone=ref('Asia/Shanghai'), first=ref(''), cron=ref('0 0 9 * * *'), days=ref(['MON','TUE','WED','THU','FRI'])
const week=[['MON','一'],['TUE','二'],['WED','三'],['THU','四'],['FRI','五'],['SAT','六'],['SUN','日']]
const binding=computed(()=>state.value.binding), versionChanged=computed(()=>!!binding.value&&binding.value.definitionId!==props.definitionId)
const onceCompleted=computed(()=>{const b=binding.value;return !!b&&!b.enabled&&b.scheduleType==='ONCE'&&!!b.firstAt&&state.value.history.some(f=>f.status==='SUCCEEDED'&&new Date(f.scheduledAt).getTime()===new Date(b.firstAt!).getTime())})
let timer:ReturnType<typeof setInterval>|undefined, generation=0
const fmt=(value:string)=>{try{return new Date(value).toLocaleString('zh-CN',{timeZone:binding.value?.timezone||timezone.value,hour12:false})}catch{return new Date(value).toLocaleString('zh-CN')}}
function loadForm(){const b=binding.value;if(!b)return;timezone.value=b.timezone||'Asia/Shanghai';interval.value=b.intervalMinutes||60;cron.value=b.cronExpression||'0 0 9 * * *';first.value=b.firstAt?scheduleLocal(b.firstAt,timezone.value):'';period.value=b.scheduleType||'INTERVAL';if(b.scheduleType==='CRON'){const m=/^0 (\d+) (\d+) \* \* (\*|(?:MON|TUE|WED|THU|FRI|SAT|SUN)(?:,(?:MON|TUE|WED|THU|FRI|SAT|SUN))*)$/.exec(b.cronExpression);if(m){time.value=`${m[2]!.padStart(2,'0')}:${m[1]!.padStart(2,'0')}`;period.value=m[3]==='*'?'DAILY':'WEEKLY';if(m[3]!=='*')days.value=m[3]!.split(',')}}}
async function refresh(initial=false){const token=++generation;if(initial)loading.value=true;try{const result=await workSchedule.state(props.projectId,props.sessionId);if(token!==generation)return;state.value=result;if(initial){loadForm();error.value=''}}catch(e){if(token===generation)error.value=e instanceof Error?e.message:'无法读取调度'}finally{if(token===generation)loading.value=false}}
async function save(){if(!props.definitionId||!props.verified||props.running||saving.value)return;saving.value=true;error.value='';try{let scheduleType:ScheduleType=period.value==='DAILY'||period.value==='WEEKLY'?'CRON':period.value;const expression=period.value==='DAILY'?dailyCron(time.value):period.value==='WEEKLY'?dailyCron(time.value,days.value):period.value==='CRON'?cron.value.trim():'';const firstAt=scheduleType==='ONCE'?scheduleTime(first.value,timezone.value):undefined;await workSchedule.save(props.projectId,{sessionId:props.sessionId,definitionId:props.definitionId,title:props.title,intervalMinutes:interval.value,enabled:true,scheduleType,cronExpression:expression,timezone:timezone.value,firstAt});await refresh(true);emit('changed')}catch(e){error.value=e instanceof Error?e.message:'调度保存失败'}finally{saving.value=false}}
async function pause(){if(!binding.value||saving.value)return;saving.value=true;try{await workSchedule.pause(props.projectId,binding.value.id);await refresh(true);emit('changed')}catch(e){error.value=e instanceof Error?e.message:'暂停失败'}finally{saving.value=false}}
onMounted(()=>{void refresh(true);timer=setInterval(()=>{if(!saving.value)void refresh()},5000)})
onBeforeUnmount(()=>{generation++;clearInterval(timer)})
</script>
<template>
  <Teleport to="body"><div class="schedule-backdrop" @click.self="!saving&&emit('close')"><section class="schedule-dialog" role="dialog" aria-modal="true" aria-labelledby="schedule-title" @keydown.esc="!saving&&emit('close')">
    <header><div class="schedule-heading"><Clock3 :size="20"/><div><h2 id="schedule-title">工序调度</h2><p>{{title}}</p></div></div><button class="schedule-close" type="button" aria-label="关闭调度" :disabled="saving" @click="emit('close')"><X :size="18"/></button></header>
    <div v-if="loading" class="schedule-note">正在读取调度配置…</div><template v-else>
      <div v-if="binding" class="schedule-state"><span :class="['schedule-dot',{enabled:binding.enabled}]"/><strong>{{binding.enabled?'已启用':onceCompleted?'已完成':'已暂停'}}</strong><span v-if="binding.enabled">下次：{{fmt(binding.nextAt)}}</span><span v-else>{{onceCompleted?'单次计划已执行完成':'不会启动新的计划任务'}}</span><button v-if="binding.enabled" type="button" :disabled="saving" @click="pause">暂停调度</button></div>
      <div v-if="!verified" class="schedule-readiness" role="status"><Info :size="16"/><div><strong>暂不可启用</strong><p>当前固定工序还未验证成功。成功执行一次后，即可启用调度。</p></div></div><p v-else-if="versionChanged" class="schedule-warning">工序已更新，保存后将绑定当前验证版本。</p><p v-if="binding?.error" class="schedule-warning">{{binding.error}}</p>
      <form class="schedule-form" @submit.prevent="save">
        <label class="schedule-field">执行方式<span class="schedule-select"><select v-model="period"><option v-for="c in choices" :key="c.id" :value="c.id">{{c.label}}</option></select><ChevronDown :size="16" aria-hidden="true"/></span></label>
        <label v-if="period==='INTERVAL'" class="schedule-field">间隔（分钟）<input type="number" v-model.number="interval" min="1" max="10080" required/></label>
        <label v-if="period==='DAILY'||period==='WEEKLY'" class="schedule-field">执行时间<input type="time" v-model="time" required/></label>
        <fieldset v-if="period==='WEEKLY'"><legend>执行日</legend><label v-for="d in week" :key="d[0]"><input type="checkbox" :value="d[0]" v-model="days"/>周{{d[1]}}</label></fieldset>
        <label v-if="period==='ONCE'" class="schedule-field">执行日期和时间<input type="datetime-local" v-model="first" required/></label>
        <label v-if="period==='CRON'" class="schedule-field">Cron 表达式<input v-model="cron" required placeholder="0 0 9 * * *"/><small>秒、分、时、日、月、星期；秒固定为 0。</small></label>
        <label class="schedule-field">时区<input v-model="timezone" list="schedule-zones" required/><datalist id="schedule-zones"><option>Asia/Shanghai</option><option>Asia/Hong_Kong</option><option>Asia/Singapore</option><option>UTC</option><option>America/New_York</option><option>Europe/London</option></datalist></label>
        <p class="schedule-note">使用已验证的工序和最新资料。运行失败或超时后暂停，请先核对结果再手动继续。暂停不影响已派发的执行。</p>
        <p v-if="error" role="alert" class="schedule-error">{{error}}</p>
        <div class="schedule-actions"><button type="button" :disabled="saving" @click="emit('close')">关闭</button><button class="schedule-primary" :disabled="saving||!verified||running||!definitionId">{{saving?'保存中…':'保存并启用'}}</button></div>
      </form>
      <section class="schedule-history"><header><h3>调度记录</h3><button type="button" class="schedule-refresh" title="刷新调度记录" aria-label="刷新调度记录" @click="refresh()"><RefreshCw :size="15"/></button></header><p v-if="!state.history.length" class="schedule-empty">尚无调度记录</p><article v-for="f in state.history" :key="f.id"><div><strong>{{scheduleStatusLabels[f.status]||f.status}}</strong><small v-if="f.retryCount"> · 已恢复 {{f.retryCount}} 次</small><p>计划 {{fmt(f.scheduledAt)}} · 更新 {{fmt(f.updatedAt)}}</p><p v-if="f.error" class="schedule-error">{{f.error}}</p></div></article></section>
    </template><p v-if="loading&&error" class="schedule-error">{{error}}</p>
  </section></div></Teleport>
</template>
<style scoped>
.schedule-backdrop { position: fixed; inset: 0; z-index: 3000; background: #233c574d; display: grid; place-items: center; padding: 20px; }
.schedule-dialog { background: #fff; width: min(500px, 100%); max-height: calc(100dvh - 40px); overflow: auto; box-sizing: border-box; padding: 24px; border-radius: 12px; box-shadow: 0 16px 48px #193a5d30; color: #344b65; font-size: 13px; }
.schedule-dialog > header, .schedule-heading, .schedule-state, .schedule-history header { display: flex; align-items: center; gap: 10px; }
.schedule-dialog > header { justify-content: space-between; }
.schedule-heading > svg { color: #236dcc; flex-shrink: 0; }
.schedule-heading { min-width: 0; }
.schedule-heading h2 { font-size: 18px; margin: 0; line-height: 1.4; }
.schedule-heading p { font-size: 12px; color: #718399; margin: 4px 0 0; overflow-wrap: anywhere; }
.schedule-close { display: grid; place-items: center; width: 30px; height: 30px; flex: 0 0 30px; border: 0; border-radius: 6px; background: none; color: #74869b; cursor: pointer; padding: 0; }
.schedule-close:hover { background: #f0f4f9; }
.schedule-state { margin-top: 16px; flex-wrap: wrap; background: #f5f8fc; border: 1px solid #e1e8f1; padding: 11px; border-radius: 6px; }
.schedule-state strong { font-weight: 600; }
.schedule-state span:not(.schedule-dot) { flex: 1; min-width: 110px; font-size: 12px; color: #708297; }
.schedule-dot { width: 8px; height: 8px; border-radius: 50%; background: #9aa7b7; }
.schedule-dot.enabled { background: #289b72; }
.schedule-readiness { display: flex; align-items: flex-start; gap: 9px; margin: 16px 0 0; padding: 10px 12px; color: #855a24; background: #fffbf2; border: 1px solid #f0e3c9; border-radius: 6px; font-size: 12px; line-height: 1.5; }
.schedule-readiness svg { flex: none; margin-top: 1px; }
.schedule-readiness strong { display: block; font-weight: 600; }
.schedule-readiness p { margin: 3px 0 0; }
.schedule-form { display: flex; flex-direction: column; gap: 13px; margin: 18px 0; }
.schedule-field { display: block; min-width: 0; font-size: 13px; line-height: 1.5; font-weight: 500; }
/* Explicit dimensions and appearance prevent Safari's native select from collapsing. */
.schedule-field > input, .schedule-select > select { display: block; inline-size: 100%; min-inline-size: 0; block-size: 40px; min-block-size: 40px; box-sizing: border-box; margin-top: 6px; border: 1px solid #d2deeb; border-radius: 6px; padding: 0 11px; color: #344b65; font-family: inherit; font-size: 14px; font-weight: 400; line-height: normal; background: #fff; -webkit-appearance: none; appearance: none; }
.schedule-field > input[type='time'], .schedule-field > input[type='datetime-local'] { text-align: left; min-inline-size: 0; line-height: 38px; }
.schedule-field > input::-webkit-date-and-time-value { text-align: left; margin: 0; line-height: 38px; min-height: 38px; }
.schedule-select { display: block; position: relative; }
.schedule-select > select { padding-inline-end: 36px; cursor: pointer; }
.schedule-select > svg { position: absolute; right: 12px; top: 50%; transform: translateY(-50%); pointer-events: none; color: #718399; }
.schedule-field :is(input, select):hover { border-color: #aabed4; }
.schedule-field :is(input, select):focus-visible { outline: 2px solid #b9d4fa; outline-offset: 1px; border-color: #3276cf; }
.schedule-form fieldset { border: 1px solid #d8e2ec; border-radius: 6px; display: flex; gap: 10px; flex-wrap: wrap; margin: 0; padding: 10px; }
.schedule-form fieldset label { display: flex; gap: 5px; align-items: center; }
.schedule-form small { display: block; margin-top: 5px; }
.schedule-form small, .schedule-note { font-size: 12px; color: #718399; line-height: 1.65; font-weight: 400; margin-bottom: 0; }
.schedule-form > .schedule-note { margin: 0; }
.schedule-warning, .schedule-error { color: #a45732; font-size: 12px; line-height: 1.65; overflow-wrap: anywhere; }
.schedule-actions { display: flex; justify-content: flex-end; gap: 9px; margin-top: 3px; }
.schedule-dialog button:not(.schedule-close) { display: inline-flex; align-items: center; justify-content: center; min-height: 36px; box-sizing: border-box; background: #fff; border: 1px solid #d8e2ec; border-radius: 6px; padding: 0 13px; color: #526b85; cursor: pointer; font: inherit; -webkit-appearance: none; appearance: none; }
.schedule-dialog button:not(.schedule-close):not(:disabled):hover { background: #f4f7fb; }
.schedule-dialog button.schedule-primary { background: #236dcc; color: #fff; border-color: #236dcc; font-weight: 500; }
.schedule-dialog button.schedule-primary:not(:disabled):hover { background: #1b5fb9; }
.schedule-dialog button:disabled { cursor: not-allowed; }
.schedule-dialog button.schedule-primary:disabled { background: #e5edf8; color: #708fb6; border-color: #e5edf8; }
.schedule-history { border-top: 1px solid #e5eaf1; padding-top: 14px; }
.schedule-history header { justify-content: space-between; }
.schedule-history h3 { margin: 0; font-size: 14px; }
.schedule-dialog button.schedule-refresh { width: 30px; min-height: 30px; padding: 0; }
.schedule-empty { font-size: 12px; color: #8190a3; margin: 12px 0 0; line-height: 1.6; }
.schedule-history article { border-bottom: 1px solid #ecf0f5; padding: 11px 0; }
.schedule-history article:last-child { border-bottom: 0; padding-bottom: 0; }
.schedule-history article p { margin: 5px 0; font-size: 11px; color: #7e8ea2; }
.schedule-history article .schedule-error { color: #a45732; }
@media (max-width: 440px) { .schedule-backdrop { padding: 12px; } .schedule-dialog { padding: 18px; max-height: calc(100dvh - 24px); } }
</style>
