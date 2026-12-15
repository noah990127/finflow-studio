<script setup lang="ts">
import { computed, onBeforeUnmount, ref, shallowRef } from 'vue'
import { get, post, requestId, write } from './api'
import { dateTime } from './labels'

type Policy = {
  enabled: boolean; dailyLimit: number; inputPrice: number | null; outputPrice: number | null; version: number
}
type Amount = { estimatedCny: number | null }
type AgentRow = {
  agent: {name: string; label: string; inference: boolean}
  policy: Policy
  today: Amount & { admitted: number; blocked: number; priced: number }
}
type Overview = { zone: string; rows: AgentRow[] }
type Item = Amount & {
  id: string; createdAt: string; kind: string; actor: string; action: string; ref: string; outcome: string
  elapsedMs: number | null; policyVersion: number | null; inputSummary: string | null; finishedAt: string | null
  modelName: string | null; modelHash: string | null; inputTokens: number | null; outputTokens: number | null
  cachedTokens: number | null; inputPrice: number | null; outputPrice: number | null
}
type Replay = { record: Item; history: Item[]; earlier: boolean; policy: Record<string,Policy> }
const props = defineProps<{ tenant: string }>()
const path = '/governance'
const open = ref(false)
const audit = ref(false)
const busy = ref(false)
const error = ref('')
const message = ref('')
const data = shallowRef<Overview>()
const selected = ref('')
const active = computed(() => data.value?.rows.find(row => row.agent.name === selected.value))
const policy = ref<Policy>()
const draftFilters = ref(blankFilters())
const applied = ref(blankFilters())
const results = shallowRef<{ items: Item[]; more: boolean }>()
const page = ref(1)
const replay = shallowRef<Replay>()
const dirty = computed(() => JSON.stringify(draftFilters.value) !== JSON.stringify(applied.value))
const summaries = computed(() => data.value?.rows.filter(row => !row.policy.enabled || row.today.blocked).length)
const kinds: Record<string,string> = {
  agent: 'Agent 调用', agent_policy: '策略', audit: '审计', task: '任务', project: '项目', meeting: '会议',
  decision: '决策', intake: '交办', objective: '目标', tenant: '组织', unit: '部门', member: '成员',
  calendar_binding: '日程关联', wetask_binding: 'WeTask 项目', device: '桌面助手',
  playbook: '方法', notice: '提醒', connector: '连接', meeting_rule: '会议规则',
}
const outcomes: Record<string,string> = {
  OK: '成功', FAILED: '失败', LIMIT: '超限', PAUSED: '已暂停', INVALID_REQUEST: '参数无效',
  FORBIDDEN: '无权限', RUNNING: '执行中', UNKNOWN: '未收到完成记录',
}
const actions: Record<string,string> = {
  ALLOW:'允许调用', PAUSE:'暂停调用', EXPORT:'导出记录', CREATE:'创建', UPDATE:'更新', ADD:'新增',
  PROJECT_BRIEF:'会前提醒', PROJECT_PROGRESS:'项目进度提醒', PROJECT_RISK:'项目风险提醒',
  BIND:'绑定项目', CLEAR:'解除关联', SUBSCRIPTIONS:'设置项目提醒', MEETING_BOUND:'关联会议', MEETING_UNBOUND:'解除会议关联',
  CLAIM:'认领', ACCEPT:'验收', SUBMIT:'提交', CONFIRM:'确认', CANCEL:'取消', PROGRESS:'更新进度', ASSIGN:'指派',
}
function blankFilters() {
  return { kind: '', action: '', outcome: '', actor: '', ref: '', from: '', through: '' }
}
function pick(name: string) {
  selected.value = name
  policy.value = active.value && { ...active.value.policy }
  message.value = ''
}
let ticket = 0
function reset() {
  ticket++
  data.value = results.value = replay.value = undefined
  draftFilters.value = applied.value = blankFilters()
  busy.value = audit.value = false
  error.value = message.value = ''
}
onBeforeUnmount(reset)
async function execute<T>(operation: () => Promise<T>, done: (value: T) => void) {
  if (busy.value) return
  const sequence = ++ticket
  busy.value = true
  error.value = message.value = ''
  try {
    const result = await operation()
    if (sequence === ticket) done(result)
  } catch (cause) {
    if (sequence !== ticket) return
    if ([401,403].includes((cause as {status?: number}).status ?? 0)) reset()
    error.value = (cause as Error).message
  } finally {
    if (sequence === ticket) busy.value = false
  }
}
function refresh() {
  execute(() => get<Overview>(props.tenant, path), next => {
    data.value = next
    pick(active.value ? selected.value : next.rows[0].agent.name)
  })
}
function toggle() {
  open.value = !open.value
  if (open.value) refresh()
  else reset()
}
function submit() {
  if (!active.value || !policy.value) return
  const edit = policy.value
  const action = edit.enabled ? '允许' : '暂停'
  const quota = edit.dailyLimit ? '每天最多 ' + edit.dailyLimit + ' 次' : '不限次数'
  if (!window.confirm('确认' + action + '「' + active.value.agent.label + '」？\n' + quota + '。影响整个组织的后续调用。')) return
  const command = { ...edit, inputPrice: String(edit.inputPrice) === '' ? null : edit.inputPrice,
    outputPrice: String(edit.outputPrice) === '' ? null : edit.outputPrice, agent: selected.value, confirmed: true }
  execute(() => write<Overview>(props.tenant,path+'/policy',command), next => {
    data.value = next
    pick(selected.value)
    message.value = '策略已保存'
  })
}
function search(next = 1) {
  audit.value = true
  const selection = { ...draftFilters.value }
  replay.value = undefined
  execute(() => get<{items: Item[]; more: boolean}>(props.tenant,path+'/audit',{ ...selection, page: next }), value => {
    results.value = value
    applied.value = selection
    page.value = next
  })
}
function agentCalls() {
  draftFilters.value = { ...blankFilters(), kind: 'agent', action: selected.value }
  search()
}
function inspect(id: string) {
  if (replay.value?.record.id === id) replay.value = undefined
  else execute(() => get<Replay>(props.tenant,path+'/audit/'+encodeURIComponent(id)), value => { replay.value = value })
}
function download() {
  if (dirty.value || !results.value?.items.length ||
      !window.confirm('下载当前筛选范围内的审计记录？\n文件包含账号和操作元数据。请妥善保管，本次导出会留痕。')) return
  const filters = { ...applied.value, from: applied.value.from || null, through: applied.value.through || null }
  execute(() => post<{ items: Item[] }>(props.tenant,path+'/export',{ filters, requestId: requestId(), confirmed: true }), value => {
    const file = new Blob([JSON.stringify(value,null,2)], { type: 'application/json' })
    const a = document.createElement('a')
    const url = URL.createObjectURL(file)
    a.href = url
    a.download = 'teamops-audit-' + new Date().toISOString().slice(0,10) + '.json'
    a.click()
    setTimeout(() => URL.revokeObjectURL(url), 60000)
    message.value = '已生成 ' + value.items.length + ' 条审计记录'
  })
}
function cost(value: number | null) {
  return value == null ? '未计价' : '¥' + value.toLocaleString('zh-CN',{ maximumFractionDigits: 10 })
}
</script>

