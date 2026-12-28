<script setup lang="ts">
import { onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { ListChecks } from 'lucide-vue-next'
import { get, write } from './api'
import { message } from './formSupport'
import type { Project } from './types'
import { selectWeTask, type WeTaskBinding } from './projectConnections'
import { useAutomaticWeTask } from './useWeTaskWorkspace'

const props = defineProps<{ tenant: string; project: Project; revision: number }>()
const emit = defineEmits<{ tasks: []; changed: [] }>()
const path = '/projects/' + encodeURIComponent(props.project.id) + '/wetask-binding'
const state = shallowRef<WeTaskBinding>()
const automatic = useAutomaticWeTask(props.tenant, () => state.value?.projectKey ? props.project.id : '')
const editing = ref(false)
const removing = ref(false)
const busy = ref(false)
const selected = ref('')
const error = ref('')
const receipt = ref('')
let generation = 0
onBeforeUnmount(() => { generation++ })

function reset() {
  editing.value = removing.value = false
  selected.value = receipt.value = ''
}
async function load() {
  if (busy.value) return
  const request = ++generation
  error.value = ''
  try {
    const current = await get<WeTaskBinding>(props.tenant, path)
    if (request !== generation) return
    if (state.value && JSON.stringify(state.value) !== JSON.stringify(current)) reset()
    state.value = current
  } catch (e) {
    if (request !== generation) return
    reset()
    state.value = undefined
    error.value = message(e)
  }
}
watch(() => props.revision, load, { immediate: true })

async function confirm() {
  if (!state.value || busy.value || (!removing.value && !selected.value)) return
  const request = ++generation
  busy.value = true
  error.value = ''
  try {
    const command = selectWeTask(state.value, removing.value ? '' : selected.value)
    const result = await write<WeTaskBinding>(props.tenant, path, command)
    if (request !== generation) return
    state.value = result
    reset()
    emit('changed')
    receipt.value = result.projectKey ? '已绑定 WeTask 项目' : '已解除 WeTask 项目绑定'
  } catch (e) {
    if (request !== generation) return
    reset()
    state.value = undefined
    error.value = message(e)
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <section class="tf-stack" aria-label="WeTask 项目">
    <div class="tf-row tf-between">
      <h3 class="tf-row ux-section-title"><ListChecks :size="17"/>WeTask 项目</h3>
      <button v-if="state?.editable && !editing && !removing && state.options.some(o => o.projectKey !== state?.projectKey)"
        class="tf-link" @click="editing = true">{{ state.source === 'SELECTED' ? '更换项目' : '选择 WeTask 项目' }}</button>
    </div>
    <p v-if="error" role="alert" class="tf-error">{{ error }} <button class="tf-link" @click="load">重新读取</button></p>
    <p v-else-if="!state" role="status">正在核对 WeTask 授权…</p>
    <template v-else>
      <p v-if="receipt && !editing && !removing" class="tf-meta" role="status">{{ receipt }}</p>
      <div v-if="state.projectKey" class="tf-row tf-between">
        <strong>{{ state.projectName }}<span v-if="state.projectName"> · </span>{{ state.projectKey }}</strong>
        <button class="tf-link" @click="emit('tasks')">查看项目任务</button>
      </div>
      <p v-if="state.reason" class="tf-meta">{{ state.reason }}</p>
      <p v-else-if="automatic" class="tf-meta">派发给负责人的正式任务会自动在 WeTask 建单。草稿和待分派任务暂不建单。</p>
      <p v-else-if="automatic === undefined" class="tf-meta">任务详情中可查看 WeTask 建单状态。</p>
      <p v-else class="tf-meta">{{ state.projectKey ? '在任务详情发布或关联工单，收到进度后自动更新项目。' : '选择管理员授权的目标项目，后续任务发布时会带上该项目。' }}</p>
      <form v-if="editing || removing" class="tf-card tf-stack" @submit.prevent="confirm">
        <template v-if="editing">
          <div class="tf-field"><span>将「{{ project.name }}」绑定至</span>
            <el-select-v2 v-model="selected" aria-label="选择 WeTask 项目" filterable placeholder="搜索项目名称或编号"
              :disabled="busy" no-match-text="没有匹配的授权项目" :options="state.options.filter(o => o.projectKey !== state?.projectKey)
                .map(o => ({ label: o.projectName + ' · ' + o.projectKey, value: o.projectKey }))"/>
          </div>
          <p v-if="selected" class="tf-meta">目标编号 {{ selected }}。绑定对本项目全员生效，不会批量发布任务。</p>
        </template>
        <p v-else>确认解除「{{ project.name }}」与 WeTask 的绑定？后续任务将不能发布到该项目，历史工单保留。</p>
        <div class="tf-buttons">
          <button type="button" class="tf-btn" :disabled="busy" @click="reset">取消</button>
          <button type="submit" class="tf-btn" :class="removing ? 'danger' : 'primary'" :disabled="busy || (!removing && !selected)">
            {{ busy ? '正在保存…' : removing ? '确认解除' : '确认绑定' }}
          </button>
        </div>
      </form>
      <div v-else-if="state.editable && state.source === 'SELECTED'">
        <button class="tf-link" @click="removing = true">解除 WeTask 绑定</button>
      </div>
    </template>
  </section>
</template>
