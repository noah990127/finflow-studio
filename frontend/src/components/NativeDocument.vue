<script setup lang="ts">
import { computed, defineAsyncComponent, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { Eye, Pencil, Columns2, Save, Bold, Italic, Heading2, List, Link, RefreshCw, Download, GitCompare, MoreHorizontal } from 'lucide-vue-next'
import { api } from '../api/client'
import CanvasTools from './CanvasTools.vue'
import DocumentComparison from './DocumentComparison.vue'
import { editedBody, renderedPassage, selectPassage, type Passage, type DraftEdit } from '../domain/assistantCanvas'
import { renderNativeSections, linkResourceReferences } from '../domain/nativeDocument'
import { ElDropdown, ElDropdownItem, ElDropdownMenu, ElMessageBox } from 'element-plus'
import { workSharing } from '../api/workSharing'

const props = defineProps<{ resourceId: string; kind: 'files' | 'deliverables'; requestedVersion?: number; projectId?: string; shareId?: string; canvas?: boolean; initialSelection?: string }>()
const emit = defineEmits<{ saved: []; openReference: [href: string]; state: [state: { dirty: boolean; version: number; loading: boolean; saving: boolean; recoverable: boolean }] }>()
const content = ref(''), original = ref<string>(), version = ref(0), format = ref('markdown')
const mode = ref<'read' | 'edit' | 'split'>(props.canvas ? 'split' : 'read'), loading = ref(true), saving = ref(false), error = ref(''), notice = ref('')
const editor = ref<HTMLTextAreaElement>()
const actionMenu = ref<InstanceType<typeof ElDropdown>>()
const dirty = computed(() => !!version.value && content.value !== original.value)
const readOnly = computed(() => !!props.requestedVersion || !!props.shareId)
const comparing = ref(false), cacheError = ref(''), previousDraft = ref<string>()
const documentName = ref('document.md'), latest = ref<{ content: string; version: number } | null>(null), compareOpen = ref(false)
const conflict = computed(() => !!latest.value && latest.value.version > version.value)
const locked = computed(() => loading.value || saving.value || comparing.value || compareOpen.value)
watch([dirty, version, loading, saving, cacheError], () => emit('state', {
  dirty:dirty.value, version:version.value, loading:loading.value, saving:saving.value, recoverable:!cacheError.value,
}), { immediate: true })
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
const editable=computed(()=>canvasActive.value && version.value>0 && !locked.value && !conflict.value)
watch([content,mode,version],()=>{ passage.value=undefined })
function sourceSelection(){
  const field=editor.value
  if (field && editable.value) passage.value=selectPassage(content.value,field.selectionStart,field.selectionEnd)
}
function renderedSelection(event:Event){
  if (!editable.value || finishInline) return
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
  if (!version.value || readOnly.value || loading.value) return
  try {
    if (dirty.value) sessionStorage.setItem(draftKey, JSON.stringify({ content: content.value, version: version.value }))
    else sessionStorage.removeItem(draftKey)
    cacheError.value=''
  } catch { cacheError.value = '本标签页暂存失败，离开前请保存或下载草稿。' }
}
// Type, paste and native undo must persist the updated model, not the value
// before the browser dispatched its input event.
watch(content,()=>{ if (!loading.value) persist() },{flush:'sync'})
async function load(restore = true) {
  loading.value = true; error.value = ''
  try {
    const doc = props.shareId ? await workSharing.document(props.shareId, props.resourceId, props.requestedVersion) : await api.nativeDocument(props.kind, props.resourceId, props.requestedVersion)
    let saved:{content:string;version:number}|undefined
    if (restore && !readOnly.value) {
      try {
        const raw=sessionStorage.getItem(draftKey)
        if (raw) {
          const parsed=JSON.parse(raw)
          if (typeof parsed?.content!=='string' || !Number.isSafeInteger(parsed.version) || parsed.version<1 || parsed.version>doc.version)
            throw new Error('草稿版本异常')
          saved=parsed
        }
      } catch { cacheError.value='无法读取本标签页草稿。请检查浏览器存储，当前打开的是服务器版本。' }
    }
    let base:string|undefined=doc.content
    const stale=saved && saved.version!==doc.version && saved.content!==doc.content
    if (saved && stale) {
      try { base=(await api.nativeDocument(props.kind,props.resourceId,saved.version)).content }
      catch { base=undefined } // Keep both copies. No guessed common ancestor.
    }
    format.value=doc.format; documentName.value=doc.name
    version.value=stale && saved?saved.version:doc.version
    content.value=saved?.content??doc.content
    original.value=base
    latest.value=stale?doc:null
    compareOpen.value=!!stale
    if (saved && dirty.value) {
      mode.value='split'
      notice.value=stale?'已找回本地草稿，核对后再保存。':'已恢复未保存的草稿'
    }
    if (!readOnly.value && (!restore || (saved && !dirty.value))) {
      try { sessionStorage.removeItem(draftKey); cacheError.value='' }
      catch { cacheError.value='清除旧草稿失败，请在下次打开时核对版本。' }
    }
  } catch (e) { error.value = e instanceof Error ? e.message : '文档打开失败' }
  finally { loading.value = false }
  if (props.canvas && restore && props.initialSelection && !error.value) {
    await nextTick()
    if (!editable.value) return
    const match=renderedPassage(content.value,props.initialSelection)
    if(!match){
      notice.value='当前版本无法唯一定位选段，请在左侧原文重新选取。'
      return
    }
    editor.value?.focus()
    editor.value?.setSelectionRange(match.start,match.end)
    passage.value=match
  }
}
async function save() {
  if (!version.value || locked.value || !dirty.value || readOnly.value || conflict.value) return
  saving.value = true; error.value = ''; notice.value=''
  const submitted = content.value
  try {
    const doc = await api.saveNativeDocument(props.kind, props.resourceId, submitted, version.value)
    version.value = doc.version; original.value = doc.content; persist(); notice.value = '已保存新版本'; emit('saved')
  } catch (e) {
    error.value = e instanceof Error ? e.message : '保存失败'
    persist()
    await compareLatest(true)
  } finally { saving.value = false }
}
async function reload() {
  if (locked.value) return
  if (dirty.value) {
    if (props.canvas) {
      if (!window.confirm('放弃未提交修改并载入最新版本？')) return
    } else try { await ElMessageBox.confirm('放弃未提交修改并载入最新版本？', '重新载入文档', { confirmButtonText: '放弃修改并载入', cancelButtonText: '保留草稿', type: 'warning' }) } catch { return }
  }
  // Only drop the cache after a successful read. Offline reloads are common.
  notice.value = ''; void load(false)
}
function downloadDraft(text=content.value, label=dirty.value ? 'draft' : 'v' + version.value) {
  const url = URL.createObjectURL(new Blob([text], { type: 'text/markdown;charset=utf-8' }))
  const link = document.createElement('a'); link.href = url; link.download = `${documentName.value.replace(/\.(md|markdown)$/i, '')}-${label}-${new Date().toISOString().replace(/[:.]/g, '-')}.md`; link.click()
  setTimeout(() => URL.revokeObjectURL(url), 1000)
}
async function compareLatest(afterFailure=false) {
  if (!version.value || comparing.value || props.shareId || (locked.value && !afterFailure)) return
  comparing.value=true
  try {
    const doc = await api.nativeDocument(props.kind, props.resourceId)
    if (afterFailure && doc.version===version.value) return
    if (doc.version<version.value) throw new Error('服务器版本尚未同步，请稍后重试。')
    if (afterFailure && doc.content===content.value) {
      // The write may have succeeded before a lost HTTP response.
      version.value=doc.version; original.value=doc.content; latest.value=null
      persist(); error.value=''; notice.value='已核对，服务器已保存相同内容。'; emit('saved')
      return
    }
    latest.value=doc; compareOpen.value=true; error.value=''; notice.value=''
  } catch (e) { notice.value = e instanceof Error ? e.message : '无法获取最新版本，草稿已保留' }
  finally { comparing.value=false }
}
function useMergedDraft(text:string) {
  if (!latest.value || !compareOpen.value || !conflict.value || readOnly.value) return
  if (text!==content.value) previousDraft.value=content.value
  original.value=latest.value.content; version.value=latest.value.version
  content.value=text; latest.value=null; compareOpen.value=false; mode.value='split'
  persist()
  notice.value=dirty.value?'已生成合并草稿，核对后请保存文档。':'已采用服务器版本，没有待保存的修改。'
  void nextTick(()=>editor.value?.focus())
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
  if (!node || locked.value || readOnly.value) return
  const start = node.selectionStart, end = node.selectionEnd
  content.value = content.value.slice(0, start) + before + content.value.slice(start, end) + after + content.value.slice(end)
  persist(); node.focus()
}
function beforeUnload(event: BeforeUnloadEvent) { finishInline?.(); if (dirty.value) { persist(); event.preventDefault(); event.returnValue = '' } }
onMounted(() => {
  void load(); window.addEventListener('beforeunload', beforeUnload)
  if (props.projectId && !props.shareId) void api.getProjectWorkspace(props.projectId).then(w => { references.value = w.resources }).catch(() => { notice.value = '引用名称暂未同步，可稍后重新打开' })
})
onBeforeUnmount(() => { finishInline?.(); if (dirty.value) persist(); window.removeEventListener('beforeunload', beforeUnload) })
</script>

<template>
  <section class="native-document" :class="{canvas:canvasActive}" :data-mode="mode" aria-label="原生文档">
    <header class="native-toolbar">
      <nav v-if="!readOnly && !compareOpen" aria-label="文档模式"><button v-for="item in [{id:'read',title:'阅读',icon:Eye},{id:'edit',title:'编辑',icon:Pencil},{id:'split',title:'编辑与预览',icon:Columns2}]" :key="item.id" :title="item.title" :aria-label="item.title" :aria-pressed="mode === item.id" @click="mode = item.id as typeof mode"><component :is="item.icon" :size="17"/></button></nav>
      <span>{{ loading ? '正在打开' : !version?'未能打开':`第 ${version} 版 · ${saving?'正在保存':comparing?'正在对照':conflict?'待处理版本冲突':dirty ? cacheError?'草稿未暂存':'有未提交修改 · 草稿暂存于本标签页' : '已保存'}` }}</span>
      <div class="native-tools">
        <button :title="requestedVersion ? '重新载入当前版本' : '重新载入最新版本'" :aria-label="requestedVersion ? '重新载入当前版本' : '重新载入最新版本'" :disabled="locked" @click="reload"><RefreshCw :size="17"/></button>
        <button v-if="!requestedVersion && !shareId" title="保存" aria-label="保存文档" :disabled="!dirty || locked || conflict" @click="save"><Save :size="17"/></button>
        <button :title="dirty ? '下载草稿' : '下载文档'" :aria-label="dirty ? '下载草稿' : '下载文档'" :disabled="loading || !version" @click="downloadDraft()"><Download :size="17"/></button>
        <button v-if="canvas" title="比较服务器版本" aria-label="比较服务器版本" :disabled="locked || !version"
          @click="compareLatest()"><GitCompare :size="17"/></button>
        <ElDropdown v-else-if="!shareId" ref="actionMenu" trigger="click" placement="bottom-end" :show-arrow="false">
          <button type="button" title="更多文档操作" aria-label="更多文档操作" @keydown.esc="actionMenu?.handleClose()"><MoreHorizontal :size="17"/></button>
          <template #dropdown>
            <ElDropdownMenu class="native-action-menu">
              <ElDropdownItem :icon="GitCompare" :disabled="locked || !version" @click="compareLatest()">比较服务器版本</ElDropdownItem>
              <slot v-if="!requestedVersion" name="actions" />
            </ElDropdownMenu>
          </template>
        </ElDropdown>
      </div>
    </header>
    <CanvasTools v-if="canvasActive && version && !compareOpen && !loading && !conflict" :id="resourceId"
      :version="version" :body="content" :passage="passage" :dirty="dirty" :disabled="!editable"
      @edit="apply" @restore="restore" @clear="passage=undefined" />
    <p v-if="cacheError" class="native-message error" role="alert">{{cacheError}}</p>
    <p v-if="previousDraft!==undefined" class="native-message"><button type="button" class="text-action"
      @click="downloadDraft(previousDraft,'before-merge')">下载合并前的本地稿</button></p>
    <DocumentComparison v-if="compareOpen && latest" :base-version="version" :latest-version="latest.version"
      :before="original" :local="content" :server="latest.content" :read-only="readOnly"
      @apply="useMergedDraft" @close="compareOpen=false"/>
    <template v-else>
    <p v-if="conflict" class="native-message" role="alert">服务器已有更新，仍可修改本地草稿。
      <button type="button" class="text-action" :disabled="locked" @click="compareLatest()">处理版本冲突</button></p>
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
        <textarea ref="editor" v-model="content" :disabled="locked" aria-label="Markdown 原文" spellcheck="false" @select="sourceSelection" @keyup="sourceSelection" @pointerup="sourceSelection" @keydown.ctrl.s.prevent="save" @keydown.meta.s.prevent="save" />
      </div>
      <article v-if="mode !== 'edit'" class="native-rendered" @click="openLink" @pointerup="renderedSelection" @dblclick="inlineEdit">
        <template v-for="(section, index) in sections" :key="index">
          <DiagramPreview v-if="section.kind === 'mermaid'" kind="mermaid" :source="section.content" />
          <div v-else v-html="section.content" />
        </template>
      </article>
    </div>
    </template>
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
.native-document .text-action{width:auto;height:auto;min-height:36px;color:#215fa3;text-decoration:underline;font-size:var(--font-body,14px)}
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
