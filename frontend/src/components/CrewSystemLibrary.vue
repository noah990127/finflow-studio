<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { missingBrowserPermission } from '../domain/crewBrowser'
import { kinds, newSystem, saveSystem, systemIssue, toolNames, webExtras, type CrewDevice, type CrewSystems,
  type LearnedSkill, type SavedSystem, type SystemEntry, type SystemKind } from '../domain/crewSystems'
import { post } from '../teamops/api'
import { personalDesktop } from '../teamops/desktopScopes'

const props = defineProps<{ tenant: string; library: CrewSystems; device?: CrewDevice; disabled: boolean; suggestion?: string }>()
const emit = defineEmits<{ changed: [value: CrewSystems]; editing: [open: boolean]; refresh: [] }>()
const draft = ref<SystemEntry>()
const nameField = ref<HTMLInputElement>()
const editingId = ref<string>()
const removal = ref<{ action: 'remove' | 'forget'; id: string; label: string }>()
const busy = ref(false)
const issue = ref('')
const notice = ref('')
const personal = computed(() => props.tenant === personalDesktop)
const validation = computed(() => draft.value && systemIssue(draft.value, props.library, editingId.value))
const locked = computed(() => props.disabled || busy.value)
const editing = computed(() => !!draft.value || !!removal.value || busy.value)
let closed = false
watch(editing, value => emit('editing', value))
onBeforeUnmount(() => { closed = true; emit('editing', false) })
watch(() => draft.value?.tools.includes('BROWSER_FORM'), hasForm => {
  if (draft.value && !hasForm) draft.value.tools = draft.value.tools.filter(key => key !== 'BROWSER_SUBMIT')
})

function reset() {
  removal.value = undefined
  editingId.value = undefined
  draft.value = undefined
  issue.value = notice.value = ''
}
function edit(item?: SavedSystem) {
  reset()
  editingId.value = item?.id
  draft.value = item ? { ...item, tools: [...item.tools] } : newSystem('WEB', props.suggestion)
  void nextTick(() => nameField.value?.focus())
}
function switchKind(event: Event) {
  const kind = (event.target as HTMLSelectElement).value as SystemKind
  if (personal.value || editingId.value || !Object.hasOwn(kinds, kind)) return
  draft.value = newSystem(kind, props.suggestion)
}
function skillSystems(item: LearnedSkill) {
  return item.systems.map(id => props.library.systems.find(s => s.id === id)?.name).filter(Boolean).join(' → ')
}
async function apply() {
  if (locked.value || props.device && props.device.tenantId !== props.tenant) return
  if (personal.value && draft.value && draft.value.kind !== 'WEB') return
  const action = removal.value?.action ?? 'save'
  const body = removal.value ? { revision: props.library.revision, confirmed: true, id: removal.value.id }
    : draft.value && props.device && saveSystem(draft.value, props.library, props.device, editingId.value)
  if (!body) return
  issue.value = ''
  busy.value = true
  try {
    const result = await post<CrewSystems>(props.tenant, '/crew-systems/' + action, body)
    if (closed) return
    reset()
    notice.value = action === 'save' ? '已保存并授权。' : action === 'remove' ? '已移除系统。' : '已忘记该技能。'
    emit('changed', result)
  } catch (e) {
    issue.value = e instanceof Error ? e.message : '操作未完成，请刷新列表后重试。'
  } finally { busy.value = false }
}
</script>

