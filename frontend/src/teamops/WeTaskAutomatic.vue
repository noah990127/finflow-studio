<script setup lang="ts">
import { computed, ref } from 'vue'
import AgentCrewEditor from '../components/AgentCrewEditor.vue'
import { type WeTaskSource } from './weTaskInbox'
import WeTaskScope from './WeTaskScope.vue'
import './forms.css'

const props = defineProps<{ sources: WeTaskSource[]; loading: boolean }>()
const emit = defineEmits<{ recheck: [] }>()
const available = computed(() => props.sources.filter(s => s.tenantId !== 'personal' && typeof s.automatic === 'boolean'))
const count = computed(() => available.value[0]?.memberCount || 0)
const enabled = computed(() => available.value.filter(s => s.automatic).length)
const manage = ref(false)
const busy = ref(false)

function close() {
  manage.value = false
  emit('recheck')
}
</script>

<template>
  <details v-if="available.length" class="automatic tf-form ux-surface">
    <summary>AI 自动分配 · {{ !enabled ? '未开启' : enabled === available.length ? '已开启' : enabled + ' 个组织已开启' }}</summary>
    <div class="settings">
      <p>根据当前和新增工单的要求，从你的 AI 成员中选人。按需查询获准的资料，生成 Word、Excel、PPT 或 PDF。</p>
      <p>仅处理可更新进度并提交的工单。你在每个组织 24 小时内最多匹配 20 张，同时处理 2 张。</p>
      <p>自动同步 WeTask 进度，开工时为 10%，生成成果后为 80%。已有进度更高时保留原值。成果由你审核后提交。</p>
      <div class="tf-row tf-between">
        <span>{{ count ? '已保存 ' + count + ' 位 AI 成员' : '请先添加擅长这类工作的 AI 成员。' }}</span>
        <button type="button" class="tf-link" :disabled="busy" @click="manage = true">
          {{ count ? '管理 AI 成员' : '添加 AI 成员' }}
        </button>
      </div>
      <WeTaskScope v-for="s in available" :key="s.tenantId" :source="s" :disabled="loading || busy"
        @saving="busy = $event" @recheck="emit('recheck')"/>
      <p v-if="enabled">暂停后，资料授权会清空，排队和执行中的工单转为手动处理。待审核成果和已同步进度会保留。</p>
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
