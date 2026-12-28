<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, shallowRef, useId } from 'vue'
import { request } from '../api/client'
import { maxCrewSources, type WorkSource, type TeamReport } from '../domain/agentCrewRun'
import CrewProjectTool from './CrewProjectTool.vue'
import CrewBrowserPermission from './CrewBrowserPermission.vue'
import type { BrowserGrant } from '../domain/crewBrowser'

const props = defineProps<{ root: string; team: boolean; tenantId?: string; suggestBrowser?: boolean; suggestedPage?: string; independent?: boolean; disabled: boolean; deliveryBlock?: string; projectName?: string }>()
const fileId = useId()
const sources = defineModel<WorkSource[]>('sources', { required: true })
const report = defineModel<TeamReport>('report')
const autoSubmit = defineModel<boolean>('autoSubmit')
const browser = defineModel<BrowserGrant | null>('browser')
const choices = shallowRef<WorkSource[]>([])
const loading = ref(false)
const issue = ref('')
const controller = new AbortController()
const unused = computed(() => choices.value.filter(item => !sources.value.some(file => file.id === item.id)))
const mayAdd = computed(() => sources.value.length < maxCrewSources && unused.value.length > 0)

async function load() {
  if (loading.value) return
  loading.value = true
  issue.value = ''
  try {
    const list = await request<WorkSource[]>(props.root + '/sources', { signal: controller.signal })
    if (controller.signal.aborted) return
    choices.value = list
    if (sources.value.some(file => !list.some(item => item.id === file.id && item.version === file.version))) {
      sources.value = []
      autoSubmit.value = false
      issue.value = '所选资料的版本或权限有变化，请重新选择。'
    }
  } catch (error) {
    if (!controller.signal.aborted) issue.value = error instanceof Error ? error.message : '资料读取失败，暂时只能使用任务文字。'
  } finally { loading.value = false }
}
function pick(event: Event) {
  const select = event.target as HTMLSelectElement
  const item = unused.value[Number(select.value)]
  select.value = '-1'
  if (props.disabled || !mayAdd.value || !item) return
  sources.value = [...sources.value, item]
  autoSubmit.value = false
}
function remove(index: number) {
  sources.value = sources.value.filter((_, i) => index !== i)
  autoSubmit.value = false
}
onMounted(load)
onBeforeUnmount(() => controller.abort())
</script>

<template>
  <div class="work-options">
    <p v-if="projectName">从个人项目「{{ projectName }}」选择资料，生成的文件也会保存在这里。</p>
    <ol v-if="sources.length" class="picked" aria-label="本次授权资料">
      <li v-for="(item, index) in sources" :key="item.id">
        <span>资料 {{ index + 1 }} · 第 {{ item.version }} 版 · {{ item.name }}</span>
        <button type="button" :aria-label="'移除资料 ' + (index + 1)" :disabled="disabled" @click="remove(index)">移除</button>
      </li>
    </ol>
    <div v-if="mayAdd || !sources.length" class="choice">
      <label :for="fileId">{{ sources.length ? '添加对照资料' : '授权资料（可选）' }}</label>
      <select :id="fileId" :aria-label="sources.length ? '添加对照资料' : '选择授权资料'" value="-1"
        :disabled="loading || disabled || !mayAdd" @change="pick">
        <option :value="-1" disabled>{{ loading ? '正在读取…' : sources.length ? '再选一份，最多 4 份' : report ? '不读取文件' : '仅用任务文字' }}</option>
        <option v-for="(item, index) in unused" :key="item.id" :value="index">
          {{ item.name }} · 第 {{ item.version }} 版
        </option>
      </select>
    </div>
    <p v-if="issue" role="alert">{{ issue }}
      <button type="button" :disabled="disabled || loading" @click="load">重新读取</button>
    </p>
    <p v-if="sources.length">已选 {{ sources.length }} 份，授权内容会发给模型并可能写入成果。<template v-if="sources.length > 1">请在任务中说明核对重点。每份限 12,000 字，含差额统计共限 24,000 字。</template></p>
    <p v-else-if="!loading && !issue && !choices.length">本项目暂无可用资料，可直接根据任务文字生成。</p>
    <CrewProjectTool v-if="!independent" v-model="report" :root="root" :team="team" :disabled="disabled" @update:model-value="autoSubmit = false"/>
    <CrewBrowserPermission v-model="browser" :tenant-id="tenantId ?? report?.tenantId"
      :disabled="disabled" :suggested="suggestBrowser" :suggested-page="suggestedPage" @update:model-value="autoSubmit = false"/>
    <p v-if="team && deliveryBlock">{{ deliveryBlock }}</p>
    <p v-else-if="team && browser !== undefined">使用本机浏览器时，必须由你确认后再提交团队验收。</p>
    <p v-else-if="team && (report || sources.length > 1)">使用项目统计或多份资料时，请先核对成果，再提交给团队。</p>
    <template v-else-if="team">
      <label class="auto">
        <input v-model="autoSubmit" type="checkbox" aria-label="自动提交验收" :disabled="disabled"/>
        自动提交验收
      </label>
      <p v-if="autoSubmit" class="warn">仅单份文件可自动提交。任务可见者可以下载副本，请确认允许分享。生成多份附件或发现未经核对的金额、百分比时，必须由你手动确认。</p>
      <p v-else>完成后由你逐份核对，确认后才将本次全部成果提交给团队。</p>
    </template>
  </div>
</template>

<style scoped>
.work-options { display: grid; grid-template-columns: minmax(0, 1fr); padding: 12px; gap: 6px; border-radius: 8px; background: var(--surface-subtle); }
.picked { padding: 0; margin: 0; list-style: none; }
.picked li { display: grid; grid-template-columns: minmax(0, 1fr) auto; gap: 8px; align-items: center; overflow-wrap: anywhere; }
.picked span { font-size: var(--font-body); }
.choice, .auto { display: flex; gap: 8px; align-items: center; }
.auto, button { cursor: pointer; min-height: 36px; }
.choice { flex-wrap: wrap; }
.choice label { flex: none; }
select { box-sizing: border-box; width: 100%; min-height: 36px; min-width: 0; max-width: 100%; flex: 1 1 180px; padding: 5px 8px; background: white; border: 1px solid #c2cedd; border-radius: 7px; text-overflow: ellipsis; }
input { margin: 0; width: 16px; height: 16px; }
button { color: #165eb6; border: 0; background: transparent; padding: 0 6px; }
p { margin: 0; }
p[role="alert"] { color: #a53030; }
.warn { color: #834509; }
</style>
