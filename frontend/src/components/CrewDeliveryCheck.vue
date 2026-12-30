<script setup lang="ts">
import { computed, onBeforeUnmount, ref } from 'vue'
import { request } from '../api/client'
import { deliveryState, verificationBody, type CrewRun } from '../domain/agentCrewRun'

const props = defineProps<{ run: CrewRun; path: string; disabled: boolean; automatic?: boolean }>()
const emit = defineEmits<{ verified: [run: CrewRun]; correct: [] }>()
const check = computed(() => props.run.work?.deliveryCheck)
const state = computed(() => deliveryState(props.run.work))
const evidence = ref('')
const command = computed(() => verificationBody(props.run.work, evidence.value))
const saving = ref(false)
const error = ref('')
const controller = new AbortController()
onBeforeUnmount(() => controller.abort())
async function verify() {
  if (!command.value || props.disabled || saving.value) return
  saving.value = true
  error.value = ''
  try {
    const reviewed = await request<CrewRun>(props.path + '/verify-delivery', {
      method: 'POST', body: JSON.stringify(command.value), signal: controller.signal,
    })
    if (controller.signal.aborted) return
    if (reviewed.id !== props.run.id || deliveryState(reviewed.work) !== 'VERIFIED')
      throw new Error('核验结果已变化，请重新打开记录。')
    emit('verified', reviewed)
  } catch (e) {
    if (!controller.signal.aborted) error.value = e instanceof Error ? e.message : '核验尚未保存，请重试。'
  } finally { saving.value = false }
}
</script>

<template>
  <details v-if="state === 'VERIFIED'" class="ux-surface verification">
    <summary>已核验本版全部文件 · 查看本人记录</summary>
    <p>{{ check?.note }}</p>
    <p class="ux-caption" v-if="check?.verifiedAt">{{ new Date(check.verifiedAt).toLocaleString('zh-CN') }} · 核验说明仅本人可见</p>
  </details>
  <section v-else-if="state !== 'CLEAR'" class="ux-surface verification" aria-label="成果核验">
    <strong role="status">{{ state === 'CHECK' ? '请核对依据，暂未提交' : '本版不能提交，请修正后重新生成' }}</strong>
    <p v-if="state === 'UNKNOWN'">缺少与本版文件匹配的核验记录。原文件仍可下载。</p>
    <ul v-else><li v-for="(item,i) in check?.issues" :key="i">{{ item }}</li></ul>
    <template v-if="state === 'CHECK'">
      <label>核验依据与结论（仅本人可见）
        <textarea v-model="evidence" rows="2" maxlength="500" :disabled="saving || disabled"
          placeholder="写明对照了哪份材料、哪些数据相符，至少 6 个字。"/>
      </label>
      <p class="ux-caption">请逐份核对，写明来源和结论，不能只填“已核对”。此操作不会提交文件。</p>
      <p v-if="error" role="alert">{{ error }}</p>
    </template>
    <p v-if="automatic">如需修改，点上方「改为手动处理」，再打开「查看 AI 成果」补正。</p>
    <div class="actions">
      <button v-if="state === 'CHECK'" type="button" class="confirm" :disabled="disabled || saving || !command" @click="verify">
        {{ saving ? '正在保存…' : '已逐份核对，保存记录' }}
      </button>
      <button v-if="!automatic" type="button" :disabled="disabled || saving" @click="emit('correct')">补正要求并重做</button>
    </div>
  </section>
</template>

<style scoped>
.verification { display: grid; gap: 8px; min-width: 0; padding: 12px; border-radius: 8px; overflow-wrap: anywhere; }
section.verification { background: #fff6e7; color: #733c06; }
details.verification { background: var(--surface-subtle); }
.verification p, .verification ul { margin: 0; }
.verification ul { padding-left: 20px; }
.verification label { display: grid; min-width: 0; gap: 6px; }
.verification textarea { box-sizing: border-box; width: 100%; resize: vertical; padding: 8px; font: inherit; border-radius: 6px; border: 1px solid #bac7d9; }
.verification summary { min-height: 36px; cursor: pointer; }
.verification [role="alert"] { color: #9b2525; }
.actions { display: flex; gap: 8px; flex-wrap: wrap; }
.actions:empty { display: none; }
.actions button { min-height: 36px; padding: 6px 12px; border-radius: 7px; border: 1px solid #bac7d9; background: white; color: #1d3963; cursor: pointer; white-space: normal; }
.actions button.confirm { background: #1967c3; color: white; border-color: #1967c3; }
.actions button:disabled { opacity: .55; cursor: not-allowed; }
</style>
