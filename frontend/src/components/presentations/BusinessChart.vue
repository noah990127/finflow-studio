<script setup lang="ts">
import { ref, watch, nextTick, onBeforeUnmount } from 'vue'
import * as echarts from 'echarts'
const props = defineProps<{ option: Record<string, unknown> }>()
const host = ref<HTMLElement>(); let chart: echarts.ECharts | undefined, observer: ResizeObserver | undefined
watch(() => props.option, async () => { await nextTick(); if (!host.value) return; if (!chart) { chart = echarts.init(host.value); observer = new ResizeObserver(() => chart?.resize()); observer.observe(host.value) } chart.setOption(props.option, true) }, {immediate:true,deep:true})
onBeforeUnmount(() => { observer?.disconnect(); chart?.dispose() })
</script>
<template><div ref="host" class="business-chart" role="img" aria-label="业务数据图表"/></template>
<style scoped>.business-chart{width:100%;height:420px;min-width:0}</style>
