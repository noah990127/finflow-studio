<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import { Pencil, Plus, X } from 'lucide-vue-next'
import { request } from '../api/client'
import {
  availableTemplates, queryTools, suggestMember, checkMember, draftFor, maxMembers, maxSelected, memberInput, selectMember, validSelection,
  type Crew, type MemberDraft, type Role,
} from '../domain/agentCrew'

const props = defineProps<{ selected?: Crew[]; goal?: string; team?: boolean; quickPrepare?: boolean; manageOnly?: boolean }>()
const emit = defineEmits<{ choose: [members: Crew[]]; prepare: [member: Crew]; updated: [members: Crew[]]; close: [] }>()
const url = '/api/assistant/crews'
const controller = new AbortController()
const { signal } = controller
const dialog = ref<HTMLDialogElement>()
const body = ref<HTMLElement>()
const cancel = ref<HTMLButtonElement>()
const saved = ref<Crew[]>([])
const selected = ref<Crew[]>([...(props.selected ?? [])])
const loaded = ref(false)
const busy = ref(false)
const error = ref('')
const confirm = ref<'back' | 'close' | 'delete'>()
const full = computed(() => saved.value.length >= maxMembers)
const limit = computed(() => selected.value.length >= maxSelected)
const search = ref('')
const visible = computed(() => saved.value.filter(item => item.name.toLowerCase().includes(search.value.trim().toLowerCase())))
const templates = computed(() => availableTemplates(saved.value))
const draft = ref<MemberDraft>()
const original = ref<MemberDraft>()
const suggested = computed(() => !props.manageOnly && props.goal ? suggestMember(props.goal, saved.value) : undefined)
const dirty = computed(() => draft.value && (original.value?.name !== draft.value.name ||
  original.value?.instructions !== draft.value.instructions ||
  original.value?.queryTools?.join() !== draft.value.queryTools?.join() ||
  original.value?.deliverable !== draft.value.deliverable || original.value?.acceptance !== draft.value.acceptance))
const stale = computed(() => draft.value?.id && !saved.value.some(item =>
  item.id === draft.value?.id && item.version === draft.value.version))
const invalid = computed(() => {
  if (!draft.value) return ''
  if (limit.value && !selected.value.some(item => item.id === draft.value?.id))
    return '一次最多选用 ' + maxSelected + ' 位成员，请先取消选择一位。'
  return checkMember(draft.value, saved.value)
})

async function load() {
  const list = await request<Crew[]>(url, { signal })
  if (signal.aborted) return
  saved.value = list
  loaded.value = true
  const valid = validSelection(selected.value, list)
  if (valid.length !== selected.value.length) {
    selected.value = valid
    error.value = '部分成员已变更或删除，请重新核对选择。'
  }
  const active = props.selected ?? []
  const remaining = validSelection(active, list)
  if (remaining.length !== active.length) emit('updated', remaining)
}

async function perform(operation: () => Promise<void>) {
  if (busy.value) return
  error.value = ''
  busy.value = true
  try {
    await operation()
  } catch (e) {
    if (signal.aborted) return
    error.value = e instanceof Error ? e.message : '操作未完成，请稍后重试。'
    const status = (e as { status?: number }).status
    if (loaded.value && (!status || status === 409)) {
      // A lost response might already have committed. Recheck without replacing the local draft.
      try { await load() } catch { /* Keep the original failure visible. */ }
    }
  } finally {
    busy.value = false
  }
}
onMounted(() => {
  dialog.value?.showModal()
  void perform(load)
})
onBeforeUnmount(() => {
  controller.abort()
  dialog.value?.close()
})

function order(id: string) {
  return selected.value.findIndex(member => member.id === id) + 1
}

function toggle(member: Crew) {
  error.value = ''
  selected.value = order(member.id)
    ? selected.value.filter(item => item.id !== member.id)
    : selectMember(selected.value, member)
}

function choose(members: Crew[]) {
  if (busy.value) return
  emit('choose', members)
  emit('close')
}

function focus(selector: string) {
  void nextTick(() => body.value?.querySelector<HTMLElement>(selector)?.focus())
}

function restrictTools() {
  if (draft.value) draft.value.queryTools = draft.value.queryTools ? undefined : Object.keys(queryTools)
}

function edit(member?: Crew) {
  error.value = ''
  original.value = draftFor(member)
  draft.value = { ...original.value }
  focus('.member-name')
}