<template>
  <section class="governance team-box">
    <button type="button" class="disclosure" :aria-expanded="open" @click="toggle">
      <strong>Agent 权限与审计</strong><span class="team-link">{{ open ? '收起' : '查看' }}</span>
    </button>
    <div v-if="open" class="body" :aria-busy="busy">
      <div class="row">
        <button class="team-btn" :class="{primary:!audit}" :disabled="busy" @click="audit=false;refresh()">调用策略</button>
        <button class="team-btn" :class="{primary:audit}" :disabled="busy" @click="search()">操作记录</button>
        <button class="team-link" :disabled="busy" @click="audit ? search() : refresh()">刷新</button>
      </div>
      <div v-if="error" role="alert" class="team-alert">{{ error }}</div>
      <span v-if="message || busy" role="status" class="team-muted">{{ busy ? '正在处理…' : message }}</span>

      <form v-if="!audit && data && active && policy" @submit.prevent="submit">
        <label>管理能力
          <select class="team-input" :disabled="busy" :value="selected" @change="pick(($event.target as HTMLSelectElement).value)">
            <option v-for="row in data.rows" :key="row.agent.name" :value="row.agent.name">
              {{ !row.policy.enabled ? '已暂停 · ' : '' }}{{ row.agent.inference ? '模型' : '工具' }} · {{ row.agent.label }}
            </option>
          </select>
        </label>
        <div class="row">
          <strong>{{ active.policy.enabled ? '允许' : '已暂停' }}</strong>
          <span>今日放行 {{ active.today.admitted }} 次，拦截 {{ active.today.blocked }} 次</span>
          <span v-if="active.agent.inference">{{ active.today.priced }} 次可估算费用 · {{ cost(active.today.estimatedCny) }}</span>
          <button type="button" class="team-link" :disabled="busy" @click="agentCalls">查看调用记录</button>
        </div>
        <div class="row">
          <label class="switch"><input v-model="policy.enabled" type="checkbox" :disabled="busy">允许后续调用</label>
          <label>全组织每日次数，0 表示不限
            <input class="team-input" type="number" v-model.number="policy.dailyLimit" min="0" max="1000000" step="1" required :disabled="busy">
          </label>
        </div>
        <details v-if="active.agent.inference" :key="selected">
          <summary>费用估算 · 人民币元 / 百万 Token</summary>
          <div class="row">
            <label>输入单价<input class="team-input" type="number" v-model.number="policy.inputPrice" step="0.000001" min="0" max="99999999.999999" :disabled="busy" placeholder="未设置"></label>
            <label>输出单价<input class="team-input" type="number" v-model.number="policy.outputPrice" step="0.000001" min="0" max="99999999.999999" :disabled="busy" placeholder="未设置"></label>
          </div>
          <small>两项一起填写或一起留空。缺少用量或价格时不估算，缓存折扣与实际结算以服务商为准。</small>
        </details>
        <div class="team-muted">按 {{ data.zone }} 零点重置。失败也计次。组织许可仍受部署配置和当前用户权限约束。{{ summaries ? '今日有 ' + summaries + ' 项能力已暂停或有拦截。' : '' }}</div>
        <div><button type="submit" class="team-btn primary" :disabled="busy">保存策略</button></div>
      </form>

      <template v-if="audit">
        <form @submit.prevent="search()">
          <div class="filters">
            <label>类型<select class="team-input" v-model="draftFilters.kind"><option value="">全部记录</option>
              <option v-for="(label,key) in kinds" :key="key" :value="key">{{ label }}</option></select></label>
            <label>操作人<input class="team-input" v-model.trim="draftFilters.actor" placeholder="账号" maxlength="64"></label>
            <label>结果<select class="team-input" v-model="draftFilters.outcome"><option value="">全部结果</option>
              <option v-for="(label,key) in outcomes" :key="key" :value="key">{{ label }}</option></select></label>
          </div>
          <details :open="!!draftFilters.action || !!draftFilters.ref || !!draftFilters.from || !!draftFilters.through">
            <summary>日期和操作编号{{ data ? ' · ' + data.zone : '' }}</summary>
            <div class="filters">
              <label>开始日期<input class="team-input" type="date" v-model="draftFilters.from"></label>
              <label>结束日期<input class="team-input" type="date" v-model="draftFilters.through"></label>
              <label>操作或工具<input class="team-input" v-model.trim="draftFilters.action" maxlength="64" placeholder="如 CREATE 或 task.search"></label>
              <label>对象编号<input class="team-input" v-model.trim="draftFilters.ref" maxlength="128"></label>
            </div>
          </details>
          <div class="row">
            <button class="team-btn primary" :disabled="busy">查询</button>
            <button type="button" class="team-btn" :disabled="busy" @click="draftFilters=blankFilters();search()">清空筛选</button>
            <button type="button" class="team-link" :disabled="busy || dirty || !results?.items.length" @click="download">导出 JSON</button>
          </div>
        </form>
        <div class="team-muted">按账号和编号精确匹配。导出所选范围最多 5000 条，不含业务正文。点击记录只读回放，不会重新执行。</div>
        <div v-if="dirty" class="team-muted">筛选条件有变化，请点击查询。</div>
        <template v-else-if="results">
          <p v-if="!results.items.length" class="team-muted">当前范围内没有记录</p>
          <div v-for="entry in results.items" :key="entry.id" class="audit-entry">
            <button class="entry" :aria-expanded="replay?.record.id === entry.id" :disabled="busy" @click="inspect(entry.id)">
              <span>{{ dateTime(entry.createdAt) }}</span><span>{{ entry.actor }}</span>
              <span>{{ kinds[entry.kind] || entry.kind }} · {{ actions[entry.action] || entry.action }}</span>
              <span class="team-link">{{ outcomes[entry.outcome] || entry.outcome }}</span>
            </button>
            <div v-if="replay?.record.id === entry.id" class="trace">
              <strong>只读回放 · {{ entry.action }}</strong>
              <div>记录 {{ entry.id }}</div>
              <div v-if="entry.ref">对象 {{ entry.ref }}</div>
              <template v-if="entry.kind === 'agent'">
                <div>{{ replay.record.inputSummary || '无输入摘要' }} · 策略版本 {{ replay.record.policyVersion ?? '历史' }} · {{ replay.record.elapsedMs }} 毫秒</div>
                <div>执行结果 {{ outcomes[replay.record.outcome] || replay.record.outcome }}<span v-if="replay.record.finishedAt"> · {{ dateTime(replay.record.finishedAt) }}</span></div>
                <template v-if="replay.record.modelName || replay.record.inputTokens != null">
                  <div>模型 {{ replay.record.modelName }} · {{ replay.record.modelHash }}</div>
                  <div>输入 {{ replay.record.inputTokens ?? '未知' }}，其中缓存 {{ replay.record.cachedTokens ?? '未知' }}，输出 {{ replay.record.outputTokens ?? '未知' }} Token</div>
                  <div>估算 {{ cost(replay.record.estimatedCny) }} · 输入和输出单价 {{ replay.record.inputPrice ?? '—' }} / {{ replay.record.outputPrice ?? '—' }}</div>
                </template>
              </template>
              <div v-for="(state,stage) in replay.policy" :key="stage">{{ stage === 'before' ? '变更前' : '变更后' }} · {{ state.enabled ? '允许' : '暂停' }} · 每日 {{ state.dailyLimit || '不限' }} · 输入和输出单价 {{ state.inputPrice ?? '—' }} / {{ state.outputPrice ?? '—' }}</div>
              <div v-if="replay.earlier">仅列截至此时最近 50 条，较早记录可按对象编号查询。</div>
              <div v-for="item in replay.history" :key="item.id">{{ dateTime(item.createdAt) }} · {{ item.actor }} · {{ actions[item.action] || item.action }}</div>
            </div>
          </div>
          <div class="row" v-if="page>1 || results.more">
            <button class="team-btn" :disabled="busy || page===1" @click="search(page-1)">上一页</button>
            <span>第 {{ page }} 页</span>
            <button class="team-btn" :disabled="busy || !results.more" @click="search(page+1)">下一页</button>
          </div>
        </template>
      </template>
    </div>
  </section>
