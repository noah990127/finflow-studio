<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { api, type Project, type WorkspaceResource } from '../api/client'
import OfficeEditor from '../components/OfficeEditor.vue'
import { get } from './api'
import { message } from './formSupport'
import { attachmentLabel, eligibleOutputs, type OutputChoice, type PersonalOutput } from './personalEvidence'

const props = defineProps<{
  tenant: string; taskId: string; projectId: string; resources: WorkspaceResource[]; disabled: boolean
}>()
const choice = defineModel<OutputChoice | undefined>()
const projects = shallowRef<Project[]>([])
const source = ref('')
const outputs = shallowRef<PersonalOutput[]>([])
const refreshed = shallowRef<WorkspaceResource[]>()
const editing = ref<PersonalOutput>()
const refreshNeeded = ref(false)
const eligible = computed(() => eligibleOutputs(source.value,
  refreshed.value ?? (source.value === props.projectId ? props.resources : []), outputs.value))
const options = computed(() => eligible.value.map(item => ({
  value: item.resourceId, label: attachmentLabel(item) + ' · ' + item.resourceId.slice(-8),
})))
const selected = computed(() => eligible.value.find(item => item.resourceId === choice.value?.resourceId
  && item.projectId === choice.value.projectId && item.version === choice.value.version && item.checksum === choice.value.checksum))
const error = ref('')
const loading = ref(false)
const hasMore = ref(false)
const query = ref('')
let page = 0, generation = 0
onBeforeUnmount(() => { ++generation })
watch(() => props.resources, () => { if (source.value === props.projectId) refreshed.value = undefined })
watch(selected, value => {
  if (choice.value && !value) {
    choice.value = undefined
    error.value = '原成果版本不可用，请刷新后重新选择。'
  }
})
defineExpose({
  authorized(value:OutputChoice) {
    const item = selected.value
    return !!item && !error.value && choice.value?.consent === true && value.projectId === source.value
      && value.resourceId === item.resourceId && value.version === item.version && value.checksum === item.checksum
  },
})

// Only enumerate projects on an explicit picker open. Never scan the contents
// of other projects or inherit a consent from the previous selection.
async function listProjects() {
  const marker = ++generation
  loading.value = true
  error.value = ''
  try {
    const rows = (await api.listProjects()).filter(p => p.status === 'ACTIVE')
    if (marker !== generation) return
    projects.value = rows
    const id = rows.find(p => p.id === props.projectId)?.id ?? (rows.length === 1 ? rows[0].id : '')
    if (id) return changeProject(id)
  } catch (e) {
    if (marker === generation) error.value = message(e)
  } finally {
    if (marker === generation) loading.value = false
  }
}
function changeProject(id: string) {
  if (!projects.value.some(p => p.id === id)) return
  ++generation
  choice.value = undefined
  refreshed.value = editing.value = undefined
  refreshNeeded.value = hasMore.value = false
  query.value = ''
  outputs.value = []
  source.value = id
  if (id === props.projectId && props.resources.length) void load()
  else void refreshVersions()
}

function edit() {
  const current = selected.value
  if (props.disabled || !current || !['docx','pptx','xlsx'].includes(current.format.toLowerCase())) return
  // Open only the exact personal resource the signer selected in the authorized
  // picker. Never infer an editable resource ID from a shared snapshot.
  editing.value = current
  choice.value = undefined
  refreshNeeded.value = true
}
async function refreshVersions() {
  const marker = ++generation
  choice.value = undefined
  loading.value = true
  error.value = ''
  outputs.value = []
  try {
    const result = await api.getProjectWorkspace(source.value)
    if (marker !== generation) return
    if (result.project.id !== source.value || result.project.status !== 'ACTIVE') throw new Error('个人项目已变化，请重新选择。')
    const internal = new Set(result.internalResourceIds)
    refreshed.value = result.resources.filter(r => !internal.has(r.id))
    await load(query.value)
  } catch(e) {
    if (marker === generation) { loading.value = false; error.value = message(e) }
  }
}
async function load(search = '', number = 1) {
  if (!source.value || (source.value !== props.projectId && !refreshed.value)) return
  const marker = ++generation
  loading.value = true
  error.value = ''
  try {
    if (search.trim().length > 120) throw new Error('搜索词不能超过 120 个字')
    const response = await get<{ items: PersonalOutput[]; hasMore: boolean }>(
      props.tenant, '/tasks/' + encodeURIComponent(props.taskId) + '/outputs',
      { projectId: source.value, page: number, q: search.trim() },
    )
    if (marker !== generation) return
    query.value = search
    page = number
    hasMore.value = response.hasMore
    outputs.value = number === 1 ? response.items : [...outputs.value, ...response.items]
  } catch (e) {
    if (marker === generation) {
      choice.value = undefined
      outputs.value = []
      error.value = message(e)
    }
  } finally { if (marker === generation) loading.value = false }
}
function choose(id: string) {
  const item = eligible.value.find(row => row.resourceId === id)
  if (!item) {
    choice.value = undefined
    return
  }
  const { projectId, resourceId, version, checksum } = item
  choice.value = { projectId, resourceId, version, checksum, consent: false }
}
onMounted(() => { void listProjects() })
</script>

