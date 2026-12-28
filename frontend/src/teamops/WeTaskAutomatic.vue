<script setup lang="ts">
import { computed, onBeforeUnmount, ref } from 'vue'
import { request } from '../api/client'
import AgentCrewEditor from '../components/AgentCrewEditor.vue'
import { automationChoice, type WeTaskSource } from './weTaskInbox'
import './forms.css'

const props = defineProps<{ sources: WeTaskSource[]; loading: boolean }>()
const emit = defineEmits<{ recheck: [] }>()
const available = computed(() => props.sources.filter(s => typeof s.automatic === 'boolean'))
const count = computed(() => available.value[0]?.memberCount || 0)
const enabled = computed(() => available.value.filter(s => s.automatic).length)
const manage = ref(false)
const busy = ref('')
const issue = ref('')
const controller = new AbortController()
onBeforeUnmount(() => controller.abort())

function close() {
  manage.value = false
  emit('recheck')
}
async function toggle(source: WeTaskSource) {
  const command = automationChoice(source)
  if (!command || busy.value || props.loading) return
  busy.value = source.tenantId
  issue.value = ''
  try {
    const result = await request<{ ok: boolean }>('/api/teamops/my-wetask-inbox/automation', {
      method: 'POST', body: JSON.stringify(command), signal: controller.signal,
    })
    if (!result.ok) throw new Error('未能修改自动分配，请核对设置后重试。')
  } catch (e) {
    issue.value = e instanceof Error ? e.message : '未能修改自动分配，请核对设置后重试。'
  } finally {
    busy.value = ''
    if (!controller.signal.aborted) emit('recheck')
  }
}
</script>

<template>
  <details v-if="available.length" class="automatic tf-form ux-surface">
    <summary>AI 自动分配 · {{ !enabled ? '未开启' : enabled === available.length ? '已开启' : enabled + ' 个组织已开启' }}</summary>
    <div class="settings">
      <p>根据当前和新增工单的标题与说明，从你已保存和后续添加的 AI 成员中选人。不读取私人资料。</p>
      <p>仅处理可更新进度并提交的工单。你在每个组织 24 小时内最多匹配 20 张，同时处理 2 张。</p>
      <p>自动同步 WeTask 进度，开工时为 10%，生成 Word 后为 80%。已有进度更高时保留原值。成果由你审核后提交。</p>
      <div class="tf-row tf-between">
        <span>{{ count ? '已保存 ' + count + ' 位 AI 成员' : '请先添加擅长这类工作的 AI 成员。' }}</span>
        <button type="button" class="tf-link" :disabled="!!busy" @click="manage = true">
          {{ count ? '管理 AI 成员' : '添加 AI 成员' }}
        </button>
      </div>
      <div v-for="s in available" :key="s.tenantId" class="tf-row tf-between" role="group" :aria-label="s.tenantName">
        <strong>{{ s.tenantName }}</strong>
        <button type="button" class="tf-btn" :class="{ primary: !s.automatic }"
          :disabled="loading || !!busy || !automationChoice(s)" @click="toggle(s)">
          {{ busy === s.tenantId ? '正在更新…' : s.automatic ? '暂停自动分配' : '开启自动分配' }}
        </button>
      </div>
      <p v-if="enabled">暂停后，排队和执行中的工单转为手动处理。待审核成果和已同步进度会保留。</p>
      <p v-if="issue" role="alert" class="tf-error">{{ issue }}</p>
    </div>
    <Teleport to="body">
      <AgentCrewEditor v-if="manage" manage-only @close="close"/>
    </Teleport>
  </details>
</template>

<style scoped>
.automatic summary { padding-block: 8px; min-height: 36px; }
.automatic[open] summary { margin: 0; }
.settings { display: grid; grid-template-columns: minmax(0,1fr); gap: 8px; padding: 16px; border-radius: 10px; background: var(--surface-subtle); }
.settings .tf-row > * { min-width: 0; }
.automatic :is(button, summary):focus-visible { outline: 2px solid var(--el-color-primary); outline-offset: 1px; }
</style>
