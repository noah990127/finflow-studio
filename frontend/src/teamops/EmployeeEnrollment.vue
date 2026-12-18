<script setup lang="ts">
import { computed, onBeforeUnmount, ref, shallowRef } from 'vue'
import { post, write } from './api'
import { indexUnits } from './directory'
import type { Directory } from './types'
import { employeeNumbers } from './assistantQuery'
import { ElMessage } from 'element-plus'

const props = defineProps<{ directory: Directory; selected: string; seed: string }>()
const emit = defineEmits<{ close: []; saved: [] }>()
type Preview = { fingerprint: string; people: {username:string;displayName:string;existing:boolean}[] }
const path = '/members/batch/employees/'
const unit = ref(props.selected)
const text = ref(props.seed)
const ids = computed(() => employeeNumbers(text.value))
const units = computed(() => indexUnits(props.directory.units,[]).rows)
const review = shallowRef<Preview>()
const busy = ref(false)
const error = ref('')
let closed = false
onBeforeUnmount(() => { closed = true })
async function submit() {
  if (busy.value) return
  const employeeIds = ids.value
  if (!employeeIds.length || employeeIds.length > 100 || new Set(employeeIds).size !== employeeIds.length) {
    error.value = '请填写 1 至 100 个不重复的工号。'
    return
  }
  const input = { employeeIds, unitId:unit.value }
  const tenant = props.directory.tenant.id
  busy.value = true
  error.value = ''
  try {
    if (!review.value) {
      const result = await post<Preview>(tenant,path+'preview',input)
      if (!result.fingerprint || result.people.length !== employeeIds.length) throw new Error('未能核对所有工号，请重试。')
      review.value = result
      return
    }
    await write(tenant,path+'confirm',{ ...input, fingerprint:review.value.fingerprint,confirmed:true })
    if (!closed) {
      ElMessage.success('已添加 '+employeeIds.length+' 名成员')
      emit('saved')
    }
  } catch (e) {
    error.value = (e as Error).message
  } finally { busy.value = false }
}
</script>

<template>
  <el-dialog :model-value="true" title="按工号添加" width="min(520px,94vw)" align-center append-to-body
      :close-on-click-modal="false" :show-close="!busy" :close-on-press-escape="!busy" @close="emit('close')">
    <form class="ux-surface employees" @submit.prevent="submit">
      <label>加入范围
        <select v-model="unit" class="team-input" :disabled="busy || !!review">
          <option value="">{{ directory.tenant.name }} · 组织直属</option>
          <option v-for="item in units" :key="item.id" :value="item.id">{{ item.path }}</option>
        </select>
      </label>
      <label v-if="!review">员工工号
        <textarea v-model="text" class="team-input" :disabled="busy" rows="4" :maxlength="6600" autocomplete="off" spellcheck="false"
          placeholder="输入工号，可粘贴多行，也可用逗号或空格隔开" />
      </label>
      <ul v-else aria-label="工号核对结果">
        <li v-for="(person,i) in review.people" :key="ids[i]">
          <strong>{{ person.displayName }}</strong> · {{ ids[i] }}
          <div>{{ person.username }} · {{ person.existing ? '兼任团队，保留原角色和主部门' : '普通成员' }}</div>
        </li>
      </ul>
      <p>按企业名册精确匹配。新成员可进入「{{ directory.tenant.name }}」，仅可查看获授权的项目和工作。已有成员可加入其他团队。</p>
      <p v-if="error" class="team-alert" role="alert">{{ error }}</p>
      <footer>
        <button v-if="review" type="button" class="team-btn" :disabled="busy" @click="review = undefined; error = ''">返回修改</button>
        <button v-else type="button" class="team-btn" :disabled="busy" @click="emit('close')">取消</button>
        <button class="team-btn primary" type="submit" :disabled="busy || !ids.length">
          {{ busy ? '处理中…' : review ? '确认加入 ' + ids.length + ' 人' : '核对工号' }}
        </button>
      </footer>
    </form>
  </el-dialog>
</template>

<style scoped>
.employees, label { display:grid; grid-template-columns:minmax(0,1fr); gap:10px; min-width:0; overflow-wrap:anywhere; }
.employees { max-height:74dvh; overflow:auto; padding:4px; }
.team-input { width:100%; max-width:100%; box-sizing:border-box; }
ul { list-style:none; margin:0; padding:0; max-height:32dvh; overflow:auto; }
li { padding:8px 0; border-bottom:1px solid var(--line,#dce3ef); }
li div,p { color:var(--text-muted,#52627a); margin:0; }
footer { display:flex; justify-content:flex-end; gap:8px; flex-wrap:wrap; }
</style>
