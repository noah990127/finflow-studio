<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { Check, ChevronLeft } from 'lucide-vue-next'
import { post, requestId } from './api'
import { parseRoster, type indexUnits } from './directory'
import { message } from './formSupport'
import { prepareRoster, rosterRows, type RosterPreview } from './roster'
import type { Tenant } from './types'

const props = defineProps<{ tenant: Tenant; index: ReturnType<typeof indexUnits>; selected: string }>()
const emit = defineEmits<{ close: []; saved: [] }>()
const unit = ref(props.selected)
const text = ref('')
const known = computed(() => props.index.roster.get('') ?? new Set<string>())
const sheet = computed(() => prepareRoster(text.value, known.value))
const parsed = computed(() => parseRoster(sheet.value.rows.join('\n'), props.index, unit.value))
const errors = computed(() => [...sheet.value.errors, ...parsed.value.errors.map(error =>
  error.replace(/^第 (\d+) 行/, (_, n) => '第 ' + sheet.value.lines[Number(n) - 1] + ' 行'))])
const members = computed(() => rosterRows(parsed.value.inputs))
const checks = shallowRef<RosterPreview>()
const busy = ref(false)
const failure = ref('')
const submitted = ref(false)
const warnings = ref<HTMLElement>()
const input = ref<HTMLTextAreaElement>()
function locate(line: number) {
  if (!input.value || !line) return
  const list = input.value.value.split('\n')
  const start = list.slice(0, line - 1).reduce((n,s) => n + s.length + 1, 0)
  input.value.focus()
  input.value.setSelectionRange(start, start + (list[line - 1]?.length ?? 0))
}
function showWarnings() {
  void nextTick(() => warnings.value?.scrollIntoView({ block: 'nearest' }))
}
const review = computed(() => checks.value?.fingerprint ? checks.value : undefined)
const ready = computed(() => members.value.length > 0 && !errors.value.length)
const root = '/members/batch/'
let generation = 0
let key = ''
function edit() {
  if (busy.value) return
  generation++
  checks.value = undefined
  submitted.value = false
  failure.value = ''
}
watch([text, unit], edit)
watch(() => props.index, () => {
  if (busy.value && review.value) return
  if (unit.value && !props.index.labels.has(unit.value)) unit.value = ''
  if (checks.value || busy.value) {
    generation++
    busy.value = false
    checks.value = undefined
    failure.value = '组织信息已更新，请重新核对名单。'
  }
})
onBeforeUnmount(() => { generation++ })

async function submit() {
  if (busy.value) return
  submitted.value = true
  if (!ready.value) { showWarnings(); return }
  const current = ++generation
  const snapshot = review.value
  busy.value = true
  failure.value = ''
  try {
    if (!snapshot) {
      const result = await post<RosterPreview>(props.tenant.id, root + 'preview', { members: members.value })
      if (current !== generation) return
      if (!result.issues.length && !result.fingerprint) throw new Error('未取得核对结果，请重试。')
      key = requestId()
      checks.value = result
      if (result.issues.length) showWarnings()
    } else {
      // Keep the same key on an ambiguous network failure, only for this open review.
      const result = await post<{ count: number }>(props.tenant.id, root + 'confirm', {
        members: members.value, fingerprint: snapshot.fingerprint, requestId: key, confirmed: true,
      })
      if (current !== generation) return
      ElMessage.success('已添加 ' + result.count + ' 名成员')
      emit('saved')
    }
  } catch (e) {
    if (current !== generation) return
    if ([400,403,409].includes((e as {status?: number}).status ?? 0)) checks.value = undefined
    failure.value = message(e)
  } finally {
    if (current === generation) busy.value = false
  }
}
</script>

