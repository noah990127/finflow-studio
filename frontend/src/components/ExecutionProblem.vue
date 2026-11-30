<script setup lang="ts">
import { computed } from 'vue'
import { executionProblem } from '../domain/executionExperience'
const props = defineProps<{ message: string; runId?: string }>()
const emit = defineEmits<{ refresh: []; talk: [] }>()
const problem = computed(() => executionProblem(props.message))
</script>
<template><section class="execution-problem" role="alert"><strong>{{ problem.title }}</strong><p>{{ problem.next }}</p><div><button @click="emit('refresh')">刷新状态</button><button @click="emit('talk')">补充说明</button></div><details><summary>查看原因与执行编号</summary><p>{{ message }}</p><small v-if="runId">执行编号：{{ runId }}</small></details></section></template>
<style scoped>
.execution-problem{margin:12px 0;padding:10px 14px;border-left:2px solid #c99244;background:#fffcf6;color:#68583f;font-size:12px;line-height:1.7;overflow-wrap:anywhere}.execution-problem p{margin:4px 0}.execution-problem button{border:0;background:none;color:#236dcc;font:inherit;cursor:pointer;padding:4px 14px 4px 0}.execution-problem details{margin-top:4px}.execution-problem summary{cursor:pointer;color:#7b8794}
</style>