<template>
  <div class="tf-field">
    <label v-if="projects.length>1" class="tf-field">
      <span>成果所在项目</span>
      <select :value="source" aria-label="成果所在项目" :disabled="disabled || !!editing"
        @change="changeProject(($event.target as HTMLSelectElement).value)">
        <option value="" disabled>选择个人项目</option>
        <option v-for="p in projects" :key="p.id" :value="p.id">
          {{ p.name }}{{ projects.some(other => other.id!==p.id && other.name===p.name) ? ' · ' + p.id.slice(-8) : '' }}{{ p.id===projectId?'（当前）':'' }}
        </option>
      </select>
    </label>
    <p v-if="!projects.length && !error" class="tf-meta" role="status">{{loading?'正在核对个人项目…':'暂无个人项目，可改用成果链接。'}}</p>
    <template v-if="source">
    <span>个人成果版本</span>
    <el-select-v2 :key="source" :model-value="choice?.resourceId" :options="options" filterable clearable remote :remote-method="load"
      :loading="loading" :disabled="disabled" aria-label="个人成果版本" placeholder="搜索当前项目中的输出件"
      no-data-text="没有可选的输出件" no-match-text="未找到匹配的成果" loading-text="正在读取…" @change="choose" />
    <div class="tf-row tf-between">
      <span class="tf-meta">支持 PDF、DOCX、XLSX、PPTX、CSV，最多 10 MiB。Excel 仅限不含公式、宏和外链的静态工作簿。</span>
      <button v-if="hasMore" class="tf-link" :disabled="loading || disabled" @click="load(query, page + 1)">加载更多</button>
    </div>
    <small v-if="!loading && !eligible.length && !hasMore && !query && !error" class="tf-meta">当前项目暂无可共享的成果，仍可使用成果链接。</small>
    </template>
    <div v-if="error" class="tf-error tf-row" role="alert">{{ error }}
      <button type="button" class="tf-link" :disabled="loading || disabled" @click="source ? refreshVersions() : listProjects()">刷新</button>
    </div>
    <el-dialog v-if="editing" :model-value="true" append-to-body destroy-on-close width="min(1180px, 96vw)"
      :title="'编辑个人原件 · '+editing.name" :close-on-click-modal="false" :close-on-press-escape="false"
      @close="editing=undefined; refreshVersions()">
      <p>请在编辑器内保存后关闭。再次选定成果并确认共享前，团队看不到本次修改。</p>
      <div style="height:65vh"><OfficeEditor :resource-id="editing.resourceId" kind="deliverables" mode="edit"/></div>
    </el-dialog>
    <p v-if="refreshNeeded && !editing" class="tf-meta" role="status">
      已清除旧版授权。保存可能需要片刻，请确认版本号后再共享。
      <button type="button" class="tf-link" :disabled="disabled || loading" @click="refreshVersions">刷新版本</button>
    </p>
    <template v-if="choice && selected">
      <p class="tf-hint">{{ selected.projectName }} · {{ attachmentLabel(selected) }}</p>
      <button v-if="['docx','xlsx','pptx'].includes(selected.format.toLowerCase())" type="button"
        class="tf-link" :disabled="disabled || loading" @click="edit">编辑我的原件</button>
      <label class="tf-check">
        <input v-model="choice.consent" type="checkbox" aria-label="确认共享此版本" :disabled="disabled" />
        确认共享此版本。有权查看任务的人可下载副本，个人项目中的修改或删除不会影响副本。
      </label>
    </template>
  </div>
</template>