function exit(action: 'back' | 'close' | 'delete') {
  if (busy.value && loaded.value) return
  if (confirm.value) {
    confirm.value = undefined
    focus('.member-name')
  } else if (action === 'delete' || dirty.value) {
    confirm.value = action
    void nextTick(() => cancel.value?.focus())
  } else if (action === 'close') emit('close')
  else back()
}

function back() {
  error.value = ''
  search.value = ''
  draft.value = original.value = undefined
  if (body.value) body.value.scrollTop = 0
  focus('.pick')
}

function accept() {
  const action = confirm.value
  confirm.value = undefined
  if (action === 'close') emit('close')
  else if (action === 'back') back()
  else if (action === 'delete' && draft.value?.id) {
    const { id, version } = draft.value
    void perform(async () => {
      await request(url + '/' + encodeURIComponent(id) + '?version=' + version, { method: 'DELETE', signal })
      if (signal.aborted) return
      saved.value = saved.value.filter(item => item.id !== id)
      selected.value = selected.value.filter(item => item.id !== id)
      if (props.selected?.some(item => item.id === id)) emit('updated', props.selected.filter(item => item.id !== id))
      back()
    })
  }
}

function save(template?: Role) {
  const value: MemberDraft | undefined = template ? { ...template, version: 0 } : draft.value
  if (!value || invalid.value || stale.value || confirm.value || (template && (full.value || limit.value))) return
  const existing = saved.value.find(item => item.id === value.id)
  if (existing && !dirty.value) {
    selected.value = selectMember(selected.value, existing)
    return back()
  }
  void perform(async () => {
    const result = await request<Crew>(url, { method: 'POST', body: JSON.stringify(memberInput(value)), signal })
    if (signal.aborted) return
    saved.value = [result, ...saved.value.filter(item => item.id !== result.id)]
    if (!props.manageOnly) selected.value = selectMember(selected.value, result)
    if (props.selected?.some(item => item.id === result.id)) emit('updated', selectMember(props.selected, result))
    back()
  })
}
</script>

