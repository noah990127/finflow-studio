<script setup lang="ts">
import { ArrowUpRight } from 'lucide-vue-next'
import { dateTime, riskLabels, statusLabels } from './labels'
import type { Brief } from './types'

defineProps<{ answer:Brief; person?:(name:string)=>string }>()
const emit=defineEmits<{ open:[id:string] }>()
</script>
<template>
  <section class="snapshot ux-surface" aria-label="任务概览">
    <p>{{ answer.answer }}</p>
    <div class="items">
      <button v-for="row in answer.sources" :key="row.id" type="button" @click="emit('open',row.id)">
        <strong>{{ row.title }} <ArrowUpRight :size="14" aria-hidden="true"/></strong>
        <span class="facts">
          <span>{{ person ? person(row.owner) : row.owner || '待分派' }}</span>
          <span>{{ statusLabels[row.status] || row.status }} · {{ row.progress }}%</span>
          <span v-if="row.risks?.length" class="risk">{{ row.risks.map(k=>riskLabels[k] || k).join('、') }}</span>
        </span>
        <span class="ux-caption">{{ row.dueAt ? '截止 '+dateTime(row.dueAt) : '更新 '+dateTime(row.updatedAt) }}</span>
      </button>
    </div>
  </section>
</template>
<style scoped>
.snapshot { margin-block:12px; overflow-wrap:anywhere; min-width:0; }
p { white-space:pre-wrap; line-height:1.65; }
.items { display:grid; grid-template-columns:repeat(auto-fit,minmax(min(100%,250px),1fr)); gap:8px; }
button { display:flex; flex-direction:column; align-items:flex-start; gap:4px; min-width:0;
  background:var(--surface-subtle); border:1px solid #e6edf6; border-radius:10px; color:var(--text-body);
  padding:12px; text-align:left; cursor:pointer; white-space:normal; overflow-wrap:anywhere; }
button:hover,button:focus-visible { background:var(--surface-hover); border-color:#b2d0f0; }
strong { color:#205da6; }
.facts { display:flex; gap:4px 12px; flex-wrap:wrap; }
.risk { color:#a43721; }
</style>
