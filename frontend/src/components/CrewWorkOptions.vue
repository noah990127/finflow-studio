<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, shallowRef, useId } from 'vue'
import { request } from '../api/client'
import type { WorkSource, TeamReport } from '../domain/agentCrewRun'
import CrewProjectTool from './CrewProjectTool.vue'

const props = defineProps<{ root: string; team: boolean; disabled: boolean; deliveryBlock?: string; projectName?: string }>()
const fileId = useId()
const source = defineModel<WorkSource>('source')
const report = defineModel<TeamReport>('report')
const autoSubmit = defineModel<boolean>('autoSubmit')
const choices = shallowRef<WorkSource[]>([])
const loading = ref(false)
const issue = ref('')
const controller = new AbortController()
const selected = computed(() => source.value
  ? choices.value.findIndex(item => item.id === source.value?.id && item.version === source.value.version)
  : -1)

async function load() {
  if (loading.value) return
  loading.value = true
  issue.value = ''
  try {
    const list = await request<WorkSource[]>(props.root + '/sources', { signal: controller.signal })
    if (controller.signal.aborted) return
    choices.value = list
    if (source.value && selected.value < 0) {
      source.value = undefined
      autoSubmit.value = false
      issue.value = '所选资料的版本或权限有变化，请重新选择。'
    }
  } catch (error) {
    if (!controller.signal.aborted) issue.value = error instanceof Error ? error.message : '资料读取失败，暂时只能使用任务文字。'
  } finally { loading.value = false }
}
function pick(event: Event) {
  source.value = choices.value[Number((event.target as HTMLSelectElement).value)]
  autoSubmit.value = false
}
onMounted(load)
onBeforeUnmount(() => controller.abort())
</script>

<template>
  <div class="work-options">
    <p v-if="projectName">从个人项目「{{ projectName }}」选择资料，生成的 Word 也会保存在这里。</p>
    <div class="choice">
      <label :for="fileId">授权资料（可选）</label>
      <select :id="fileId" aria-label="选择授权资料" :value="selected" :disabled="loading || disabled"
        @change="pick">
        <option :value="-1">{{ loading ? '正在读取…' : report ? '不读取文件' : '仅用任务文字' }}</option>
        <option v-for="(item, index) in choices" :key="item.id" :value="index">
          {{ item.name }} · 第 {{ item.version }} 版
        </option>
      </select>
    </div>
    <p v-if="issue" role="alert">{{ issue }}
      <button type="button" :disabled="disabled || loading" @click="load">重新读取</button>
    </p>
    <p v-if="source">授权读取「{{ source.name }}」第 {{ source.version }} 版，分析内容会发给模型并可能写入成果。</p>
    <p v-else-if="!loading && !issue && !choices.length">本项目暂无可用资料，可直接根据任务文字生成。</p>
    <CrewProjectTool v-model="report" :root="root" :team="team" :disabled="disabled" @update:model-value="autoSubmit = false"/>
    <p v-if="team && deliveryBlock">{{ deliveryBlock }}</p>
    <p v-else-if="team && report">使用项目统计时，请先核对成果，再提交给团队。</p>
    <template v-else-if="team">
      <label class="auto">
        <input v-model="autoSubmit" type="checkbox" aria-label="自动提交验收" :disabled="disabled"/>
        自动提交验收
      </label>
      <p v-if="autoSubmit" class="warn">完成后直接将 Word 副本提交给团队，任务可见者可以下载。请确认允许分享其中的内容。</p>
      <p v-else>完成后由你核对 Word，确认提交后才共享成果。</p>
    </template>
  </div>
</template>

<style scoped>
.work-options { display: grid; grid-template-columns: minmax(0, 1fr); padding: 12px; gap: 6px; border-radius: 8px; background: var(--surface-subtle); }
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