<template>
  <el-dialog :model-value="true" title="批量添加成员" width="min(600px,94vw)" align-center append-to-body
    :close-on-click-modal="false" :show-close="!busy" :close-on-press-escape="!busy" @close="emit('close')">
    <form class="ux-surface roster" @submit.prevent="submit">
      <div class="scroll" :key="review ? 'review' : 'input'">
        <template v-if="!review">
          <label>默认部门
            <select v-model="unit" class="team-input" :disabled="busy">
              <option value="">{{ tenant.name }}</option>
              <option v-for="row in index.rows" :key="row.id" :value="row.id">{{ row.path }}</option>
            </select>
          </label>
          <label>成员名单
            <textarea ref="input" v-model="text" class="team-input" :disabled="busy" rows="5" autocomplete="off" spellcheck="false"
              aria-label="成员名单" placeholder="每行一个已开通的平台账号，也可从表格粘贴账号和姓名" />
          </label>
          <p>每批最多 100 人，只需填写账号。请勿粘贴密码。已有成员及完全重复的行会跳过。</p>
          <details>
            <summary>从表格复制多列</summary>
            <p>可带表头，支持账号、姓名、岗位、部门、技能、上级账号。无表头时按此顺序粘贴。可用制表符或逗号分列，技能用顿号分隔。仅两列时，账号和姓名间也可用空格。</p>
            <p>同名部门请写完整路径，如「研发部 / 测试组」。上级账号可以在同一批名单中。</p>
          </details>
          <div v-if="submitted && (errors.length || checks?.issues.length)" ref="warnings" class="issues" role="alert">
            <strong>请修改以下内容后重新核对</strong>
            <p v-for="(error,i) in errors" :key="i">{{ error }}</p>
            <p v-for="issue in checks?.issues" :key="'issue-' + issue.index">
              <button type="button" class="team-link" @click="locate(sheet.lines[issue.index] || 0)">定位第 {{ sheet.lines[issue.index] }} 行</button> · {{ issue.message }}
            </p>
          </div>
          <p v-else-if="!errors.length && text.trim()" role="status">{{ members.length ? '待核对 ' + members.length + ' 人' : '没有需要新增的成员' }}</p>
        </template>
        <template v-else>
          <h3 class="ux-section-title" role="status">向「{{ tenant.name }}」添加 {{ members.length }} 名成员</h3>
          <p>全部按普通成员加入。岗位仅用于记录，不授予管理权限。</p>
        </template>
        <details v-if="sheet.skipped.length">
          <summary>已跳过 {{ sheet.skipped.length }} 行</summary>
          <p v-for="item in sheet.skipped" :key="item">{{ item }}</p>
        </details>
        <template v-if="review">
          <article v-for="row in members" :key="row.username">
            <strong>{{ row.displayName }}<template v-if="row.displayName !== row.username"> · {{ row.username }}</template></strong>
            <p>{{ review.departments[row.unitId] || tenant.name }}<template v-if="row.position"> · {{ row.position }}</template>
              <template v-if="row.manager"> · 汇报给 {{ row.manager }}</template>
            </p>
            <p v-if="row.skills.length">技能 · {{ row.skills.join('、') }}</p>
          </article>
        </template>
      </div>
      <p v-if="failure" class="team-alert" role="alert">{{ failure }}</p>
      <footer>
        <button v-if="review" type="button" class="team-btn" :disabled="busy" @click="edit"><ChevronLeft :size="16"/>返回修改</button>
        <button v-else type="button" class="team-btn" :disabled="busy" @click="emit('close')">取消</button>
        <button type="submit" class="team-btn primary" :disabled="busy || !text.trim() || (!members.length && !errors.length)">
          <Check v-if="review" :size="16"/>{{ busy ? (review ? '正在添加…' : '正在核对…') : review ? '确认添加 ' + members.length + ' 人' : '核对名单' }}
        </button>
      </footer>
    </form>
  </el-dialog>
</template>

<style scoped>
.roster { min-width: 0; overflow-wrap: anywhere; color: var(--text-body); }
.scroll, label { display: grid; grid-template-columns: minmax(0,1fr); gap: 8px; }
.scroll { max-height: 60dvh; overflow: auto; overscroll-behavior: contain; padding: 4px; gap: 12px; }
label, .team-input, summary, p, .team-btn { font-size: 14px; line-height: 1.5; }
.team-input { max-width: 100%; box-sizing: border-box; }
summary { min-height: 36px; cursor: pointer; color: #215fc8; line-height: 36px; }
button:focus-visible, summary:focus-visible { outline: 2px solid #215fc8; outline-offset: 2px; }
article, footer { border-top: 1px solid var(--line); padding-top: 12px; }
article p, details p { margin-top: 4px; color: var(--text-muted); }
.issues { color: #983e24; }
.issues button { min-height: 36px; }
footer { display: flex; flex-wrap: wrap; justify-content: flex-end; gap: 8px; margin-top: 12px; }
</style>
