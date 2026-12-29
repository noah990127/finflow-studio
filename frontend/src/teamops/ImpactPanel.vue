<script setup lang="ts">
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { get } from './api'
import { message } from './formSupport'
import { dateTime } from './labels'
import { percentage, origins, timeDelta, totals, workflows, type Impact } from './impact'
const props=defineProps<{ tenant:string; actor:string; scopeKey:string }>()
const open=ref(false), issue=ref(''), busy=ref(false)
const data=shallowRef<Impact>()
const overview=computed(()=>totals(data.value?.deliveries??[]))
let generation=0
async function fetchImpact() {
  const id=++generation
  data.value=undefined
  issue.value=''
  busy.value=true
  try {
    const result=await get<Impact>(props.tenant,'/impact')
    if (id===generation) data.value=result
  } catch(e) {
    if (id===generation) issue.value=message(e)
  } finally { if (id===generation) busy.value=false }
}
watch(open,show=>{
  generation++
  data.value=undefined
  if (show) void fetchImpact()
})
watch([()=>props.tenant,()=>props.actor,()=>props.scopeKey],()=>{open.value=false})
onBeforeUnmount(()=>{ generation++ })
</script>

<template>
  <button type="button" class="team-link" aria-haspopup="dialog" @click="open=true">AI 成效</button>
  <el-drawer v-model="open" title="AI 成效" size="min(570px, 100vw)" append-to-body>
    <section class="ux-surface impact-body" aria-label="团队 AI 成效">
      <div class="intro">
        <span>近 30 天 · 我的管理范围</span>
        <button type="button" class="team-link" :disabled="busy" @click="fetchImpact">刷新</button>
      </div>
      <p v-if="busy" role="status">正在汇总交付记录…</p>
      <p v-if="issue" role="alert" class="team-alert">{{ issue }} 请刷新后重试。</p>
      <template v-if="data">
        <p class="ux-caption">{{ dateTime(data.since) }} 至 {{ dateTime(data.asOf) }}</p>
        <h3 class="ux-section-title">AI 成果交付</h3>
        <template v-if="overview.submitted">
          <div class="figures">
            <div><strong>{{ overview.assisted }} / {{ overview.submitted }}</strong>AI 提交 / 全部提交</div>
            <div><strong>{{ overview.approved }}</strong>AI 成果验收通过</div>
            <div><strong>{{ overview.returned }}</strong>AI 成果被退回</div>
          </div>
          <p class="ux-caption">按每次提交计数，返工后重新提交会另计。仅统计通过 AI 成员提交的成果，未评审或已取消的不计入通过与退回。</p>
          <article v-for="row in data.deliveries" :key="row.source">
            <strong>{{ origins[row.source] }}</strong>
            <p>共 {{ row.submitted }} 次提交，AI 提交 {{ row.assisted }} 次，通过 {{ row.approved }} 次，退回 {{ row.returned }} 次。</p>
            <p v-if="row.returned" class="hint">已评审的 AI 成果退回率 {{ percentage(row.returned,row.approved+row.returned) }}。建议核对验收条件，补充合格样例。</p>
          </article>
        </template>
        <p v-else>暂无团队提交记录。委派后提交的成果会在这里与验收结果一起统计。</p>
        <h3 class="ux-section-title">人工用时与修改</h3>
        <article v-for="row in data.comparisons" :key="row.workflow">
          <div class="intro"><strong>{{ workflows[row.workflow] }}</strong><strong :class="row.assisted>row.manual?'hint':'gain'">{{ timeDelta(row) }}</strong></div>
          <p>{{ row.samples }} 份反馈 · 人工修改 {{ row.modified }} 份（{{ percentage(row.modified,row.samples) }}），含重做 {{ row.rewritten }} 份。</p>
          <p class="ux-caption">纯人工合计 {{ row.manual }} 分钟，AI 协作后实际人工合计 {{ row.assisted }} 分钟。</p>
          <p v-if="row.assisted>row.manual || row.rewritten>0" class="hint">建议先检查输入资料是否齐全，再调整模板和核对步骤。</p>
        </article>
        <p v-if="!data.comparisons.length">暂无达到汇总条件的反馈。</p>
        <p class="ux-caption">任务负责人在已验收任务中自愿填写，每类至少 3 人才显示。平均节省用同类纯人工用时减去本次人工用时，再按份取平均。结果受取样影响。</p>
        <h3 class="ux-section-title">团队复用 · 当前发布版本累计</h3>
        <article v-for="(item,index) in [...data.templates,...data.methods]" :key="index">
          <strong>{{ item.name }} · v{{ item.version }}</strong>
          <p>{{ item.project }} · {{ item.category==='FLOW'?'流程':'项目方法' }} · 带入 {{ item.uses }} 次<template v-if="item.category==='FLOW'">，派生 {{ item.forks }} 份</template></p>
        </article>
        <p v-if="!data.templates.length && !data.methods.length">还没有被复用的在用流程或项目方法。</p>
        <p class="ux-caption">每类展示前 5 项。带入草稿或任务、派生为个人副本都不代表已实际执行。</p>
        <template v-if="data.admin">
          <h3 class="ux-section-title">全组织能力故障</h3>
          <article v-for="item in data.incidents" :key="item.label">
            <strong>{{ item.label }}</strong>
            <p>{{ item.attempts }} 次已结束调用中 {{ item.failures }} 次失败（{{ percentage(item.failures,item.attempts) }}）。</p>
          </article>
          <p v-if="!data.incidents.length">暂无达到汇总条件的调用故障。</p>
          <p class="ux-caption">仅汇总有 3 人及以上使用的纪要、交办、决策、规划与成果评估能力，排除停用和限额。故障请先排查连接与模型服务。</p>
        </template>
      </template>
    </section>
  </el-drawer>
</template>

<style scoped>
.impact-body { min-width:0; overflow-wrap:anywhere; line-height:1.5 }
.intro,.figures { display:flex; align-items:center; justify-content:space-between; flex-wrap:wrap; gap:8px }
.figures > div { flex:1 1 128px; border:1px solid var(--line,#dbe3ed); padding:10px; border-radius:8px }
.figures strong { display:block; font-size:var(--font-title,20px); color:#275b9f }
h3 { margin:20px 0 8px }
article { border-top:1px solid var(--line,#dbe3ed); padding:12px 0 }
p { margin:4px 0 }
.hint { color:#92500d }
.gain { color:#147056 }
button { min-height:36px }
</style>
