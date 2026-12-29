<script setup lang="ts">
import { computed, defineAsyncComponent, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { Eye, Pencil, Columns2, Save, Bold, Italic, Heading2, List, Link, RefreshCw, Download, GitCompare, MoreHorizontal } from 'lucide-vue-next'
import { api } from '../api/client'
import CanvasTools from './CanvasTools.vue'
import { editedBody, renderedPassage, selectPassage, type Passage, type DraftEdit } from '../domain/assistantCanvas'
import { renderNativeSections, linkResourceReferences } from '../domain/nativeDocument'
import { ElDropdown, ElDropdownItem, ElDropdownMenu, ElMessageBox } from 'element-plus'
import { workSharing } from '../api/workSharing'

const props = defineProps<{ resourceId: string; kind: 'files' | 'deliverables'; requestedVersion?: number; projectId?: string; shareId?: string; canvas?: boolean }>()
const emit = defineEmits<{ saved: []; openReference: [href: string]; state: [state: { dirty: boolean; version: number; loading: boolean }] }>()
const content = ref(''), original = ref(''), version = ref(0), format = ref('markdown')
const mode = ref<'read' | 'edit' | 'split'>(props.canvas ? 'split' : 'read'), loading = ref(true), saving = ref(false), error = ref(''), notice = ref('')
const editor = ref<HTMLTextAreaElement>()
const actionMenu = ref<InstanceType<typeof ElDropdown>>()
const dirty = computed(() => content.value !== original.value)
const documentName = ref('document.md'), latest = ref<{ content: string; version: number } | null>(null), compareOpen = ref(false)
watch([dirty, version, loading], () => emit('state', { dirty: dirty.value, version: version.value, loading: loading.value }), { immediate: true })
const allowImages = ref(false)
type LinkSource={id:string;name:string;resourceType:string;currentVersion:number}
const references = ref<LinkSource[]>([])
const linked=ref<LinkSource>()
const DiagramPreview = defineAsyncComponent(() => import('./DiagramPreview.vue'))
const sections = computed(() => renderNativeSections(content.value, format.value, allowImages.value).map(section =>
  section.kind === 'html' ? { ...section, content: linkResourceReferences(section.content, references.value) } : section))
const draftKey = `finflow:document:${props.kind}:${props.resourceId}`
const canvasActive=computed(()=>!props.shareId && !props.requestedVersion && props.kind==='deliverables'
        && (props.canvas || format.value==='markdown' && documentName.value.endsWith('.md')))
const passage=ref<Passage>()
const editable=computed(()=>canvasActive.value && !loading.value && version.value>0 && !saving.value && !compareOpen.value)
watch([content,mode,version],()=>{ passage.value=undefined })
function sourceSelection(){
  const field=editor.value
  if (field && editable.value) passage.value=selectPassage(content.value,field.selectionStart,field.selectionEnd)
}
function renderedSelection(event:Event){
  if (!editable.value) return
  const selected=window.getSelection()
  if (!selected || !selected.rangeCount || !selected.toString().trim()) return
  if (!(event.currentTarget as HTMLElement).contains(selected.getRangeAt(0).commonAncestorContainer)) return
  passage.value=renderedPassage(content.value,selected.toString())
  notice.value=passage.value?'':'无法唯一定位这段文字，请在原文编辑区选择。'
}
function apply(change:DraftEdit){
  if (!editable.value) return
  try{
    content.value=editedBody(content.value,change)
    persist()
    error.value=''
    notice.value='已修改草稿，点击保存即可生成新版本。'
    void nextTick(()=>editor.value?.setSelectionRange(change.selection.start+change.text.length,change.selection.start+change.text.length))
  }catch(e){ error.value=e instanceof Error?e.message:'编辑失败' }
}
function restore(text:string,origin?:'review'){
  if (dirty.value || !editable.value) return
  content.value=text
  mode.value='split'
  persist()
  notice.value=origin==='review'?'已追加评审意见，请核对后再保存。':'已将历史版本恢复到草稿，保存后会生成新版本。'
}
let finishInline:(()=>void)|undefined
function inlineEdit(event:MouseEvent){
  if (!editable.value || finishInline) return
  const block=(event.target as HTMLElement).closest<HTMLElement>('p,h1,h2,h3,h4,h5,h6,td,th,li,strong,em')
  if (!block || block.closest('a,pre,.diagram-preview')) return
  const original=content.value
  const selection=!block.children.length && renderedPassage(original,block.textContent || '')
  if (!selection) {
    notice.value='这段文字有重复或嵌套格式，请在原文编辑区修改。'
    return
  }
  passage.value=undefined
  // Edit a single plain-text leaf. Never serialize clipboard HTML, URLs,
  // Markdown delimiters or a diagram back into the document.
  block.contentEditable='plaintext-only'
  block.focus()
  const cancel=(key:KeyboardEvent)=>{
    if (key.isComposing || !['Enter','Escape'].includes(key.key)) return
    key.preventDefault()
    key.stopPropagation()
    if (key.key==='Escape') block.textContent=selection.text
    block.blur()
  }
  finishInline=()=>{
    const text=block.innerText
    block.removeEventListener('keydown',cancel)
    block.removeEventListener('blur',finishInline!)
    block.removeAttribute('contenteditable')
    block.textContent=selection.text
    finishInline=undefined
    if (text!==selection.text) apply({original,selection,text})
  }
  block.addEventListener('keydown',cancel)
  block.addEventListener('blur',finishInline)
}
function persist() {
  if (!version.value || props.requestedVersion || props.shareId) return
  try {
    if (dirty.value) sessionStorage.setItem(draftKey, JSON.stringify({ content: content.value, version: version.value }))
    else sessionStorage.removeItem(draftKey)
  } catch { notice.value = '草稿暂存失败，请保存后再离开' }
}
async function load(restore = true) {
  loading.value = true; error.value = ''
  try {
    const doc = props.shareId ? await workSharing.document(props.shareId, props.resourceId, props.requestedVersion) : await api.nativeDocument(props.kind, props.resourceId, props.requestedVersion)
    content.value = original.value = doc.content; version.value = doc.version; format.value = doc.format; documentName.value = doc.name
    const draft = restore && !props.requestedVersion && !props.shareId ? sessionStorage.getItem(draftKey) : null
    if (draft) {
      const saved = JSON.parse(draft)
      if (typeof saved.content === 'string' && Number.isInteger(saved.version)) {
        content.value = saved.content; mode.value = 'split'
        if (saved.version !== version.value) {
          version.value = saved.version
          latest.value = { content: doc.content, version: doc.version }; compareOpen.value = true
          notice.value = '已恢复草稿，服务器已有新版本；请对照后合并，草稿不会被覆盖'
        } else notice.value = '已恢复未保存的草稿'
      }
    }
  } catch (e) { error.value = e instanceof Error ? e.message : '文档打开失败' }
  finally { loading.value = false }
}
async function save() {
  if (saving.value || loading.value || !dirty.value || props.requestedVersion || props.shareId) return
  saving.value = true; error.value = ''
  const submitted = content.value
  try {
    const doc = await api.saveNativeDocument(props.kind, props.resourceId, submitted, version.value)
    version.value = doc.version; original.value = doc.content; persist(); notice.value = '已保存新版本'; emit('saved')
  } catch (e) { error.value = e instanceof Error ? e.message : '保存失败'; persist(); await compareLatest() }
  finally { saving.value = false }
}
async function reload() {
  if (dirty.value) {
    if (props.canvas) {
      if (!window.confirm('放弃未提交修改并载入最新版本？')) return
    } else try { await ElMessageBox.confirm('放弃未提交修改并载入最新版本？', '重新载入文档', { confirmButtonText: '放弃修改并载入', cancelButtonText: '保留草稿', type: 'warning' }) } catch { return }
  }
  if (!props.requestedVersion && !props.shareId) sessionStorage.removeItem(draftKey)
  notice.value = ''; void load(false)
}
function downloadDraft() {
  const url = URL.createObjectURL(new Blob([content.value], { type: 'text/markdown;charset=utf-8' }))
  const link = document.createElement('a'); link.href = url; link.download = `${documentName.value.replace(/\.(md|markdown)$/i, '')}-${dirty.value ? 'draft' : 'v' + version.value}-${new Date().toISOString().replace(/[:.]/g, '-')}.md`; link.click()
  setTimeout(() => URL.revokeObjectURL(url), 1000)
}
async function compareLatest() {
  try { const doc = await api.nativeDocument(props.kind, props.resourceId); latest.value = doc; compareOpen.value = true }
  catch (e) { notice.value = e instanceof Error ? e.message : '无法获取最新版本，草稿已保留' }
}
function useLatestAsBase() {
  if (!latest.value) return
  original.value = latest.value.content; version.value = latest.value.version; compareOpen.value = false; persist()
  notice.value = '已保留编辑内容，请完成合并后保存为新版本'
}
function openLink(event: MouseEvent) {
  const anchor = (event.target as HTMLElement).closest('a')
  if (!anchor) return
  event.preventDefault()
  const href = anchor.getAttribute('href') || ''
  if (href.startsWith('#')) {
    const target = Array.from((event.currentTarget as HTMLElement).querySelectorAll('h1,h2,h3,h4,h5,h6')).find(h => '#' + (h.textContent || '').trim().toLowerCase().replace(/\s+/g, '-') === decodeURI(href))
    target?.scrollIntoView({ block: 'start', behavior: 'smooth' }); return
  }
  if (/^https?:\/\//i.test(href)) window.open(href, '_blank', 'noopener,noreferrer')
  else if ((href && !/^[a-z][a-z0-9+.-]*:/i.test(href)) || href.startsWith('resource:')) {
    if (!props.canvas) { emit('openReference', href); return }
    linked.value=undefined
    const raw=href.replace(/^resource:/,'').split('#')[0]?.split('/').at(-1) || ''
    let key=''
    try { key=decodeURIComponent(raw) } catch { notice.value='引用地址无效。'; return }
    const found=references.value.filter(item=>item.id===key || item.name===key)
    if (found.length!==1 || !found[0] || !(found[0].resourceType.endsWith('_FILE') || found[0].resourceType==='DELIVERABLE')) {
      notice.value='未找到唯一可下载的项目资料，请从资料列表核对。'
      return
    }
    linked.value=found[0]
  }
  else notice.value = '此链接类型不支持在平台打开'
}
function insert(before: string, after = '') {
  const node = editor.value
  if (!node) return
  const start = node.selectionStart, end = node.selectionEnd
  content.value = content.value.slice(0, start) + before + content.value.slice(start, end) + after + content.value.slice(end)
  persist(); node.focus()
}
function beforeUnload(event: BeforeUnloadEvent) { finishInline?.(); if (dirty.value) { persist(); event.preventDefault(); event.returnValue = '' } }
onMounted(() => {
  void load(); window.addEventListener('beforeunload', beforeUnload)
  if (props.projectId && !props.shareId) void api.getProjectWorkspace(props.projectId).then(w => { references.value = w.resources }).catch(() => { notice.value = '引用名称暂未同步，可稍后重新打开' })
})
onBeforeUnmount(() => { finishInline?.(); persist(); window.removeEventListener('beforeunload', beforeUnload) })
</script>

<template>
  <section class="native-document" :class="{canvas:canvasActive}" :data-mode="mode" aria-label="原生文档">
    <header class="native-toolbar">
      <nav v-if="!requestedVersion && !shareId" aria-label="文档模式"><button v-for="item in [{id:'read',title:'阅读',icon:Eye},{id:'edit',title:'编辑',icon:Pencil},{id:'split',title:'编辑与预览',icon:Columns2}]" :key="item.id" :title="item.title" :aria-label="item.title" :aria-pressed="mode === item.id" @click="mode = item.id as typeof mode"><component :is="item.icon" :size="17"/></button></nav>
      <span>{{ loading ? '正在打开' : `第 ${version} 版 · ${dirty ? '有未提交修改 · 草稿暂存于本标签页' : '已保存'}` }}</span>
      <div class="native-tools">
        <button :title="requestedVersion ? '重新载入当前版本' : '重新载入最新版本'" :aria-label="requestedVersion ? '重新载入当前版本' : '重新载入最新版本'" :disabled="saving || loading" @click="reload"><RefreshCw :size="17"/></button>
        <button v-if="!requestedVersion && !shareId" title="保存" aria-label="保存文档" :disabled="!dirty || saving || loading" @click="save"><Save :size="17"/></button>
        <button :title="dirty ? '下载草稿' : '下载文档'" :aria-label="dirty ? '下载草稿' : '下载文档'" :disabled="loading" @click="downloadDraft"><Download :size="17"/></button>
        <button v-if="canvas" title="比较服务器版本" aria-label="比较服务器版本" :disabled="loading || saving"
          @click="compareLatest"><GitCompare :size="17"/></button>
        <ElDropdown v-else-if="!shareId" ref="actionMenu" trigger="click" placement="bottom-end" :show-arrow="false">
          <button type="button" title="更多文档操作" aria-label="更多文档操作" @keydown.esc="actionMenu?.handleClose()"><MoreHorizontal :size="17"/></button>
          <template #dropdown>
            <ElDropdownMenu class="native-action-menu">
              <ElDropdownItem :icon="GitCompare" :disabled="loading" @click="compareLatest">比较服务器版本</ElDropdownItem>
              <slot v-if="!requestedVersion" name="actions" />
            </ElDropdownMenu>
          </template>
        </ElDropdown>
      </div>
    </header>
    <CanvasTools v-if="canvasActive && version && !compareOpen && !loading" :id="resourceId"
      :version="version" :body="content" :passage="passage" :dirty="dirty" :disabled="!editable"
      @edit="apply" @restore="restore" @clear="passage=undefined" />
    <section v-if="compareOpen && latest" class="version-comparison"><strong>服务器第 {{ latest.version }} 版 / {{ requestedVersion ? `引用的第 ${requestedVersion} 版` : '当前编辑内容' }}</strong><div><pre>{{ latest.content }}</pre><textarea v-model="content" :readonly="!!requestedVersion" aria-label="合并后的内容" @input="persist" /></div><button v-if="!requestedVersion && !shareId" class="merge-action" @click="useLatestAsBase">保留编辑内容，基于此版本合并</button><button class="merge-action" @click="compareOpen = false">关闭对比</button></section>
    <p v-if="/!\[.*?\]\(/.test(content) && !allowImages" class="native-message">文档含图片，载入会请求图片来源地址。<button class="load-images" @click="allowImages = true">载入图片</button></p>
    <p v-if="canvas && linked" class="native-message">
      <a :href="'/api/'+(linked.resourceType==='DELIVERABLE'?'deliverables':'files')+'/'+encodeURIComponent(linked.id)+'/download?version='+linked.currentVersion" download>
        下载项目中第 {{ linked.currentVersion }} 版 · {{ linked.name }}
      </a>
      <button type="button" aria-label="收起引用" @click="linked=undefined">×</button>
    </p>
    <p v-if="error" class="native-message error" role="alert">{{ error }}</p><p v-if="notice" class="native-message" role="status">{{ notice }}</p>
    <div v-if="loading" class="native-message">正在打开文档…</div>
    <div v-else-if="version" class="native-body" :data-mode="mode">
      <div v-if="mode !== 'read'" class="native-source">
        <nav aria-label="格式工具"><button title="加粗" @click="insert('**','**')"><Bold :size="16"/></button><button title="斜体" @click="insert('*','*')"><Italic :size="16"/></button><button title="标题" @click="insert('\n## ')"><Heading2 :size="16"/></button><button title="列表" @click="insert('\n- ')"><List :size="16"/></button><button title="链接" @click="insert('[','](https://)')"><Link :size="16"/></button></nav>
        <textarea ref="editor" v-model="content" :disabled="saving" aria-label="Markdown 原文" spellcheck="false" @input="persist" @select="sourceSelection" @keyup="sourceSelection" @pointerup="sourceSelection" @keydown.ctrl.s.prevent="save" @keydown.meta.s.prevent="save" />
      </div>
      <article v-if="mode !== 'edit'" class="native-rendered" @click="openLink" @pointerup="renderedSelection" @dblclick="inlineEdit">
        <template v-for="(section, index) in sections" :key="index">
          <DiagramPreview v-if="section.kind === 'mermaid'" kind="mermaid" :source="section.content" />
          <div v-else v-html="section.content" />
        </template>
      </article>
    </div>
  </section>
</template>

<style scoped>
.native-tools { display: flex; align-items: center; gap: 4px; margin-left: auto; }
.native-action-menu :deep(.el-dropdown-menu__item) { min-height: 36px; font-size: var(--font-control, 14px); }
.native-action-menu :deep(.native-delete) { color: #b42318; }
.native-document{container: native-document / inline-size;display:flex;flex-direction:column;flex:1;min-height:0;min-width:0;background:#fff;color:#24292f;overflow:hidden}
.native-toolbar,.native-source nav{display:flex;gap:8px;align-items:center;padding:8px 12px;border-bottom:1px solid #d8dee4;flex-wrap:wrap}
.native-toolbar nav{display:flex;gap:4px;flex-shrink:0}.native-toolbar > span{flex:1;min-width:0;font-size:12px;color:#57606a;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
button{display:inline-flex;align-items:center;justify-content:center;width:32px;height:32px;border:1px solid transparent;background:transparent;border-radius:4px;color:inherit;cursor:pointer}button:hover,button[aria-pressed=true]{background:#e7f2ed;color:#176a49}button:disabled{opacity:.4;cursor:default}
.native-body{display:grid;grid-template-columns:minmax(0,1fr);flex:1;min-height:0;overflow:auto}.native-body[data-mode=split]{grid-template-columns:minmax(0, 0.9fr) minmax(0, 1.1fr)}
.native-source{display:flex;flex-direction:column;min-width:0;min-height:0;overflow:hidden;border-right:1px solid #d8dee4}.native-source textarea{flex:1;width:100%;height:0;min-height:0;overflow:auto;resize:none;border:0;outline:none;padding:18px 18px 32px;box-sizing:border-box;font:13px/1.7 ui-monospace,monospace;white-space:pre-wrap;overflow-wrap:anywhere;background:#f7f9fa;color:#24292f}
.native-toolbar,.native-source nav,.native-message{flex-shrink:0}
.native-body{grid-template-rows:minmax(0,1fr)}
.native-rendered{min-height:0;scroll-padding-bottom:24px}
.native-rendered{padding:24px;min-width:0;overflow:auto;overflow-wrap:anywhere;line-height:1.75;font-size:14px}.native-rendered :deep(h1){font-size:26px}.native-rendered :deep(h2){font-size:21px}.native-rendered :deep(h3){font-size:17px}.native-rendered :deep(pre){padding:14px;background:#f1f4f7;overflow:auto;white-space:pre;border-radius:4px}.native-rendered :deep(table){display:block;overflow:auto;border-collapse:collapse}.native-rendered :deep(th),.native-rendered :deep(td){padding:8px 12px;border:1px solid #d8dee4}.native-rendered :deep(blockquote){margin-left:0;border-left:3px solid #208761;padding-left:16px;color:#57606a}.native-rendered :deep(a){color:#0969da}.native-message{font-size:12px;padding:8px 12px;margin:0;background:#f0f6ff}.native-message.error{color:#b42318;background:#fff0ee}
.native-rendered :deep(.diagram-preview){min-height:0;padding:12px 0;max-width:100%;background:transparent}
.native-rendered :deep(.diagram-canvas){min-width:0;min-height:120px;padding:16px;overflow:auto}
.native-rendered :deep(.diagram-canvas svg){width:100%;max-height:65vh;object-fit:contain}
.canvas .native-rendered :deep([contenteditable]){outline:2px solid #2063b0;outline-offset:3px;white-space:pre-wrap}
.canvas .native-toolbar button,.canvas .native-source button{min-width:36px;min-height:36px}
.canvas .native-toolbar{gap:4px;padding-inline:8px}
.canvas .native-toolbar nav,.canvas .native-tools{gap:2px}
.canvas .native-rendered :deep([contenteditable]){cursor:text}
.canvas .native-source textarea:focus-visible{outline:2px solid #215fc8;outline-offset:-2px}
.canvas .version-comparison{max-height:45%;overflow:auto}
.canvas .native-source textarea{font-size:var(--font-body,14px)}
.canvas .native-source nav{flex-wrap:nowrap;overflow:auto}
.canvas .native-message{max-height:12%;overflow:auto;overflow-wrap:anywhere}
.canvas .native-message a{font-size:var(--font-body,14px);text-decoration:underline}
@container native-document (max-width: 700px) {
  .native-body[data-mode=split] {
    grid-template-columns: minmax(0, 1fr);
    grid-template-rows: repeat(2, minmax(0, 1fr));
  }
  .native-body[data-mode=split] .native-source {
    border-right: 0;
    border-bottom: 1px solid #d8dee4;
  }
  .native-rendered { padding: 16px; }
  .native-toolbar > span { flex-basis: 7em; white-space: normal; }
}
@container native-document (max-width: 390px) {
  .native-toolbar > span { order: 1; flex-basis: 100%; }
}
</style>
