<script setup lang="ts">
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { CircleCheck, Plus, Trash2 } from 'lucide-vue-next'
import { get, write } from './api'
import { dateTime, namesOf } from './labels'
import { message } from './formSupport'
import { distribute, draftError, stageActivity, stageCommand, stageStatus, type StageAction, type StagePlan, type Step } from './stages'
import type { Directory, Task } from './types'
import StageEvidence from './StageEvidence.vue'

const props = defineProps<{ task: Task; directory: Directory; actor: string; revision: number }>()
const emit = defineEmits<{ changed: [] }>()
const tenant = computed(() => props.directory.tenant.id)
const people = computed(() => namesOf(props.directory))
const author = (id: string) => id === props.actor ? '我' : people.value.person(id)
const path = () => '/tasks/' + encodeURIComponent(props.task.id) + '/stages'
const plan = shallowRef<StagePlan>()
const draft = ref<Step[]>([])
const submitting = ref(0)
const selected = ref('')
const returning = ref(0)
const reason = ref('')
const failure = ref('')
const notice = ref('')
const busy = ref(false)
const loading = ref(false)
const total = computed(() => draft.value.reduce((sum, step) => sum + (Number(step.weight) || 0), 0))
const problem = computed(() => draftError(draft.value))
const proofs = computed(() => new Map(plan.value?.evidence.map(p => [p.id, p])))
const pending = computed(() => plan.value?.stages.filter(s => s.status === 'SUBMITTED').length || 0)
const outdated = computed(() => !!plan.value && plan.value.taskVersion !== props.task.version)
const locked = computed(() => busy.value || outdated.value || !!failure.value)
const closed = computed(() => ['ACCEPTED', 'CANCELLED'].includes(props.task.status))
let epoch = 0
onBeforeUnmount(() => { epoch++ })

function resetEditing() {
  submitting.value = returning.value = 0
  reason.value = selected.value = ''
}

function accept(result: StagePlan, force: boolean) {
  const changed = plan.value && (plan.value.taskVersion !== result.taskVersion || plan.value.version !== result.version)
  if (!plan.value || changed || force) {
    if (!force && changed && (submitting.value || returning.value)) notice.value = '任务或计划已更新，请重新核对。'
    resetEditing()
    draft.value = result.draft.map(s => ({ ...s }))
  }
  plan.value = result
}

async function load() {
  if (busy.value || ['DRAFT', 'PENDING_CONFIRMATION'].includes(props.task.status)) return
  const marker = ++epoch
  loading.value = true
  try {
    const next = await get<StagePlan>(tenant.value, path())
    if (marker !== epoch) return
    failure.value = ''
    accept(next, false)
    if (!proofs.value.has(selected.value)) selected.value = ''
  } catch (error) {
    if (marker !== epoch) return
    failure.value = message(error)
    plan.value = undefined
    draft.value = []
    resetEditing()
  } finally {
    if (marker === epoch) loading.value = false
  }
}

watch([tenant, () => props.task.id, () => props.actor], () => {
  epoch++
  plan.value = undefined
  failure.value = notice.value = ''
  busy.value = loading.value = false
  resetEditing()
  void load()
}, { immediate: true })
watch([() => props.task.version, () => props.revision], () => void load())

function selectProof(position: number) {
  resetEditing()
  submitting.value = position
  selected.value = plan.value?.evidence[0]?.id || ''
}

async function save(edit: StageAction) {
  if (locked.value || !plan.value) return
  const marker = ++epoch
  loading.value = false
  busy.value = true
  notice.value = ''
  try {
    const command = stageCommand(plan.value, props.task.version, edit)
    const result = await write<StagePlan>(tenant.value, path(), command)
    if (marker !== epoch) return
    accept(result, true)
    notice.value = { PLAN: '计划已确认', SUBMIT: '已通知验收人核验', VERIFY: '阶段已核验', RETURN: '已将原因发给负责人' }[edit.action]
    emit('changed')
  } catch (error) {
    if (marker !== epoch) return
    failure.value = message(error)
    if ([401, 403, 404].includes((error as {status?: number}).status || 0)) {
      plan.value = undefined
      resetEditing()
    }
  } finally { if (marker === epoch) busy.value = false }
}
</script>

