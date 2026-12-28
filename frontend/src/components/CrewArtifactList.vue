<script setup lang="ts">
import { onBeforeUnmount, ref, useId, watch } from 'vue'
import { Download, Eye } from 'lucide-vue-next'
import { deliverableContentUrl, renderedOfficePreviewUrl } from '../api/client'
import { artifactPath, type CrewFile } from '../domain/agentCrewRun'

const props = withDefaults(defineProps<{ path: string; files: CrewFile[]; allowArchive?: boolean }>(), { allowArchive: true })
const id = useId()
const selected = ref(-1)
const preview = ref('')
const issue = ref(false)
let pending: AbortController | undefined

function close() {
  pending?.abort()
  if (preview.value) URL.revokeObjectURL(preview.value)
  preview.value = ''
  issue.value = false
  selected.value = -1
}
watch(() => [props.path, ...props.files.map(f => [f.resourceId, f.version, f.checksum])].join('|'), close)
onBeforeUnmount(close)

async function inspect(index: number) {
  if (selected.value === index) return close()
  close()
  const file = props.files[index]
  if (!file?.resourceId) return
  selected.value = index
  const controller = pending = new AbortController()
  const key = encodeURIComponent(file.resourceId)
  const pdf = file.format === 'pdf'
  const url = pdf ? deliverableContentUrl(key) + '?version=' + file.version
    : renderedOfficePreviewUrl('deliverables', key, file.version)
  try {
    const response = await fetch(url, { signal: controller.signal, cache: 'no-store', redirect: 'error', credentials: 'same-origin' })
    const type = response.headers.get('Content-Type')?.split(';')[0]?.trim()
    if (!response.ok || type !== (pdf ? 'application/pdf' : 'text/html')) throw new Error()
    // Office previews are static pages. Keep scripts and remote subresources disabled.
    const content = pdf ? await response.blob() : new Blob([
      `<meta http-equiv="Content-Security-Policy" content="default-src 'none'; img-src data:; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'">`,
      await response.text(),
    ], { type: 'text/html;charset=utf-8' })
    if (!controller.signal.aborted) preview.value = URL.createObjectURL(content)
  } catch {
    if (!controller.signal.aborted) issue.value = true
  }
}
</script>

<template>
  <div v-if="files.length > 1" class="file-actions all">
    <strong>共 {{ files.length }} 份成果</strong>
    <a v-if="allowArchive" :href="path + '/artifacts.zip'" download="工作成果.zip"><Download :size="15"/>下载全部</a>
  </div>
  <ul class="crew-files" aria-label="本次成果文件">
    <li v-for="(file, index) in files" :key="file.resourceId || index">
      <div class="file-row">
        <strong>{{ file.name }} · 第 {{ file.version }} 版</strong>
        <div class="file-actions">
          <button v-if="file.resourceId" type="button" :aria-controls="id + '-' + index"
            :aria-expanded="selected === index" :aria-label="(selected === index ? '收起' : '预览') + ' ' + file.label"
            @click="inspect(index)">
            <Eye :size="15"/>{{ selected === index ? '收起' : '预览' }}
          </button>
          <a :href="artifactPath(path, index, files.length)" :download="file.name" :aria-label="'下载 ' + file.label">
            <Download :size="15"/>下载 {{ file.label }}
          </a>
        </div>
      </div>
      <div :id="id + '-' + index" v-if="selected === index">
        <p v-if="issue" role="alert">暂时无法预览，请下载原文件核对。</p>
        <p v-else-if="!preview" role="status">正在打开 {{ file.label }}…</p>
        <iframe v-else :title="'预览 ' + file.name" :src="preview" referrerpolicy="no-referrer"
          :sandbox="file.format === 'pdf' ? undefined : ''"/>
      </div>
    </li>
  </ul>
</template>

<style scoped>
.crew-files { padding: 0; margin: 0; display: grid; min-width: 0; gap: 8px; list-style: none; }
.crew-files li { min-width: 0; }
.file-row, .file-actions, .file-actions :is(a, button) { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.file-row { justify-content: space-between; }
.file-row strong { min-width: 0; overflow-wrap: anywhere; font-weight: 500; }
.file-actions { gap: 12px; }
.file-actions.all { justify-content: space-between; }
.file-actions :is(a, button) { background: none; border: 0; color: var(--el-color-primary); padding: 0; min-height: 36px; font: inherit; cursor: pointer; }
.file-actions :is(a, button):focus-visible { outline: 2px solid var(--el-color-primary); outline-offset: 2px; }
iframe { display: block; width: 100%; height: min(55dvh, 580px); border: 1px solid var(--line); box-sizing: border-box; }
</style>
