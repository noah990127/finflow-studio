<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { request } from '../api/client'
import { needsBrowserPage } from '../domain/crewBrowser'
import BrowserTaskControls from '../components/BrowserTaskControls.vue'
import { automationChoice, grantCommand, grantedTools, readGrant, readTools, supportsToolGrants,
  type AutomationCommand, type WeTaskSource } from './weTaskInbox'

const props = defineProps<{ source: WeTaskSource; disabled: boolean; inline?: boolean }>()
const emit = defineEmits<{ saving: [active: boolean]; editing: [dirty: boolean]; recheck: [] }>()
const saving = ref(false)
const issue = ref('')
const controller = new AbortController()
onBeforeUnmount(() => {
  controller.abort()
  if (saving.value) emit('saving', false)
  emit('editing', false)
})
const supported = computed(() => supportsToolGrants(props.source))
const saved = computed(() => readGrant(props.source))
const draft = ref(readGrant(props.source))
// A routine poll must preserve unsaved edits. A changed server grant or account must replace them.
watch(() => JSON.stringify([props.source.tenantId, props.source.automatic, props.source.grantRevision, saved.value]), () => {
  draft.value = readGrant(props.source)
})
const needsUrl = computed(() => needsBrowserPage(draft.value.tools))
const dirty = computed(() => {
  const local = grantedTools(draft.value.tools).map(t => t.key)
  return local.join(',') !== saved.value.tools.join(',') ||
    (needsUrl.value && draft.value.browserUrl.trim() !== saved.value.browserUrl)
})
const settings = computed(() => grantCommand(props.source, draft.value))
const change = computed(() => supported.value && !props.source.automatic ? settings.value : automationChoice(props.source))
const label = computed(() => {
  if (dirty.value) return '有未保存的修改'
  const names = grantedTools(saved.value.tools).map(t => t.name)
  return names.length ? names.join('、') : '仅当前工单'
})
watch(dirty, current => emit('editing', current))
async function apply(command?: AutomationCommand) {
  if (!command || command.tenantId !== props.source.tenantId || saving.value || props.disabled) return
  saving.value = true
  emit('saving', true)
  issue.value = ''
  try {
    const result = await request<{ ok: boolean }>('/api/teamops/my-wetask-inbox/automation', {
      method: 'POST', body: JSON.stringify(command), signal: controller.signal,
    })
    if (!result.ok) throw new Error('未能修改自动分配，请核对设置后重试。')
  } catch (e) {
    issue.value = e instanceof Error ? e.message : '未能修改自动分配，请核对设置后重试。'
  } finally {
    saving.value = false
    if (!controller.signal.aborted) {
      emit('saving', false)
      emit('recheck')
    }
  }
}
</script>

<template>
  <section class="scope" role="group" :aria-label="source.tenantName">
    <strong v-if="!inline">{{ source.tenantName }}</strong>
    <details v-if="supported">
      <summary>{{ inline ? '核对本组织资料授权' : '资料授权' }} · {{ label }}</summary>
      <p>仅在任务需要时查询。工作台模型会读取已勾选来源的相关摘录，摘要可能写入成果。成果经你确认后才提交。</p>
      <div class="choices">
        <label v-for="tool in readTools" :key="tool.key" class="tf-check">
          <input v-model="draft.tools" type="checkbox" :value="tool.key" :disabled="disabled"/>
          {{ tool.name }}
        </label>
      </div>
      <p v-if="draft.tools.includes('MINUTES')">仅查你有权查看的已发布纪要。工作台未找到时，可通过已授权的本机 WeLink 助手查询。</p>
      <p v-if="draft.tools.includes('BROWSER')">上方的页面权限只允许读取。操作动态网页、下载、填写、提交或上传需单独授权。</p>
      <BrowserTaskControls v-model="draft" :disabled="disabled"/>
      <p v-if="draft.tools.includes('BROWSER_INTERACT')" class="tf-alert">本授权适用于本组织后续工单，其他人也可能填写操作要求。请只授权工作专用页面。仅用一次时，可在工单中手动委派。</p>
      <p v-if="!source.automatic">点「开启自动分配」时一起授权。未勾选的资料不会自动读取。</p>
    </details>
    <p v-if="!supported && source.tools?.length" class="tf-alert">请刷新待办以核对资料授权。也可以暂停自动分配，撤销全部资料权限。</p>
    <p v-if="source.automatic && dirty" class="tf-alert">修改授权会停止本组织排队和执行中的自动任务，待审核成果会保留。</p>
    <div v-if="!inline || dirty" class="tf-row">
      <button v-if="source.automatic && dirty" type="button" class="tf-btn primary" :disabled="disabled || !settings"
        @click="apply(settings)">{{ saving ? '正在保存…' : '保存授权' }}</button>
      <button v-if="!inline" type="button" class="tf-btn" :class="{ primary: !source.automatic }"
        :disabled="disabled || !change" @click="apply(change)">
        {{ saving ? '正在更新…' : source.automatic ? '暂停自动分配' : '开启自动分配' }}
      </button>
      <button v-if="dirty" type="button" class="tf-link" :disabled="disabled" @click="draft = readGrant(source)">撤销修改</button>
    </div>
    <p v-if="issue" role="alert" class="tf-error">{{ issue }}</p>
  </section>
</template>

<style scoped>
.scope { display: grid; grid-template-columns: minmax(0,1fr); gap: 8px; padding-top: 12px; border-top: 1px solid var(--line); }
.scope :is(strong,summary) { overflow-wrap: anywhere; }
.scope details[open] > :is(p, label, div, details) { margin-top: 8px; }
.scope summary, .scope .tf-check { min-height: 36px; padding-block: 8px; }
.choices { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(185px, 100%),1fr)); column-gap: 8px; }
.scope .tf-check { cursor: pointer; }
.scope :is(button,summary,input):focus-visible { outline: 2px solid var(--el-color-primary); outline-offset: 1px; }
</style>