<template>
  <div class="library">
    <div v-if="draft" class="grid edit" @keydown.esc.stop.prevent="!locked && reset()">
      <label v-if="!personal" class="grid">系统类型
        <select :disabled="locked || !!editingId" :value="draft.kind" @change="switchKind">
          <option v-for="(title, key) in kinds" :key="key" :value="key">{{ title }}</option>
        </select>
      </label>
      <label class="grid">系统名称
        <input ref="nameField" v-model="draft.name" :disabled="locked" maxlength="40" autocomplete="off" placeholder="例如 项目看板"/>
      </label>
      <label class="grid">什么时候用
        <input v-model="draft.purpose" :disabled="locked" maxlength="120" autocomplete="off" placeholder="例如 核对周报、延期原因和项目风险"/>
      </label>
      <template v-if="draft.kind === 'WEB'">
        <label class="grid">入口网址
          <input v-model="draft.url" type="url" inputmode="url" :disabled="locked" maxlength="1024"
            autocomplete="off" spellcheck="false" placeholder="https://intranet.example.com/#/projects"/>
        </label>
        <p>默认允许 AI 在站内浏览、搜索和翻页。按需增加权限。</p>
        <div class="choices">
          <label v-for="tool in webExtras" :key="tool.key">
            <input v-model="draft.tools" type="checkbox" :value="tool.key"
              :disabled="locked || missingBrowserPermission(tool.key, draft.tools)"/>
            {{ tool.name }}
          </label>
        </div>
        <p v-if="draft.tools.includes('BROWSER_FORM')">网站可能即时读取填写内容。覆盖已有值或填写 AI 拟写的值前需你确认。</p>
        <p v-if="draft.tools.includes('BROWSER_UPLOAD')">上传时请在本机选择文件并确认目标网站。</p>
      </template>
      <p v-else>{{ draft.kind === 'MINUTES' ? '仅查询你可见的已发布会议纪要。' : '仅查询本人跨项目 WeTask 待办、进度和截止时间。' }}</p>
      <p>{{ personal ? '仅授权个人工作台在这台电脑上使用该网站。' : '授权仅用于你在本组织的这台电脑。' }}以后手动委派默认允许 AI 按目标选用，可随时取消。工作台模型可读取相关摘录。成功流程会形成技能，上传和提交仍需你确认。</p>
      <p v-if="editingId">重新保存会清除关联技能。</p>
      <p v-if="!personal && library.systems.length">如已为 WeTask 自动分配启用常用系统，变更后需重新核对授权。</p>
      <p v-if="validation" class="hint">{{ validation }}</p>
      <div class="row">
        <button type="button" class="primary" :disabled="locked || !!validation || !device" @click="apply">
          {{ busy ? '正在保存…' : '保存并授权' }}
        </button>
        <button type="button" :disabled="locked" @click="reset">取消</button>
      </div>
    </div>
    <div v-else-if="removal" class="grid edit" @keydown.esc.stop.prevent="!locked && reset()">
      <p v-if="removal.action === 'remove'">移除「{{ removal.label }}」并撤销授权？关联技能也会删除。</p>
      <p v-else>忘记「{{ removal.label }}」？已授权的系统不会移除，以后成功执行时可重新学习。</p>
      <p v-if="!personal">如已为 WeTask 自动分配启用常用系统，变更后需重新核对授权。</p>
      <div class="row">
        <button type="button" class="danger" :disabled="locked" @click="apply">
          {{ busy ? '正在处理…' : removal.action === 'remove' ? '确认移除' : '确认忘记' }}
        </button>
        <button type="button" :disabled="locked" @click="reset">取消</button>
      </div>
    </div>
    <template v-else>
      <div class="row">
        <button v-if="device" type="button" :disabled="locked || library.systems.length >= 32" @click="edit()">添加常用系统</button>
        <button type="button" :disabled="locked" @click="emit('refresh')">刷新列表</button>
      </div>
      <p v-if="!library.systems.length">{{ personal ? '保存常用网站并授权。' : '保存内网网址、会议纪要或 WeTask。' }}下次只说目标，AI 会按需选用。</p>
      <div v-for="item in library.systems" :key="item.id" class="item">
        <div class="row">
          <strong>{{ item.name }}</strong>
          <span v-if="!item.active" class="hint">需重新授权</span>
          <button v-if="device" type="button" :disabled="locked" @click="edit(item)">{{ item.active ? '编辑' : '重新授权' }}</button>
          <button type="button" class="danger" :disabled="locked" @click="removal = { action: 'remove', id: item.id, label: item.name }">移除</button>
        </div>
        <p>{{ item.purpose }} · {{ toolNames(item) }}</p>
        <p v-if="item.url" class="address">{{ item.url }}</p>
      </div>
      <details v-if="library.systems.length || library.skills.length">
        <summary>已学技能 · {{ library.skills.length }}</summary>
        <p>AI 会参考成功流程，根据当前页面重新判断。技能不会增加权限。</p>
        <div v-for="skill in library.skills" :key="skill.id" class="item">
          <div class="row">
            <strong>{{ skill.label }}</strong>
            <button type="button" :disabled="locked" @click="removal = { action: 'forget', id: skill.id, label: skill.label }">忘记</button>
          </div>
          <p>{{ skillSystems(skill) }} · {{ skill.steps }} 步 · {{ skill.uses }} 次 · {{ skill.updatedAt.slice(0, 10) }}</p>
        </div>
      </details>
      <p v-if="notice" role="status">{{ notice }}</p>
    </template>
    <p v-if="issue" role="alert">{{ issue }} 可取消操作后刷新列表。</p>
  </div>
</template>

<style scoped>
.library, .grid { display: grid; grid-template-columns: minmax(0,1fr); gap: 8px; overflow-wrap: anywhere; }
.edit { padding: 12px; background: var(--surface-subtle); border-radius: 8px; }
.row, .choices label { display: flex; align-items: center; flex-wrap: wrap; gap: 6px 10px; }
.choices { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(140px,100%),1fr)); }
.choices label, button, summary { min-height: 36px; cursor: pointer; }
input[type="checkbox"] { width: 16px; height: 16px; margin: 0; flex: none; }
input:not([type="checkbox"]), select { width: 100%; min-width: 0; min-height: 38px; border: 1px solid var(--line); padding: 6px 8px; border-radius: 7px; font: inherit; box-sizing: border-box; }
p { margin: 0; }
.item { border-top: 1px solid var(--line); padding-block: 6px; }
.item strong { margin-right: auto; }
.address { user-select: all; color: var(--text-muted, #52627a); }
.hint { color: var(--el-color-warning-dark-2, #834509); }
button { padding: 6px 8px; background: transparent; border: 0; color: var(--el-color-primary); font: inherit; }
button.primary { color: white; background: #1967c3; border-radius: 6px; }
button:disabled { opacity: .55; cursor: not-allowed; }
button.danger, [role="alert"] { color: #a53030; }
:is(summary,button,input,select):focus-visible { outline: 2px solid var(--el-color-primary); outline-offset: 2px; }
</style>