<template>
  <div v-if="failure || outdated" class="ux-surface tf-form tf-row" role="alert">
    <span class="tf-error">{{ failure || '任务版本已变化，请刷新任务详情。' }}</span>
    <button type="button" class="tf-link" :disabled="loading || busy" @click="load(); emit('changed')">刷新阶段计划</button>
  </div>
  <p v-else-if="loading && !plan" class="ux-surface" role="status">正在读取阶段计划…</p>
  <details v-if="plan && (plan.canPlan || plan.version)" class="ux-surface tf-form tf-section stages">
    <summary>
      阶段计划 · {{ plan.canPlan ? '查看建议并调整' : '已核验 ' + plan.verifiedProgress + '%' }}
      <span v-if="pending && !closed"> · {{ pending }} 项待核验</span>
    </summary>
    <div class="stack">
      <p v-if="notice" role="status">{{ notice }}</p>
      <template v-if="plan.canPlan">
        <p>已按验收标准和可见的关联任务起草。请删去无关或敏感内容，确认后计划对任务成员可见，名称和权重将锁定。</p>
        <div v-for="(step, i) in draft" :key="i" class="edit-step">
          <label class="tf-field">
            <span>阶段 {{ i + 1 }}</span>
            <textarea v-model="step.title" rows="2" maxlength="240" :disabled="locked" />
          </label>
          <label class="tf-field">
            <span>权重 (%)</span>
            <input v-model.number="step.weight" type="number" inputmode="numeric" min="1" max="100" step="1" :disabled="locked" />
          </label>
          <button type="button" class="tf-link delete" :disabled="locked || draft.length === 1" :title="'移除阶段 ' + (i + 1)"
            :aria-label="'移除阶段 ' + (i + 1)" @click="draft.splice(i, 1)">
            <Trash2 :size="16" aria-hidden="true" />
          </button>
        </div>
        <div class="tf-row tf-between">
          <button type="button" class="tf-link" :disabled="locked || draft.length >= 10" @click="draft.push({ title: '', weight: 0 })">
            <Plus :size="15" aria-hidden="true" />添加阶段
          </button>
          <button type="button" class="tf-link" :disabled="locked" @click="draft = distribute(draft)">平均分配</button>
          <strong>合计 {{ total }}%</strong>
        </div>
        <p v-if="problem" class="tf-error" role="status">{{ problem }}</p>
        <div class="tf-row">
          <button type="button" class="tf-btn primary" :disabled="locked || !!problem" @click="save({ action: 'PLAN', stages: draft })">
            确认并锁定计划
          </button>
          <button type="button" class="tf-link" :disabled="locked" @click="accept(plan, true)">恢复建议</button>
        </div>
      </template>
      <template v-else>
        <progress :value="plan.verifiedProgress" max="100" aria-label="已核验的阶段权重" />
        <p>仅累计{{ author(task.reviewer) }}核验通过的阶段权重。负责人填报为 {{ task.progress }}%，任务仍按原流程独立验收。</p>
        <p v-if="closed">任务已结束，保留最后一次核验结果。</p>
        <section v-for="s in plan.stages" :key="s.position" class="stack stage">
          <div class="tf-row tf-between">
            <h3 class="ux-section-title">{{ s.position }}. {{ s.title }}</h3>
            <span class="tf-row"><CircleCheck v-if="s.status === 'VERIFIED'" :size="16" aria-hidden="true" />
              {{ stageStatus[s.status] }} · {{ s.weight }}%
            </span>
          </div>
          <p v-if="s.reason" class="tf-alert tf-pre">退回原因　{{ s.reason }}</p>
          <template v-if="s.evidenceId && proofs.get(s.evidenceId)">
            <StageEvidence v-if="s.canReview" :proof="proofs.get(s.evidenceId)!" :tenant="tenant"
              :author="author(proofs.get(s.evidenceId)!.actor)" />
            <details v-else>
              <summary>{{ proofs.get(s.evidenceId)?.label }}</summary>
              <StageEvidence :proof="proofs.get(s.evidenceId)!" :tenant="tenant" :author="author(proofs.get(s.evidenceId)!.actor)" />
            </details>
          </template>
          <p v-else-if="s.status !== 'OPEN'">当前无权查看该证据。</p>
          <template v-if="s.canSubmit">
            <button v-if="submitting !== s.position" type="button" class="tf-link start" :disabled="locked" @click="selectProof(s.position)">
              选择证据申请核验
            </button>
            <template v-else>
              <label v-if="plan.evidence.length" class="tf-field">
                <span>已有工作证据</span>
                <select v-model="selected" :disabled="locked">
                  <option disabled value="">请选择证据</option>
                  <option v-for="p in plan.evidence" :key="p.id" :value="p.id">版本 {{ p.version }} · {{ p.label }}</option>
                </select>
              </label>
              <p v-else>暂无证据。请先更新任务进展、共享成果，或等待子任务通过验收。</p>
              <StageEvidence v-if="proofs.get(selected)" :proof="proofs.get(selected)!" :tenant="tenant"
                :author="author(proofs.get(selected)!.actor)" />
              <div class="tf-row">
                <button type="button" class="tf-btn primary" :disabled="locked || !selected"
                  @click="save({ action: 'SUBMIT', position: s.position, evidenceId: selected })">提交核验</button>
                <button type="button" class="tf-link" :disabled="busy" @click="resetEditing">取消</button>
              </div>
            </template>
          </template>
          <template v-if="s.canReview">
            <p v-if="!s.canVerify" class="tf-alert">无法独立核验证据，请退回并说明需要的材料。</p>
            <div v-if="returning !== s.position" class="tf-row">
              <button v-if="s.canVerify" type="button" class="tf-btn primary" :disabled="locked"
                @click="save({ action: 'VERIFY', position: s.position })">核验通过</button>
              <button type="button" class="tf-btn" :disabled="locked" @click="returning = s.position; reason = ''">退回修改</button>
            </div>
            <template v-else>
              <label class="tf-field"><span>退回原因</span>
                <textarea v-model="reason" rows="2" maxlength="2000" :disabled="locked" />
              </label>
              <div class="tf-row">
                <button type="button" class="tf-btn primary" :disabled="locked || !reason.trim()"
                  @click="save({ action: 'RETURN', position: s.position, reason })">确认退回</button>
                <button type="button" class="tf-link" :disabled="busy" @click="resetEditing">取消</button>
              </div>
            </template>
          </template>
        </section>
        <details>
          <summary>计划与核验记录 · {{ plan.history.length }}</summary>
          <div class="stack history">
            <div v-for="h in plan.history" :key="h.version">
              <p>{{ author(h.actor) }} · {{ stageActivity[h.action] }}{{ h.position ? ' · 阶段 ' + h.position : '' }} · 已核验 {{ h.verifiedProgress }}%</p>
              <p class="ux-caption">{{ dateTime(h.createdAt) }} · 任务版本 {{ h.taskVersion }} · 计划版本 {{ h.version }}</p>
              <p v-if="h.reason" class="tf-pre">{{ h.reason }}</p>
              <details v-if="proofs.get(h.evidenceId)">
                <summary>查看当时的证据</summary>
                <StageEvidence :proof="proofs.get(h.evidenceId)!" :tenant="tenant" :author="author(proofs.get(h.evidenceId)!.actor)" />
              </details>
            </div>
          </div>
        </details>
      </template>
    </div>
  </details>
</template>

<style scoped>
.stages { container-type: inline-size; overflow-wrap: anywhere; }
.stages progress { width: 100%; height: 8px; accent-color: var(--el-color-success); }
.stack { display: grid; grid-template-columns: minmax(0, 1fr); gap: 16px; }
.stage { padding-block: 12px; gap: 8px; border-bottom: 1px solid var(--el-border-color); }
.stage h3 { min-width: 0; overflow-wrap: anywhere; }
.edit-step { display: grid; grid-template-columns: minmax(0, 1fr) 86px 36px; gap: 8px; }
.edit-step .delete { align-self: center; }
.stages .start { justify-self: start; }
.history { max-height: 360px; overflow-y: auto; padding: 4px; }
@container (max-width: 380px) {
  .edit-step { grid-template-columns: minmax(0, 1fr) 40px; align-items: end; }
  .edit-step label:first-child { grid-column: 1 / -1; }
  .edit-step .delete { align-self: end; }
}
</style>
