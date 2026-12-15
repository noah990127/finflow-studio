<script setup lang="ts">
import { ref, shallowRef, watch } from 'vue'
import { Bell } from 'lucide-vue-next'
import { get, write } from './api'
import { message } from './formSupport'
import { subscribeTo, type Subscription } from './projectConnections'

const props = defineProps<{ tenant: string; projectId: string; outlook: boolean; revision: number }>()
const emit = defineEmits<{ changed: [] }>()
const path = '/projects/' + encodeURIComponent(props.projectId) + '/subscriptions'
const fields = [
  { name: 'brief', label: '会前简报', help: '我关联的 Outlook 日程开始前 30 分钟内提醒' },
  { name: 'progress', label: '进度变化', help: '有新进展才提醒，每小时最多一次' },
  { name: 'risk', label: '项目风险', help: '新增阻塞或逾期时提醒' },
] as const
const current = shallowRef<Subscription>()
const failure = ref('')
const saving = ref('')
const receipt = ref('')
let generation = 0

async function load() {
  if (saving.value) return
  const request = ++generation
  failure.value = ''
  try {
    const state = await get<Subscription>(props.tenant, path)
    if (generation === request) current.value = state
  } catch (e) {
    if (generation !== request) return
    current.value = undefined
    failure.value = message(e)
  }
}
watch(() => props.revision, load, { immediate: true })

async function change(field: typeof fields[number]) {
  const state = current.value
  if (saving.value || !state) return
  saving.value = field.name
  generation++
  failure.value = receipt.value = ''
  try {
    const command = subscribeTo(state, field.name, !state[field.name])
    current.value = await write<Subscription>(props.tenant, path, command)
    receipt.value = field.label + (current.value[field.name] ? '提醒已打开' : '提醒已关闭')
    emit('changed')
  } catch (e) {
    current.value = undefined
    failure.value = message(e)
  } finally { saving.value = '' }
}
</script>

<template>
  <section aria-label="我的站内提醒" class="tf-stack">
    <h3 class="tf-row ux-section-title"><Bell :size="17"/>我的站内提醒</h3>
    <p v-if="failure" role="alert" class="tf-error">{{ failure }} <button class="tf-link" @click="load">重新读取</button></p>
    <p v-else-if="!current" role="status">正在读取提醒设置…</p>
    <template v-else>
      <div v-for="field in fields" :key="field.name" class="setting">
        <div>
          <strong>{{ field.label }}</strong>
          <p class="tf-meta">{{ field.name === 'brief' && !outlook ? '接入 Outlook 并关联日程后可用' : field.help }}</p>
        </div>
        <button type="button" role="switch" :aria-label="field.label" :aria-checked="current[field.name]"
          :disabled="!!saving || (field.name === 'brief' && !outlook && !current.brief)"
          @click="change(field)"><span/></button>
      </div>
      <p class="ux-caption" role="status">{{ saving ? '正在保存…' : receipt || '仅对本人有效，不影响原有任务通知。' }}</p>
    </template>
  </section>
</template>

<style scoped>
.setting { display: flex; align-items: center; justify-content: space-between; gap: 16px; }
.setting button { display: grid; place-items: center; flex: none; width: 44px; height: 40px; background: none; border: 0; padding: 0; cursor: pointer; }
.setting button span { display: block; background: #8695ab; border-radius: 24px; width: 38px; height: 22px; padding: 3px; box-sizing: border-box; }
.setting button span::before { display: block; content: ''; width: 16px; height: 16px; background: white; border-radius: 50%; }
.setting button[aria-checked=true] span { background: var(--el-color-primary); }
.setting button[aria-checked=true] span::before { transform: translateX(16px); }
.setting button:disabled { cursor: default; }
</style>
