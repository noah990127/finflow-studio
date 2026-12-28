<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import type { WorkspaceResource } from '../api/client'
import { get } from './api'
import { message } from './formSupport'
import { attachmentLabel, eligibleOutputs, type OutputChoice, type PersonalOutput } from './personalEvidence'

const props = defineProps<{
  tenant: string; taskId: string; projectId: string; resources: WorkspaceResource[]; disabled: boolean
}>()
const choice = defineModel<OutputChoice | undefined>()
const outputs = shallowRef<PersonalOutput[]>([])
const eligible = computed(() => eligibleOutputs(props.projectId, props.resources, outputs.value))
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
watch(selected, value => {
  if (choice.value && !value) {
    choice.value = undefined
    error.value = '原成果版本不可用，请刷新后重新选择。'
  }
})

async function load(search = '', number = 1) {
  const marker = ++generation
  loading.value = true
  error.value = ''
  try {
    if (search.trim().length > 120) throw new Error('搜索词不能超过 120 个字')
    const response = await get<{ items: PersonalOutput[]; hasMore: boolean }>(
      props.tenant, '/tasks/' + encodeURIComponent(props.taskId) + '/outputs',
      { projectId: props.projectId, page: number, q: search.trim() },
    )
    if (marker !== generation) return
    query.value = search
    page = number
    hasMore.value = response.hasMore
    outputs.value = number === 1 ? response.items : [...outputs.value, ...response.items]
  } catch (e) {
    if (marker === generation) error.value = message(e)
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
onMounted(() => { void load() })
</script>

<template>
  <div class="tf-field">
    <span>个人成果版本</span>
    <el-select-v2 :model-value="choice?.resourceId" :options="options" filterable clearable remote :remote-method="load"
      :loading="loading" :disabled="disabled" aria-label="个人成果版本" placeholder="搜索当前项目中的输出件"
      no-data-text="没有可选的输出件" no-match-text="未找到匹配的成果" loading-text="正在读取…" @change="choose" />
    <div class="tf-row tf-between">
      <span class="tf-meta">支持 PDF、DOCX、XLSX、PPTX、CSV，最多 10 MiB。Excel 仅限不含公式、宏和外链的静态工作簿。</span>
      <button v-if="hasMore" class="tf-link" :disabled="loading || disabled" @click="load(query, page + 1)">加载更多</button>
    </div>
    <small v-if="!loading && !eligible.length && !hasMore && !query && !error" class="tf-meta">当前项目暂无可共享的成果，仍可使用成果链接。</small>
    <div v-if="error" class="tf-error tf-row" role="alert">{{ error }}
      <button class="tf-link" :disabled="loading || disabled" @click="load()">刷新</button>
    </div>
    <template v-if="choice && selected">
      <p class="tf-hint">{{ selected.projectName }} · {{ attachmentLabel(selected) }}</p>
      <label class="tf-check">
        <input v-model="choice.consent" type="checkbox" aria-label="确认共享此版本" :disabled="disabled" />
        确认共享此版本。有权查看任务的人可下载副本，个人项目中的修改或删除不会影响副本。
      </label>
    </template>
  </div>
</template>