<template>
  <dialog ref="dialog" class="ux-surface crew-editor" aria-label="AI 成员" @cancel.prevent="exit('close')">
    <header>
      <h2 class="ux-section-title">AI 成员</h2>
      <button class="icon" type="button" aria-label="关闭成员设置" :disabled="busy && loaded" @click="exit('close')"><X :size="18"/></button>
    </header>
    <div ref="body" class="body" :aria-busy="busy" :inert="!!confirm || busy">
      <template v-if="!draft">
        <p v-if="manageOnly">写清每位成员擅长的任务和交付要求。已开启自动分配的组织会从你保存的成员中选人。</p>
        <p v-else>可选 1 到 {{ maxSelected }} 位成员，按顺序接力。选好后核对任务和工具范围，点「开始协作」才执行。</p>
        <p v-if="!loaded && busy" role="status">正在读取成员…</p>
        <template v-if="loaded">
          <section v-if="suggested && !selected.length" class="recommendation">
            <p>按当前目标匹配到「{{ suggested.name }}」</p>
            <button type="button" class="plain" @click="choose([suggested])">使用推荐成员</button>
            <template v-if="quickPrepare">
              <p>可直接按任务说明和验收标准准备成果。仅用任务信息，不读取其他资料，不提交验收。</p>
              <button type="button" class="primary" @click="emit('prepare', suggested)">授权 {{ suggested.name }} 本次直接准备成果</button>
            </template>
          </section>
          <div class="heading">
            <h3 class="ux-section-title">我的成员</h3>
            <button type="button" class="primary" :disabled="full || limit" @click="edit()">
              <Plus :size="16"/>自定义成员
            </button>
          </div>
          <p v-if="full">已保存 {{ maxMembers }} 位成员。如需新建，请先删除不再使用的成员。</p>
          <input v-if="saved.length > 6 || search" v-model="search" type="search" aria-label="查找成员" placeholder="输入成员名称"/>
          <p v-if="!saved.length">你的 AI 成员只对你可见。</p>
          <p v-else-if="!visible.length">没有找到匹配的成员，请更换名称重试。</p>
          <section v-for="item in visible" :key="item.id" class="entry" :class="{ selected: order(item.id) }">
            <button type="button" class="pick" :aria-label="(manageOnly ? '编辑 ' : order(item.id) ? '取消选择 ' : '选择 ') + item.name"
              :aria-pressed="manageOnly ? undefined : !!order(item.id)" :disabled="limit && !order(item.id)"
              @click="manageOnly ? edit(item) : toggle(item)">
              <span v-if="!manageOnly" class="marker" aria-hidden="true">{{ order(item.id) || '' }}</span>
              <span class="summary">
                <strong>{{ item.name }}</strong>
                <span class="preview">{{ item.roles[0].instructions }}</span>
              </span>
              <Pencil v-if="manageOnly" :size="16" aria-hidden="true"/>
            </button>
            <button v-if="!manageOnly" type="button" class="icon" :aria-label="'编辑 ' + item.name" title="查看职责或编辑成员" @click="edit(item)">
              <Pencil :size="16"/>
            </button>
          </section>
          <template v-if="!full && templates.length && !search">
            <h3 class="ux-section-title">添加常用成员</h3>
            <p>点一下即可保存{{ manageOnly ? '' : '并选中' }}，之后可编辑职责。</p>
            <button v-for="template in templates" :key="template.name" class="entry add" type="button" :disabled="limit"
              :title="template.instructions" :aria-label="'添加 ' + template.name" @click="save(template)">
              <span class="summary"><strong>{{ template.name }}</strong><span>{{ template.summary }}</span></span>
              <Plus :size="18"/>
            </button>
          </template>
        </template>
      </template>
      <fieldset v-else :disabled="busy" @input="error = ''">
        <label>成员名称
          <input class="member-name" v-model="draft.name" maxlength="32" placeholder="例如，项目复盘助手" autocomplete="off"/>
        </label>
        <label>职责
          <textarea v-model="draft.instructions" rows="7" maxlength="1200" aria-label="职责"
            placeholder="例如，从工作记录中找出进度偏差及原因。输出一页复盘建议，原文未说明的原因标为待确认。"/>
        </label>
        <label><input type="checkbox" :checked="!!draft.queryTools" @change="restrictTools"/>限制手动委派的主题查询工具</label>
        <template v-if="draft.queryTools">
          <label v-for="(name, key) in queryTools" :key="key">
            <input v-model="draft.queryTools" type="checkbox" :value="key"/>{{ name }}
          </label>
          <p>未勾选的来源不能用于本次成员的主题查询。实际使用仍需本人授权。浏览器和自动分配另行授权。</p>
        </template>
        <label>预期交付（选填）
          <textarea v-model="draft.deliverable" rows="2" maxlength="400" placeholder="例如，按项目分组的进度表、风险摘要。"/>
        </label>
        <label>验收标准（选填）
          <textarea v-model="draft.acceptance" rows="3" maxlength="600" placeholder="例如，每项进度标明工单号和版本，缺少依据的标注待核实。"/>
        </label>
        <p>写明要做什么、如何判断和希望得到的结果。请勿填写口令、密钥或其他敏感信息。</p>
        <button v-if="draft.id && !stale" type="button" class="plain danger" @click="exit('delete')">删除成员</button>
      </fieldset>
    </div>
    <footer>
      <template v-if="confirm">
        <p role="alert">{{ confirm === 'delete' ? '确认删除「' + original?.name + '」？删除后无法恢复。' : '改动尚未保存，确定放弃吗？' }}</p>
        <div class="actions">
          <button ref="cancel" type="button" @click="exit('back')">继续编辑</button>
          <button class="danger" type="button" @click="accept">{{ confirm === 'delete' ? '确认删除' : '放弃修改' }}</button>
        </div>
      </template>
      <template v-else>
        <p v-if="!busy && stale" role="alert">这位成员已变更或删除。可先复制未保存的职责，再返回查看最新列表。</p>
        <p v-else-if="error" role="alert">{{ error }}</p>
        <p v-else-if="invalid" role="status">{{ invalid }}</p>
        <div v-if="draft" class="actions">
          <button type="button" :disabled="busy" @click="exit('back')">返回</button>
          <button class="primary" type="button" :disabled="busy || !!invalid || !!stale" @click="save()">{{ busy ? '正在处理…' : manageOnly ? '保存成员' : '保存并选中' }}</button>
        </div>
        <div v-else-if="manageOnly" class="actions">
          <button v-if="!loaded && !busy" type="button" @click="perform(load)">重试</button>
          <button type="button" class="primary" :disabled="busy" @click="exit('close')">完成</button>
        </div>
        <template v-else>
          <p v-if="selected.length" class="order" role="status">已选 {{ selected.length }} 位 · {{ selected.map(item => item.name).join(' → ') }}</p>
          <p v-if="selected.length > 1" class="ux-caption">取消选择后重新选中，可将该成员移至最后。</p>
          <div class="actions">
            <button type="button" class="plain" :disabled="busy" @click="choose([])">{{ team ? '取消委派' : '使用普通助手' }}</button>
            <button v-if="!loaded && !busy" type="button" @click="perform(load)">重试</button>
            <button v-else class="primary" type="button" :disabled="!loaded || busy || !selected.length" @click="choose(selected)">使用所选成员</button>
          </div>
        </template>
      </template>
    </footer>
  </dialog>
