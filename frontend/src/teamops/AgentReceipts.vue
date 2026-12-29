<script setup lang="ts">
import { onBeforeUnmount, ref, watch } from 'vue'
import { History, RefreshCw } from 'lucide-vue-next'
import { get, post } from './api'
import { message } from './formSupport'
import { receiptStates, operationName, receiptPhase } from './agentReceipt'
import { pollDelay } from './polling'

type Item = {
  id:string; organization:string; submittedAt:string; action:string; state:string
  progress?:number; cancellable:boolean
}
type Page = { actor:string; items:Item[]; next:string }
const props = defineProps<{ actor:string; tenant?:string; compact?:boolean }>()
const route = '/my-agent-receipts'
const open = ref(false), busy = ref(false), saving = ref(false)
const page = ref<Page>()
const cursors = ref([''])
const confirmId = ref(''), issue = ref(''), notice = ref('')
const stamp = new Intl.DateTimeFormat('zh-CN',{ month:'2-digit',day:'2-digit',hour:'2-digit',minute:'2-digit',second:'2-digit',hour12:false })
let timer:number|undefined, epoch = 0, failures = 0

function suspend() {
  window.clearTimeout(timer)
  document.removeEventListener('visibilitychange', visible)
  epoch++
}
function visible() {
  window.clearTimeout(timer)
  if (!document.hidden && !busy.value && !confirmId.value) void refresh()
}
async function refresh() {
  if (!open.value || busy.value) return
  window.clearTimeout(timer)
  const mine = ++epoch
  busy.value = true
  try {
    const result = await get<Page>('',route,{tenant:props.tenant ?? '',before:cursors.value.at(-1) ?? ''})
    if (mine!==epoch) return
    if (result.actor !== props.actor) { page.value = undefined; throw new Error('账号已变化，请刷新工作台。') }
    page.value = result
    failures = 0
    issue.value = ''
  } catch (e) {
    if (mine!==epoch) return
    failures++
    issue.value = message(e)
    page.value = undefined
  } finally {
    if (mine===epoch) {
      busy.value = false
      if (!document.hidden && !confirmId.value && (failures>0 && failures<4 ||
          page.value?.items.some(row=>receiptPhase(row.state)==='pending'))) {
        timer=window.setTimeout(refresh,pollDelay(failures,true,document.hasFocus()))
      }
    }
  }
}
function move(cursor?:string) {
  if (busy.value || saving.value) return
  if (cursor) cursors.value.push(cursor)
  else cursors.value.pop()
  page.value = undefined
  confirmId.value = notice.value = ''
  void refresh()
}
function review(id:string) {
  window.clearTimeout(timer)
  confirmId.value = id
  notice.value = ''
  if (!id) void refresh()
}
async function cancel(row:Item) {
  if (saving.value || busy.value || row.id!==confirmId.value || !row.cancellable) return
  saving.value = true
  const mine = epoch
  try {
    const result = await post<Item>('',route+'/'+encodeURIComponent(row.id)+'/cancel',{confirmed:true})
    if (mine===epoch) notice.value = result.state==='CANCELLED' ? '已取消这次操作。' : '请核对最新状态。'
  } catch (e) {
    if (mine===epoch) notice.value = message(e)
  } finally {
    if (mine===epoch) {
      saving.value = false
      confirmId.value = ''
      void refresh()
    }
  }
}
watch([()=>props.tenant,()=>props.actor],()=>{ open.value = false })
watch(open, active=>{
  suspend()
  page.value = undefined
  confirmId.value = issue.value = notice.value = ''
  busy.value = saving.value = false
  failures = 0
  cursors.value = ['']
  if (active) {
    document.addEventListener('visibilitychange',visible)
    void refresh()
  }
})
onBeforeUnmount(suspend)
</script>

<template>
  <button type="button" class="receipt-link" :class="{ compact }" title="近 24 小时的 Agent 操作回执"
    aria-label="操作回执" aria-haspopup="dialog" @click="open=true">
    <History :size="16"/><span v-if="!compact">操作回执</span>
  </button>
  <el-dialog v-if="open" v-model="open" append-to-body width="min(540px, 96vw)" title="我的操作回执"
    :close-on-click-modal="!saving" :close-on-press-escape="!saving" :show-close="!saving">
    <div class="receipts ux-surface">
      <header><span>近 24 小时 · {{ tenant ? '当前组织' : '我的组织' }}</span>
        <button type="button" :disabled="busy || saving || !!confirmId" @click="refresh"><RefreshCw :size="15"/>刷新</button>
      </header>
      <p class="ux-caption">仅含本人在工作台对话中确认的 WeTask、WeLink 和邮件操作。编号与确认卡片一致。</p>
      <p v-if="issue" role="alert">{{ issue }}</p>
      <p v-if="notice" role="status">{{ notice }}</p>
      <p v-if="busy && !page" role="status">正在核对回执…</p>
      <p v-else-if="page && !page.items.length">{{ cursors.length>1 || page.next ? '本页暂无可见回执。' : '近 24 小时没有可见的提交记录。' }}</p>
      <div class="records" :key="cursors.length">
        <article v-for="row in page?.items" :key="row.id">
          <div class="ux-caption">{{ row.organization }} · {{ stamp.format(new Date(row.submittedAt)) }} · 编号 {{ row.id.slice(7,15) }}</div>
          <strong>{{ operationName(row.action) }}{{ row.progress!=null ? ' · '+row.progress+'%' : '' }}</strong>
          <p :class="receiptPhase(row.state)">{{ receiptStates[row.state] || receiptStates.UNKNOWN }}</p>
          <template v-if="row.cancellable">
            <div v-if="row.id===confirmId" class="verify">
              <span>取消后将不会发送或写入。</span>
              <button type="button" :disabled="saving" @click="review('')">保留</button>
              <button type="button" :disabled="saving" @click="cancel(row)">确认取消</button>
            </div>
            <button v-else type="button" :disabled="busy || saving" @click="review(row.id)">取消排队</button>
          </template>
        </article>
      </div>
      <footer v-if="cursors.length>1 || page?.next">
        <button type="button" :disabled="busy || saving || cursors.length===1" @click="move()">上一页</button>
        <span>第 {{ cursors.length }} 页</span>
        <button type="button" :disabled="busy || saving || !page?.next" @click="move(page?.next)">下一页</button>
      </footer>
    </div>
  </el-dialog>
</template>

<style scoped>
.receipt-link,.receipts button { color:#275b9f; border:0; background:transparent; padding:4px 6px; display:inline-flex; gap:6px; align-items:center; min-height:36px; font-size:var(--font-body,14px); cursor:pointer }
.receipt-link.compact { flex:none; padding:4px }
.receipts button:disabled { color:#77859b; cursor:default }
.receipts { overflow-wrap:anywhere; line-height:1.5 }
header,footer,.verify { display:flex; align-items:center; justify-content:space-between; gap:4px 10px; flex-wrap:wrap }
.records { max-height:50vh; overflow:auto }
article { border-top:1px solid var(--line,#dbe3ed); padding:12px 2px }
p { margin:4px 0 }
.ux-caption { margin-bottom:6px }
.attention,[role=alert] { color:#9a3f16 }
.finished { color:#147056 }
.pending { color:#37578d }
</style>
