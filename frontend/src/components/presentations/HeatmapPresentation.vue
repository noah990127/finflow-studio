<script setup lang="ts">
import { computed } from 'vue'
import { cellColor, type Matrix } from '../../domain/heatmap'
const props = defineProps<{ matrix: Matrix }>()
const values = computed(() => props.matrix.values.flat().filter((v): v is number => v !== null))
const min = computed(() => values.value.length ? Math.min(...values.value) : 0)
const max = computed(() => values.value.length ? Math.max(...values.value) : 0)
</script>
<template>
  <div class="heatmap">
    <p class="legend">色深表示数值较高 · {{ min }} 至 {{ max }} · 灰色表示缺失或未计算</p>
    <div class="matrix-scroll" tabindex="0" aria-label="热力图数据，可横向滚动">
      <table><thead><tr><th scope="col">分组</th><th v-for="c in matrix.columns" :key="c" scope="col">{{ c }}</th></tr></thead>
      <tbody><tr v-for="(r,i) in matrix.rows" :key="r"><th scope="row">{{ r }}</th><td v-for="(c,j) in matrix.columns" :key="c" :style="{background:cellColor(matrix.values[i]![j]!,min,max)}" :title="`${r} / ${c}：${matrix.values[i]![j] ?? '缺失或未计算'}`">{{ matrix.values[i]![j] === null ? '—' : Number(matrix.values[i]![j]).toLocaleString('zh-CN', {maximumFractionDigits:2}) }}</td></tr></tbody></table>
    </div><p v-if="!matrix.rows.length">暂无可展示的数据</p>
  </div>
</template>
<style scoped>.legend{color:#718096;font-size:12px;margin:0 0 14px}.matrix-scroll{overflow:auto;max-height:600px}table{border-collapse:separate;border-spacing:4px;width:100%;font-size:13px}th{text-align:left;min-width:90px;font-weight:500;color:#44546b;padding:9px}td{text-align:center;padding:13px;border-radius:5px;color:#172b45;min-width:80px}thead th{position:sticky;top:0;background:white}tbody th{position:sticky;left:0;background:white}</style>
