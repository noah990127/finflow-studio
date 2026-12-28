<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { get, write } from './api'
import { type MeetingRule, ruleCommand } from './connectors'
import { defaultScope, message } from './formSupport'
import type { MeetingSummary } from './meetingApi'
import type { Directory, Project } from './types'
import ScopeFields from './ScopeFields.vue'
import { useAutomaticWeTask } from './useWeTaskWorkspace'

const props = defineProps<{ directory: Directory; actor: string; current?: MeetingSummary; project?: Project }>()
const emit = defineEmits<{ close: [] }>()
const tenant = props.directory.tenant.id
const initial = props.project ? { unitId: props.project.unitId, projectId: props.project.id }
  : props.current?.canEdit ? props.current : defaultScope(props.directory, props.actor)
const unitId = ref(initial.unitId)
const projectId = ref(initial.projectId)
const automatic = useAutomaticWeTask(tenant, () => projectId.value)
const stored = ref<MeetingRule>()
const form = ref<MeetingRule>()
const failure = ref('')
const busy = ref(false)
const retry = ref(0)
const dirty = computed(() => form.value && stored.value && (form.value.enabled !== stored.value.enabled
  || (form.value.enabled && (form.value.days !== stored.value.days || form.value.criteria.trim() !== stored.value.criteria))))
let mounted = true
onBeforeUnmount(() => { mounted = false })

// A rule is per host and exact scope. Never reuse another scope's defaults or version.
watch([unitId, projectId, retry], async ([unitId, projectId], _, invalidate) => {
  let active = true
  invalidate(() => { active = false })
  stored.value = form.value = undefined
  failure.value = ''
  try {
    const rule = await get<MeetingRule>(tenant, '/meeting-rule', { unitId, projectId })
    if (!active) return
    stored.value = rule
    form.value = { ...rule }
  } catch (e) {
    if (active) failure.value = message(e)
  }
}, { immediate: true })

async function save() {
  if (busy.value || !form.value || !stored.value || !dirty.value) return
  busy.value = true
  failure.value = ''
  try {
    const input = form.value.enabled ? form.value : { ...stored.value, enabled: false }
    const body = ruleCommand(unitId.value, projectId.value, input)
    const rule = await write<MeetingRule>(tenant, '/meeting-rule', body)
    if (!mounted) return
    ElMessage.success(rule.enabled ? '已保存会后自动派单规则' : '已停用此范围的自动派单')
    emit('close')
  } catch (e) {
    failure.value = message(e)
    const status = (e as {status?: number}).status
    if (status === 403) failure.value = '请联系管理员核对管理权限和你的 WeLink 工号映射。'
    if (status === 403 || status === 409) form.value = undefined
  } finally { busy.value = false }
}
</script>

<template>
  <el-dialog :model-value="true" append-to-body title="会后自动派单" width="min(550px, 94vw)" align-center
    :close-on-click-modal="false" :show-close="!busy" :close-on-press-escape="!busy" :before-close="() => emit('close')">
    <div class="ux-surface tf-form tf-stack rule-fields">
      <ScopeFields :fixed="!!project" v-model:unit-id="unitId" v-model:project-id="projectId" :directory="directory" :disabled="busy" />
      <p class="tf-meta">仅适用于你主持、归属与上方选择完全一致的后续 WeLink 会议。下级部门和其他项目需单独设置。</p>
      <template v-if="form">
        <label class="tf-check">
          <input v-model="form.enabled" type="checkbox" :disabled="busy" /><strong>启用会后自动派单</strong>
        </label>
        <p class="tf-hint">你说“张三跟进预算复核”，系统核实是你发言且能唯一匹配到范围内的参会人张三后，任务会进入张三的个人待办，由你验收。其他建议留待核对。任务会附上对应的发言片段。完整纪要仍为私人草稿，不发送邮件。</p>
        <p v-if="projectId" class="tf-meta">你在项目连接中另行授权的参会人也可交办，仍由你验收。</p>
        <template v-if="form.enabled">
          <p v-if="automatic" class="tf-hint">派发后将在 WeTask 自动建单。会议原文只在工作台内查看。</p>
          <label class="tf-field"><span>默认期限（自然日）</span>
            <input v-model.number="form.days" type="number" min="1" max="30" :disabled="busy" aria-label="默认期限（自然日）" />
            未指定期限时，从会议当天起算，按会议当地时间 18:00 截止。
          </label>
          <label class="tf-field"><span>默认验收标准</span>
            <textarea v-model="form.criteria" maxlength="240" rows="2" :disabled="busy" placeholder="会议中未约定验收标准时使用" />
          </label>
        </template>
        <p v-else-if="stored?.enabled" class="tf-alert">停用后，已派出的任务保留。</p>
      </template>
      <p v-else-if="!failure" role="status" class="tf-meta">正在读取此范围的设置…</p>
    </div>
    <template #footer>
      <div class="ux-surface tf-form tf-stack">
        <p v-if="failure" role="alert" class="tf-error">{{ failure }}</p>
        <div class="tf-buttons">
          <button class="tf-btn" :disabled="busy" @click="emit('close')">取消</button>
          <button v-if="!form && failure" class="tf-btn" @click="retry++">重新读取</button>
          <button v-else class="tf-btn primary" :disabled="!dirty || busy" @click="save">
            {{ busy ? '保存中…' : !stored?.enabled ? '确认启用' : form?.enabled ? '保存更改' : '确认停用' }}
          </button>
        </div>
      </div>
    </template>
  </el-dialog>
</template>

<style scoped>
.rule-fields { max-height: 62dvh; overflow: auto; overscroll-behavior: contain; padding: 3px; gap: 12px; }
</style>
