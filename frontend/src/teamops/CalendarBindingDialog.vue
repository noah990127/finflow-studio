<script setup lang="ts">
import { computed, onBeforeUnmount, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { write } from './api'
import { calendarCommand, type CalendarEvent, type CalendarKind } from './connectors'
import { message } from './formSupport'
import { dateTime } from './labels'

const props = defineProps<{
  tenant: string; event: CalendarEvent; current?: CalendarEvent
  projects: { value: string; label: string }[]
}>()
const emit = defineEmits<{ close: []; refresh: [] }>()
const kind = ref<CalendarKind>(props.event.binding || 'INSTANCE')
const projectId = ref(props.event.projectId || '')
const removing = ref(false)
const busy = ref(false)
const error = ref('')
const refreshRequired = ref(false)
const editingCurrent = computed(() => props.event.binding === kind.value)
const existing = computed(() => props.projects.find(p => p.value === props.event.projectId)?.label)
const selected = computed(() => props.projects.find(p => p.value === projectId.value))
const valid = computed(() => removing.value ? editingCurrent.value : selected.value && (!editingCurrent.value || projectId.value !== props.event.projectId))
const stale = computed(() => {
  const { current, event } = props
  return refreshRequired.value || !current || current.version !== event.version || current.seriesId !== event.seriesId
    || current.instanceVersion !== event.instanceVersion || current.seriesVersion !== event.seriesVersion
    || current.binding !== event.binding || current.projectId !== event.projectId
})
let mounted = true
onBeforeUnmount(() => { mounted = false })

async function save() {
  if (busy.value || stale.value || !valid.value) return
  busy.value = true
  error.value = ''
  try {
    const body = calendarCommand(props.event, kind.value, removing.value ? '' : projectId.value)
    await write<CalendarEvent>(props.tenant, '/calendar-binding', body)
    if (!mounted) return
    ElMessage.success({ message: removing.value ? '已解除项目关联' : '已关联项目', grouping: true })
    emit('refresh')
  } catch (e) {
    error.value = message(e)
    const code = (e as {status?: number}).status
    refreshRequired.value = !code || [403, 404, 409].includes(code) || code >= 500
  } finally { busy.value = false }
}
</script>

<template>
  <el-dialog :model-value="true" append-to-body width="min(460px, 94vw)" align-center
    :title="removing ? '解除项目关联' : '关联日程与项目'" :show-close="!busy" :close-on-click-modal="false"
    :close-on-press-escape="!busy" :before-close="() => emit('close')">
    <div class="tf-form tf-stack ux-surface binding">
      <div>
        <h3 class="ux-section-title">{{ event.title }}</h3>
        <p class="ux-caption">{{ dateTime(event.startsAt) }}</p>
      </div>
      <p v-if="stale" class="tf-alert" role="alert">{{ error || '日程或项目关联已变更，请刷新日程后再核对。' }}</p>
      <template v-else-if="removing">
        <p>确认解除{{ kind === 'SERIES' ? '整个周期' : '本次日程' }}与{{ existing ? '「' + existing + '」' : '原项目' }}的关联吗？</p>
        <p v-if="event.seriesId" class="binding-note">{{ kind === 'SERIES' ? '已单独关联的日程不受影响。' : '若整个周期已关联项目，本次日程将改用周期设置。' }}</p>
      </template>
      <template v-else>
        <div v-if="event.seriesId && projects.length" class="tf-row scope" role="radiogroup" aria-label="关联范围">
          <label class="tf-check"><input v-model="kind" name="calendar-scope" type="radio" value="INSTANCE" :disabled="busy" />仅本次</label>
          <label class="tf-check"><input v-model="kind" name="calendar-scope" type="radio" value="SERIES" :disabled="busy" />整个周期</label>
        </div>
        <div v-if="projects.length" class="tf-field"><span>关联项目</span>
          <el-select-v2 :model-value="selected?.value" :options="projects" filterable :disabled="busy"
            aria-label="日程关联项目" placeholder="选择你管理的项目" no-match-text="未找到项目"
            @update:model-value="projectId = $event" />
        </div>
        <p v-if="event.binding && !existing" class="tf-alert">当前关联的项目不可见，仍可解除关联。</p>
        <p class="binding-note"><template v-if="event.seriesId">单次设置优先于周期设置。<template
          v-if="kind === 'SERIES' && event.binding === 'INSTANCE'">本次日程将保留原来的单次设置。</template></template>关联项目不会开启会后自动派单。</p>
      </template>
      <p v-if="!stale && error" role="alert" class="tf-error">{{ error }}</p>
    </div>
    <template #footer>
      <div class="tf-form tf-buttons ux-surface binding-buttons">
        <button v-if="editingCurrent && !removing && !stale" class="tf-link danger remove" :disabled="busy"
          @click="removing = true; error = ''">解除关联</button>
        <button class="tf-btn" :disabled="busy" @click="emit('close')">取消</button>
        <button v-if="stale" class="tf-btn" @click="emit('refresh')">刷新日程</button>
        <button v-else-if="projects.length || removing" class="tf-btn" :class="removing ? 'danger' : 'primary'"
          :disabled="busy || !valid" @click="save">{{ busy ? '保存中…' : removing ? '确认解除' : '确认关联' }}</button>
      </div>
    </template>
  </el-dialog>
</template>

<style scoped>
.binding { max-height: 60dvh; overflow: auto; padding: 3px; }
.binding, .binding :is(.tf-field, .tf-check, .tf-alert, .tf-error) { font-size: var(--font-body); line-height: 1.5; }
.binding-note { color: var(--text-muted); }
.binding-buttons :is(.tf-btn, .tf-link) { font-size: var(--font-control); min-height: 36px; line-height: 1.5; }
.scope { gap: 20px; }
.scope .tf-check { min-height: 36px; }
.remove { margin-right: auto; }
</style>
