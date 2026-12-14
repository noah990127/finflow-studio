<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { MessageSquare, ArrowUpRight, RefreshCw, Download } from 'lucide-vue-next'
import type { AgentWork, FixedWorkState, WorkspaceResource, CitationSource } from '../api/client'
import { workResults, resultTableView } from '../domain/workResults'
import { isNativeDocument } from '../domain/nativeDocument'
import { workSharing } from '../api/workSharing'
import ResourceWorkbench from './ResourceWorkbench.vue'
import NativeDocument from './NativeDocument.vue'
import PresentationView from './presentations/PresentationView.vue'

const props = defineProps<{ work: AgentWork; state?: FixedWorkState | null; resources: WorkspaceResource[]; shareId?: string; stageId?: string }>()
const emit = defineEmits<{ talk: []; openResource: [id: string]; resourcesChanged: []; openSource: [citation: CitationSource]; manageData: []; useAsInput: [resource: WorkspaceResource]; deleteResource: [resource: WorkspaceResource] }>()
const selectedKey = ref(''), selectedRun = ref('')
const results = computed(() => workResults(props.work, props.state, props.stageId))
const result = computed(() => results.value.find(r => r.key === selectedKey.value) ?? results.value[0])
const version = computed(() => selectedRun.value ? result.value?.versions.find(v => v.runId === selectedRun.value) : result.value?.versions[0])
const resource = computed(() => props.resources.find(r => r.id === version.value?.ref.resourceId))
const historical = computed(() => Boolean(selectedRun.value))
const exactVersion = computed(() => historical.value || result.value?.scope === 'PER_RUN')
const stale = computed(() => resource.value && version.value && version.value.ref.version !== resource.value.currentVersion)
const tableView = computed(() => resultTableView(props.state, result.value?.key))
const busy = computed(() => ['RUNNING', 'QUEUED', 'WAITING_INPUT', 'CANCEL_REQUESTED'].includes(props.state?.runs[0]?.status ?? '') || ['RUNNING', 'QUEUED', 'WAITING_CONFIRMATION', 'CANCEL_REQUESTED'].includes(props.work.status))
watch([() => props.work.sessionId, () => props.stageId], () => { selectedKey.value = ''; selectedRun.value = '' })
function select(key: string) { selectedKey.value = key; selectedRun.value = '' }
function name(item: typeof results.value[number]) { return item.title || props.resources.find(r => r.id === item.versions[0]?.ref.resourceId)?.name || '工作成果' }
const download = computed(() => {
  if (!resource.value || !version.value) return ''
  const number = exactVersion.value ? version.value.ref.version : resource.value.currentVersion
  if (props.shareId) return workSharing.download(props.shareId, resource.value.id, number)
  const kind = resource.value.resourceType === 'DELIVERABLE' ? 'deliverables' : resource.value.resourceType === 'DATASET' ? 'extract-jobs' : 'files'
  return `/api/${kind}/${resource.value.id}/download?version=${number}`
})
</script>