</template>

<style scoped>
.crew-editor {
  width: min(580px, calc(100vw - 24px)); max-width: none; max-height: min(840px, calc(100dvh - 24px));
  padding: 0; box-sizing: border-box; overflow: hidden; border: 1px solid #d5deea;
  border-radius: 12px; box-shadow: 0 16px 48px #14223c2b; color: var(--text-body); background: white;
}
.crew-editor[open] { display: flex; flex-direction: column; }
.crew-editor::backdrop { background: #17263a57; }
header, .heading, .actions, .entry { display: flex; align-items: center; gap: 8px; }
header, .heading, .actions { justify-content: space-between; flex-wrap: wrap; }
header, footer { padding: 12px 20px; flex: none; }
header { border-bottom: 1px solid #e1e8f1; }
footer { border-top: 1px solid #e1e8f1; max-height: 35dvh; overflow: auto; }
.body, fieldset, footer, label { display: flex; flex-direction: column; gap: 8px; }
.body { min-height: 0; overflow: auto; overscroll-behavior: contain; padding: 16px 20px; scroll-padding-block: 16px; }
.body > :is(.heading, h3) { margin-top: 8px; }
.body > * { flex: none; }
p { margin: 0; overflow-wrap: anywhere; color: #50647b; }
.order { color: #1e559d; max-height: 65px; overflow: auto; flex: none; }
button {
  display: inline-flex; justify-content: center; align-items: center; gap: 6px;
  min-height: 36px; border: 1px solid #d6e0ed; background: white; border-radius: 8px;
  padding: 6px 12px; cursor: pointer; color: #31567e; text-align: left;
}
button:hover:not(:disabled) { background: var(--surface-hover); }
button.primary { background: #215fc8; border-color: #215fc8; color: white; }
button.primary:hover:not(:disabled) { background: #184da8; }
button.icon, button.plain { border: none; padding: 6px; }
button.icon { min-width: 36px; flex: none; }
button:disabled { opacity: .48; cursor: default; }
:is(button, input, textarea):focus-visible { outline: 2px solid #215fc8; outline-offset: 1px; }
.danger, [role=alert] { color: #ad3038; }
.entry { border: 1px solid #dce4ee; border-radius: 8px; padding-right: 8px; width: 100%; box-sizing: border-box; }
.entry.selected { background: #f1f6ff; border-color: #8eb3ee; }
.pick, .add { min-width: 0; padding: 12px; gap: 12px; }
.pick { flex: 1; border: none; justify-content: flex-start; background: transparent; }
.add { justify-content: space-between; }
.summary { display: grid; gap: 4px; min-width: 0; color: #53677e; overflow-wrap: anywhere; }
.preview { display: -webkit-box; -webkit-box-orient: vertical; -webkit-line-clamp: 2; overflow: hidden; }
strong { font-weight: 600; color: var(--text-strong); }
.marker { display: grid; place-items: center; flex: none; min-width: 23px; height: 23px; border: 1px solid #c1d0de; border-radius: 50%; }
.selected .marker { background: #215fc8; border-color: #215fc8; color: white; }
svg { flex: none; }
fieldset { min-width: 0; padding: 0; margin: 0; border: none; gap: 12px; }
fieldset button { align-self: flex-start; }
input, textarea {
  box-sizing: border-box; width: 100%; min-width: 0; padding: 8px 10px; background: white;
  border: 1px solid #c4d0df; border-radius: 7px; color: var(--text-strong); resize: vertical;
}
@media (max-width: 460px) {
  header, footer, .body { padding: 12px; }
  .entry { gap: 4px; padding-right: 4px; }
  .pick, .add { padding: 10px; gap: 8px; }
}
.recommendation { padding:10px; background:#f5f8fc; border-radius:8px; display:grid; gap:8px; justify-items:start }
fieldset input[type=checkbox] { width:16px; height:16px; margin-right:6px; vertical-align:middle }
</style>