</template>

<style scoped>
.governance { margin-bottom: 12px; font-size: 14px; overflow-wrap: anywhere; }
.disclosure, .entry { display: flex; align-items: center; justify-content: space-between; width: 100%; gap: 8px; text-align: left; background: none; border: none; color: inherit; padding: 14px 16px; }
.body, form { display: grid; min-width: 0; grid-template-columns: minmax(0,1fr); gap: 12px; }
.body { padding: 4px 16px 16px; }
.row, .switch { display: flex; gap: 10px; flex-wrap: wrap; align-items: center; }
.row > label { min-width: 0; flex: 1 1 180px; }
.filters { display: grid; gap: 8px; grid-template-columns: repeat(auto-fit,minmax(min(165px,100%),1fr)); }
label { display: grid; min-width: 0; gap: 5px; font-size: 13px; }
summary { color: #215fc8; cursor: pointer; }
details > div { margin: 12px 0; }
small { color: #68798e; }
.audit-entry { border-top: 1px solid #dfe5ed; }
.entry { padding: 10px 0; display: grid; grid-template-columns: 140px minmax(0,1fr) minmax(0,2fr) auto; font-size: 13px; }
.trace { background: #f6f9fd; padding: 12px; border-radius: 8px; line-height: 1.8; font-size: 13px; }
@media(max-width:720px) { .entry { grid-template-columns: minmax(0,1fr) minmax(0,1fr); } }
</style>