<template>
  <section class="work-results" aria-label="工作成果">
    <header class="work-results-toolbar">
      <select v-if="results.length > 1" :value="result?.key" aria-label="选择成果" @change="select(($event.target as HTMLSelectElement).value)"><option v-for="item in results" :key="item.key" :value="item.key">{{ name(item) }}</option></select>
      <strong v-else>{{ result ? name(result) : '工作成果' }}</strong>
      <span v-if="busy" class="result-progress" role="status">正在处理</span>
      <div class="work-result-actions">
        <select v-if="result && result.versions.length > 1" v-model="selectedRun" aria-label="成果历史"><option value="">{{ result.scope === 'CURRENT' ? '当前成果' : '最近产物' }}</option><option v-for="item in result.versions" :key="item.runId" :value="item.runId">{{ new Date(item.createdAt).toLocaleString('zh-CN', { month: 'numeric', day: 'numeric', hour: '2-digit', minute: '2-digit' }) }} · v{{ item.ref.version }}</option></select>
        <button v-if="!stageId" title="向 Agent 提问或提出修改" aria-label="向 Agent 提问或提出修改" @click="emit('talk')"><MessageSquare :size="16"/></button>
        <a v-if="resource && download" :href="download" title="下载成果" aria-label="下载成果"><Download :size="16"/></a>
        <button v-if="resource && !(exactVersion && (stale || historical))" title="展开成果" aria-label="展开成果" @click="emit('openResource', resource.id)"><ArrowUpRight :size="16"/></button>
      </div>
    </header>
    <p v-if="version" class="result-note">{{ version.status === 'PARTIAL' ? '中间成果 · 尚未通过完整执行验证' : '执行成果' }} · 第 {{ exactVersion ? version.ref.version : resource?.currentVersion || version.ref.version }} 版 · {{ new Date(version.createdAt).toLocaleString() }}<span v-if="state?.runs[0] && version.runId !== state.runs[0].id"> · 来自此前执行</span></p>
    <p v-if="busy && version" class="result-note">已保存的成果可以查看，本轮产生新成果后更新。</p>
    <template v-if="version && resource">
      <p v-if="historical" class="result-note">历史执行快照 · 第 {{ version.ref.version }} 版</p>
      <p v-else-if="stale" class="result-note">{{ exactVersion ? `成果已有更新，当前展示执行时的第 ${version.ref.version} 版。` : `当前第 ${resource.currentVersion} 版，最近执行记录为第 ${version.ref.version} 版。` }}</p>
      <template v-if="exactVersion && (stale || historical)">
        <NativeDocument v-if="isNativeDocument(resource.name, resource.mediaType)" :key="`${resource.id}-${version.ref.version}`" :share-id="shareId" :resource-id="resource.id" :requested-version="version.ref.version" :kind="resource.resourceType === 'DELIVERABLE' ? 'deliverables' : 'files'"/>
        <PresentationView v-else-if="/\.(view\.json|md|markdown|mmd|mermaid|html)$/i.test(resource.name)" :url="download" :name="resource.name"/>
        <ResourceWorkbench v-else-if="/\.(docx?|xlsx?|xlsm|pptx?|odt|ods|odp|rtf)$/i.test(resource.name) || /^(docx?|xlsx?|xlsm|pptx?|odt|ods|odp|rtf)$/i.test(resource.mediaType)" compact :key="`${resource.id}-snapshot-${version.ref.version}`" :resource="resource" :requested-version="version.ref.version" :share-id="shareId" :table-view="tableView"/>
        <div v-else class="result-empty"><p>此文件类型暂不支持历史版本预览。</p><a :href="download"><Download :size="16"/>下载该版本</a></div>
      </template>
      <ResourceWorkbench v-else compact :key="`${resource.id}-${resource.currentVersion}-${result?.key}`" :resource="resource" :share-id="shareId" :table-view="tableView" @open-source="emit('openSource', $event)" @resources-changed="emit('resourcesChanged')" @manage-data="emit('manageData')" @use-as-input="emit('useAsInput', $event)" @delete-resource="emit('deleteResource', $event)"/>
    </template>
    <div v-else-if="version" class="result-empty"><p>成果资料暂不可用</p><button @click="emit('resourcesChanged')"><RefreshCw :size="15"/>重新加载</button></div>
    <div v-else-if="historical" class="result-empty"><p>这次历史执行已不在当前记录中。</p><button @click="selectedRun = ''">返回当前成果</button></div>
    <div v-else class="result-empty"><p>{{ busy ? '正在处理，成果将在完成后展示。' : '还没有已完成的成果' }}</p><button @click="emit('talk')"><MessageSquare :size="16"/>与 Agent 对话</button></div>
  </section>
</template>

<style scoped>
.work-results{container:work-results / inline-size;min-width:0;display:flex;flex-direction:column;min-height:320px}
.work-results-toolbar{display:flex;align-items:center;gap:10px;min-height:44px;padding:8px 0;box-sizing:border-box;border-bottom:1px solid #e4eaf0;flex-wrap:wrap}
.work-results-toolbar>strong{font-size:var(--font-body);font-weight:500;line-height:1.5;overflow-wrap:anywhere;min-width:0;flex:1}
.work-results-toolbar select{font:inherit;font-size:var(--font-control);line-height:1.5;height:36px;box-sizing:border-box;border:0;background:transparent;color:#52657a;max-width:100%;min-width:0;text-overflow:ellipsis;padding:6px 0}
.work-results-toolbar>select{flex:1;width:0;min-width:100px}
.work-result-actions{display:flex;align-items:center;gap:6px;margin-left:auto;min-width:0}
.work-result-actions select{max-width:160px}
.work-results button,.result-empty a{display:inline-flex;align-items:center;justify-content:center;gap:6px;border:0;background:transparent;color:#526b87;font:inherit;font-size:13px;cursor:pointer}
.work-result-actions button,.work-result-actions a{display:inline-flex;align-items:center;justify-content:center;width:36px;height:36px;flex-shrink:0;border-radius:4px;color:#526b87}
.work-result-actions button:hover{background:#f0f4f8;color:#236dcc}
.result-note{margin:8px 0;color:#748296;font-size:12px;line-height:1.6}
.result-empty{padding:64px 16px;text-align:center;color:#8190a2;font-size:13px}
.result-progress{font-size:12px;color:#236dcc;white-space:nowrap}
.work-results :deep(.resource-workbench){min-height:0;background:#fff}
/* Inline results live in a scrolling page. Give editable panes a real block
   size; the editor's flexing textarea cannot supply an intrinsic height. */
.work-results :deep(.native-document) { flex: none; }
.work-results :deep(.native-document[data-mode=read] .native-body) {
  flex: none;
  max-block-size: 65dvh;
}
.work-results :deep(.native-document:is([data-mode=edit], [data-mode=split]) .native-body) {
  flex: none;
  block-size: clamp(16rem, 52dvh, 46rem);
}
@container work-results (max-width: 330px) {
  .work-results-toolbar { row-gap: 4px; }
  .work-results-toolbar > strong, .work-results-toolbar > select { flex-basis: 100%; }
  .work-result-actions { max-width: 100%; }
}
</style>

<style scoped>
.work-results :deep(.office-editor-wrap){height:680px;min-height:520px;flex:none}
.work-results :deep(.office-editor-host){height:100%;min-height:520px}
@media(max-width:600px){.work-results :deep(.office-editor-wrap){height:560px}}
</style>
