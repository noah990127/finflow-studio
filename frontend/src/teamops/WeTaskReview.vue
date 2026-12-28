<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref, shallowRef } from 'vue'
import { Download } from 'lucide-vue-next'
import { request } from '../api/client'
import { crewFile, compareFigures, figureSummary, type CrewRun } from '../domain/agentCrewRun'
import type { WeTaskItem } from './weTaskInbox'
import { automaticReview, type WorkArtifact } from './weTaskWork'

// The parent keys this preview by work item version, session and run.
const props = defineProps<{ item: WeTaskItem; disabled: boolean; canSubmit: boolean }>()
const emit = defineEmits<{ approve: [file: WorkArtifact]; attach: [file: WorkArtifact]; recheck: [] }>()
const result = shallowRef<ReturnType<typeof automaticReview>>()
const formatLabel = ref('')
const log = shallowRef<string[]>([])
const figures = shallowRef<ReturnType<typeof compareFigures>>()
const issue = ref('')
const { sessionId, runId } = props.item.automation ?? {}
const path = '/api/assistant/sessions/' + encodeURIComponent(sessionId ?? '') + '/crew-runs/' + encodeURIComponent(runId ?? '')
const controller = new AbortController()
async function read() {
  issue.value = ''
  try {
    if (!sessionId || !runId) throw new Error('缺少协作记录，请刷新工单。')
    const run = await request<CrewRun>(path, { signal: controller.signal, cache: 'no-store' })
    if (controller.signal.aborted) return
    const review = automaticReview(props.item, run)
    const artifact = crewFile(run.work?.output)
    if (!review || !artifact) throw new Error('这份成果已变更或尚未完成，请刷新工单重新核对。')
    result.value = review
    formatLabel.value = artifact.label
    log.value = run.work?.log ?? []
    figures.value = compareFigures([props.item.title, props.item.description].join('\n'), review.text)
  } catch (e) {
    if (controller.signal.aborted) return
    issue.value = e instanceof Error ? e.message : '无法获取成果，请稍后重试。'
    if ([401, 403, 404, 409].includes((e as { status?: number }).status ?? 0)) emit('recheck')
  }
}
onMounted(read)
onBeforeUnmount(() => controller.abort())
</script>

<template>
  <section class="tf-card tf-stack preview" aria-label="审核 AI 成果">
    <p v-if="issue" role="alert" class="tf-error">{{ issue }}
      <button type="button" class="tf-link" @click="read(); emit('recheck')">重试</button>
    </p>
    <p v-else-if="!result" role="status">正在读取这份成果…</p>
    <template v-else>
      <div class="tf-row tf-between">
        <strong>{{ result.file.name }} · 第 {{ result.file.version }} 版</strong>
        <a class="tf-link" :href="path + '/artifact'" :download="result.file.name"><Download :size="16"/>下载 {{ formatLabel }}</a>
      </div>
      <details v-if="log.length">
        <summary>查看执行记录</summary>
        <ol><li v-for="(step, index) in log" :key="index">{{ step }}</li></ol>
      </details>
      <p class="ux-caption">以下为生成文件所用的文字。请下载 {{ formatLabel }} 核对原文件的内容和排版。</p>
      <p class="tf-pre report" tabindex="0">{{ result.text }}</p>
      <div v-if="figures && (figures.added.length || figures.omitted.length)" class="tf-alert">
        <p v-if="figures.added.length">结果新增了 {{ figureSummary(figures.added) }}，请核对依据。</p>
        <p v-if="figures.omitted.length">工单中的 {{ figureSummary(figures.omitted) }} 未在结果中列出，请确认是否需要补充。</p>
      </div>
      <template v-if="canSubmit">
        <p>确认后，工单可见者可在 WeTask 查看这个版本的 {{ formatLabel }} 文件。</p>
        <div class="tf-row">
          <button type="button" class="tf-btn primary" :disabled="disabled" @click="emit('approve', result.file)">确认提交到 WeTask</button>
          <button type="button" class="tf-link" :disabled="disabled" @click="emit('attach', result.file)">先添加说明</button>
        </div>
      </template>
      <p v-else class="tf-alert" role="status">当前工单暂无提交权限，可下载成果留存。</p>
    </template>
  </section>
</template>

<style scoped>
.preview { gap: 10px; }
.preview strong { min-width: 0; }
.report { max-height: min(45dvh, 420px); overflow: auto; overscroll-behavior: contain; }
.preview summary { min-height: 36px; padding-block: 8px; }
.preview ol { padding-left: 20px; max-height: 25dvh; overflow: auto; }
.preview :is(button, a, summary, .report):focus-visible { outline: 2px solid var(--el-color-primary); outline-offset: 2px; }
</style>
