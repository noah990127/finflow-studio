<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { write } from './api'
import { memberOptions } from './directory'
import { message, toLocal, inScope } from './formSupport'
import { definitionBody, newDefinition, quantity, reportBody, type ObjectiveEdit, type Objectives } from './objectives'
import type { Directory, Project } from './types'

const props = defineProps<{
  edit: ObjectiveEdit; data: Objectives; directory: Directory; path: string; project: Project
}>()
const emit = defineEmits<{ cancel: []; busy: [value: boolean]; saved: []; refresh: [] }>()
// Keep the version and baseline the user saw, even as live project data refreshes.
const { edit } = props
const item = edit.mode === 'create' ? undefined : edit.item
const fields = ref(newDefinition(item))
const report = ref({ actual: '', observedAt: toLocal(new Date().toISOString()), evidence: '' })
const auto = computed(() => fields.value.source === 'ACCEPTED_TASKS')
const choices = computed(() => memberOptions(inScope(props.directory, props.project.unitId, props.project.id)))
const busy = ref(false)
const error = ref('')
const conflict = ref(false)
const stale = computed(() => conflict.value || (edit.mode === 'create'
  ? auto.value && edit.count !== props.data.acceptedCount
  : props.data.items.find(i => i.id === edit.item.id)?.version !== edit.item.version))
const restoring = item?.state === 'ARCHIVED'
const submitLabel = { create: '确认新增', edit: '保存调整', report: '确认更新', archive: restoring ? '确认恢复' : '确认归档' }[edit.mode]
const first = ref<HTMLInputElement>()
let mounted = true
onMounted(() => first.value?.focus())
onBeforeUnmount(() => { mounted = false })

async function save() {
  if (busy.value || stale.value) return
  busy.value = true
  emit('busy', true)
  error.value = ''
  try {
    const tenant = props.directory.tenant.id
    const path = props.path + (item ? '/' + encodeURIComponent(item.id) : '')
    if (edit.mode === 'report') {
      await write(tenant, path + '/reports', reportBody(edit.item, report.value))
    } else if (edit.mode === 'archive') {
      await write(tenant, path + '/archive', { archived: !restoring, version: edit.item.version, confirmed: true })
    } else {
      if (!auto.value && fields.value.reporter && !choices.value.some(c => c.value === fields.value.reporter))
        throw new Error('原填报人已不在此项目中，请重新选择或清除填报人。')
      await write(tenant, path, definitionBody(fields.value, edit.mode === 'create' ? edit.count : null, item))
    }
    if (!mounted) return
    ElMessage.success({ message: '目标已更新', grouping: true })
    emit('saved')
  } catch (e) {
    if (!mounted) return
    error.value = message(e)
    const code = (e as { status?: number }).status
    if (code === 409 || code === 403 || code === 404) {
      conflict.value = true
      emit('refresh')
    }
  } finally {
    busy.value = false
    if (mounted) emit('busy', false)
  }
}
</script>

<template>
  <form class="tf-stack" @submit.prevent="save">
    <div>
      <p class="ux-caption">{{ project.name }}</p>
      <h3 v-if="item" class="ux-section-title">{{ item.name }}</h3>
    </div>
    <fieldset class="tf-grid" :disabled="busy || stale">
      <template v-if="edit.mode === 'archive'">
        <p class="full">{{ restoring ? '恢复后将重新计算目标进展与到期偏差。' : '归档后将停止更新和提醒，历史记录仍可查看。' }}</p>
      </template>
      <template v-else-if="edit.mode === 'report' && item">
        <p class="tf-hint full">{{ item.hasReport ? '当前 ' + quantity(item.actual, item.unit) : '基线 ' + quantity(item.baseline, item.unit) }} · 目标 {{ quantity(item.target, item.unit) }}</p>
        <label class="tf-field"><span>实际值（{{ item.unit }}）</span>
          <input ref="first" v-model="report.actual" inputmode="decimal" autocomplete="off" required />
        </label>
        <label class="tf-field"><span>数据时间</span>
          <input v-model="report.observedAt" type="datetime-local" required />
        </label>
        <label class="tf-field full"><span>数据依据</span>
          <textarea v-model="report.evidence" rows="4" maxlength="1000" required placeholder="填写数据来源、统计口径或报表位置，项目成员可见" />
        </label>
      </template>
      <template v-else>
        <label class="tf-field"><span>目标名称</span>
          <input ref="first" v-model="fields.name" required maxlength="100" placeholder="例如，平均交付时长" />
        </label>
        <label class="tf-field"><span>数据来源</span>
          <select v-model="fields.source" :disabled="!!item">
            <option value="MANUAL">手动填报</option>
            <option value="ACCEPTED_TASKS">自动统计已验收任务数</option>
          </select>
        </label>
        <p v-if="auto" class="tf-hint full">
          建档时已验收 {{ item?.baseline ?? data.acceptedCount }} 项。请填写本项目累计验收的目标总数，后续通过验收时自动更新。仅项目管理者可见。
        </p>
        <template v-else>
          <label class="tf-field"><span>计量单位</span>
            <input v-model="fields.unit" required maxlength="20" :disabled="!!item" placeholder="例如，天、万元、%" />
          </label>
          <label class="tf-field"><span>基线值</span>
            <input v-model="fields.baseline" inputmode="decimal" required :disabled="!!item" placeholder="开始跟踪时的数值" />
          </label>
        </template>
        <label class="tf-field"><span>{{ auto ? '累计目标（项）' : '目标值' }}</span>
          <input v-model="fields.target" :inputmode="auto ? 'numeric' : 'decimal'" required
            :placeholder="auto ? '输入高于基线的整数' : '高于基线为提高，低于为降低'" />
        </label>
        <label class="tf-field"><span>目标日期</span>
          <input v-model="fields.dueAt" type="datetime-local" required />
        </label>
        <label v-if="!auto" class="tf-field full"><span>数据填报人（可选）</span>
          <el-select-v2 :model-value="fields.reporter || undefined" :options="choices" filterable clearable
            :disabled="busy || stale" aria-label="数据填报人" placeholder="默认由管理者填报，也可指定一名项目成员"
            @update:model-value="fields.reporter = $event || ''" />
        </label>
        <p v-if="!auto" class="full ux-caption">项目成员可查看目标与数据依据。建档后无法更改数据来源、计量单位和基线值。</p>
      </template>
    </fieldset>
    <p v-if="stale" class="team-alert" role="alert">{{ error || '目标或基线已变化，请返回列表核对后重试。' }}</p>
    <p v-else-if="error" class="tf-error" role="alert">{{ error }}</p>
    <div class="tf-buttons">
      <button type="button" class="tf-btn" :disabled="busy" @click="emit('cancel')">{{ stale ? '返回列表' : '取消' }}</button>
      <button v-if="!stale" class="tf-btn primary" :disabled="busy">{{ busy ? '正在保存…' : submitLabel }}</button>
    </div>
  </form>
</template>

<style scoped>
fieldset { margin: 0; padding: 0; min-width: 0; border: none; }
.full { grid-column: 1 / -1; }
.tf-field input { box-sizing: border-box; }
.tf-buttons { position: sticky; bottom: 0; padding: 8px 0 4px; background: var(--surface); z-index: 1; }
</style>
