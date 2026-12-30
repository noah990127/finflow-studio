<script setup lang="ts">
import { computed, ref, watch, onBeforeUnmount } from 'vue'
import { ElMessage } from 'element-plus'
import { get, write } from './api'
import { message } from './formSupport'
import { namesOf } from './labels'
import { takePreparedMethod } from './acceptedMethod'
import { methodCommand, outline, playbookStates, type MethodDraft, type Playbook } from './playbooks'
import type { Directory } from './types'

const props = defineProps<{ directory: Directory; actor: string; taskId: string }>()
const emit = defineEmits<{ changed: [] }>()
const tenant = computed(() => props.directory.tenant.id)
const draft = ref<MethodDraft>()
const days = ref(90)
const confirmed = ref(false)
const saving = ref(false)
const error = ref('')
const retry = ref(0)
const extracted = computed(() => outline(draft.value?.submitted ?? ''))
let generation = 0
onBeforeUnmount(() => generation++)
watch([tenant, () => props.actor, () => props.taskId, retry], async () => {
  const ticket = ++generation
  draft.value = undefined
  confirmed.value = saving.value = false
  error.value = ''
  try {
    const data = await get<MethodDraft>(tenant.value, '/playbooks/draft/' + encodeURIComponent(props.taskId))
    if (ticket !== generation) return
    const prepared = takePreparedMethod(data,tenant.value,props.actor)
    draft.value = prepared ? { ...data, content:prepared } : data
    days.value = data.latest?.validDays ?? 90
  } catch (e) { if (ticket === generation) error.value = message(e) }
}, { immediate: true })
watch([() => draft.value?.content, days], () => { confirmed.value = false }, { deep: true })
watch(() => props.directory, directory => {
  const current = draft.value
  if (current && (!directory.projects.some(p => p.id === current.projectId) ||
    directory.managedProjects.includes(current.projectId) !== current.canPublish)) retry.value++
})

async function save() {
  if (!draft.value || saving.value) return
  error.value = ''
  const ticket = generation
  saving.value = true
  try {
    const body = methodCommand(draft.value, draft.value.content, days.value, confirmed.value)
    const item = await write<Playbook>(tenant.value, '/playbooks', body)
    if (ticket !== generation) return
    ElMessage.success(item.state === 'PUBLISHED' ? '已发布到项目方法库。' : '已提交审核，可在版本记录里查看进度。')
    draft.value = undefined
    emit('changed')
  } catch (e) { if (ticket === generation) error.value = message(e) }
  finally { if (ticket === generation) saving.value = false }
}
</script>
<template>
  <section class="tf-stack" aria-label="整理项目经验">
    <p v-if="!draft && !error" role="status">正在整理已验收任务…</p>
    <template v-if="draft">
      <div>
        <h3 class="ux-section-title">{{ namesOf(directory).project(draft.projectId) }} · 第 {{ draft.latest?.state === 'PENDING' ? draft.baseVersion : draft.baseVersion + 1 }} 版</h3>
        <p v-if="draft.latest && draft.latest.state !== 'PENDING'" class="tf-meta">上一版{{ playbookStates[draft.latest.state] }} {{ draft.latest.feedback }}</p>
      </div>
      <p v-if="draft.latest?.state === 'PENDING'" class="tf-hint">已有待审核申请，请先在方法库处理这一版。</p>
      <form v-else class="tf-stack" @submit.prevent="save">
        <fieldset class="tf-stack" :disabled="saving">
          <label class="tf-field">方法名称<input v-model="draft.content.title" maxlength="160" required /></label>
          <label class="tf-field">适用场景<textarea v-model="draft.content.scenario" rows="2" maxlength="500" required /></label>
          <div v-if="draft.submitted" class="tf-row">
            <details>
              <summary>参考我的提交说明</summary>
              <blockquote>{{ draft.submitted }}</blockquote>
              <p class="tf-meta">原文仅供本人预览。提取会跳过含常见联系方式、链接或凭据的行，请逐项检查。</p>
            </details>
            <button type="button" class="tf-link" :disabled="!extracted || !!draft.content.steps.trim()"
              @click="draft.content.steps = extracted">提取到空白步骤</button>
            <span v-if="!extracted" class="tf-meta">未找到适合分享的内容，请手写步骤。</span>
          </div>
          <label class="tf-field">操作步骤<textarea v-model="draft.content.steps" rows="5" required maxlength="4000"
            placeholder="按顺序写明需要的输入、怎么操作、产出什么结果" /></label>
          <label class="tf-field">验收标准<textarea v-model="draft.content.checks" rows="2" required maxlength="2000" /></label>
          <label class="tf-field">注意事项（选填）<textarea v-model="draft.content.pitfalls" rows="2" maxlength="1000"
            placeholder="常见错误、例外和不适用的情况" /></label>
          <label class="tf-field">发布后有效天数<input v-model.number="days" required type="number" min="1" max="365" /></label>
          <label class="tf-check"><input v-model="confirmed" type="checkbox" />
            我已移除敏感信息，确认以上内容{{ draft.canPublish ? '可发布给项目成员' : '可提交给项目管理者审核，发布后项目成员可见' }}。</label>
        </fieldset>
        <div class="tf-row">
          <button class="tf-btn primary" :disabled="saving || !confirmed">{{ saving ? '正在保存…' : draft.canPublish ? '审核并发布' : '申请发布' }}</button>
          <span class="tf-meta">提交前的编辑只保留在当前页面。</span>
        </div>
      </form>
    </template>
    <p v-if="error" role="alert" class="tf-error">{{ error }}
      <button type="button" class="tf-link" @click="retry++">{{ draft ? '放弃修改并刷新' : '重新加载' }}</button>
    </p>
  </section>
</template>
<style scoped>
fieldset { min-width: 0; padding: 0; margin: 0; border: 0; }
blockquote { overflow-wrap: anywhere; }
</style>
