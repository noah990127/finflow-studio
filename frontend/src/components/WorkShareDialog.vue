<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { ChevronDown, Link, Plus, Trash2, Users, X } from 'lucide-vue-next'
import { api } from '../api/client'
import { workSharing, type WorkGrant } from '../api/workSharing'
const props = defineProps<{ projectId: string; sessionId: string }>()
const emit = defineEmits<{ close: []; saved: [] }>()
const definitionId = ref(''), inputId = ref('')
const grants = ref<WorkGrant[]>([]), shareId = ref(''), busy = ref(false), error = ref(''), notice = ref('')
onMounted(async () => {
  try {
    const state = await api.fixedWorkState(props.projectId, props.sessionId)
    if (!state.definition) throw new Error('请先让 Agent 固化工序，再分享')
    definitionId.value = state.definition.id
    const resources = (await api.getProjectWorkspace(props.projectId)).resources
    const ids = [...new Set(state.definition.implementation.steps.flatMap(s => s.inputs.filter(i => i.resourceId && !i.previousOutput).map(i => i.resourceId!)))]
    const inputs = ids.map(id => ({ id, name: resources.find(r => r.id === id)?.name || id })).filter(r => /\.(md|txt)$/i.test(r.name))
    inputId.value = inputs[0]?.id || ''
    const existing = (await workSharing.list()).find(s => s.sessionId === props.sessionId && s.permission === 'OWNER')
    if (existing) { const saved = await workSharing.state(existing.id); shareId.value = existing.id; grants.value = saved.grants; inputId.value = saved.inputResourceId }
  } catch (e) { error.value = e instanceof Error ? e.message : '分享设置读取失败' }
})
async function save() {
  if (busy.value) return
  busy.value = true; error.value = ''; notice.value = ''
  try { const result = await workSharing.publish(props.projectId, props.sessionId, { definitionId: definitionId.value, inputResourceId: inputId.value, grants: grants.value }); shareId.value = result.id; notice.value = '已保存分享权限'; emit('saved') }
  catch (e) { error.value = e instanceof Error ? e.message : '分享失败' }
  finally { busy.value = false }
}
async function copy() { try { await navigator.clipboard.writeText(`${location.origin}/#/work-share/${shareId.value}`); notice.value = '链接已复制' } catch { notice.value = `${location.origin}/#/work-share/${shareId.value}` } }
</script>
<template>
  <Teleport to="body">
    <div class="work-share-backdrop" @click.self="emit('close')">
      <section class="work-share-dialog" role="dialog" aria-modal="true" aria-labelledby="work-share-title" aria-describedby="work-share-description">
        <header class="share-header">
          <div><h2 id="work-share-title">分享工作流</h2><p id="work-share-description">邀请成员一起使用这项工作，按需设置访问权限。</p></div>
          <button class="share-icon share-close" title="关闭" aria-label="关闭分享窗口" @click="emit('close')"><X :size="18"/></button>
        </header>
        <div class="share-body">
          <p v-if="error" role="alert" class="share-message share-error">{{ error }}</p>
          <div class="share-members-heading"><h3><Users :size="16"/>成员权限<span v-if="grants.length">{{ grants.length }}</span></h3><button class="share-add" @click="grants.push({ username: '', permission: 'RUN' })"><Plus :size="15"/>添加成员</button></div>
          <div class="share-members">
            <div v-if="!grants.length" class="share-empty">暂未添加成员，添加后即可设置权限。</div>
            <div v-for="(grant, index) in grants" :key="index" class="grant-row">
              <input v-model="grant.username" aria-label="成员账号" placeholder="输入成员账号" autocomplete="off" spellcheck="false">
              <div class="share-select"><select v-model="grant.permission" aria-label="使用权限"><option value="RUN">可使用</option><option value="VIEW">仅查看</option></select><ChevronDown :size="14" aria-hidden="true"/></div>
              <button class="share-icon share-remove" title="移除成员" :aria-label="grant.username ? `移除成员 ${grant.username}` : '移除成员'" @click="grants.splice(index, 1)"><Trash2 :size="15"/></button>
            </div>
          </div>
          <p class="share-permission-hint">可使用：提问并执行工作 · 仅查看：浏览成果并提问</p>
          <p v-if="notice" role="status" class="share-message share-notice">{{ notice }}</p>
        </div>
        <footer class="share-footer"><button v-if="shareId" class="share-copy" @click="copy"><Link :size="15"/>复制链接</button><div class="share-footer-actions"><button class="share-cancel" @click="emit('close')">关闭</button><button class="share-save" :disabled="busy || !definitionId || !inputId" @click="save">{{ busy ? '保存中…' : '保存分享' }}</button></div></footer>
      </section>
    </div>
  </Teleport>
</template>
<style scoped>
.work-share-backdrop{position:fixed;inset:0;z-index:1500;background:rgba(15,23,42,.3);display:grid;grid-template-columns:minmax(0,1fr);place-items:center;padding:24px}
.work-share-dialog{box-sizing:border-box;display:flex;flex-direction:column;background:#fff;width:520px;min-width:0;max-width:100%;max-height:85dvh;border:1px solid rgba(255,255,255,.8);border-radius:14px;box-shadow:0 24px 80px #0f172a26,0 4px 16px #0f172a0a;color:#253449;font-size:13px;overflow:hidden}
.share-header{display:flex;align-items:flex-start;justify-content:space-between;gap:16px;padding:24px 24px 20px;flex-shrink:0}
.share-header h2{margin:0;font-size:18px;line-height:28px;font-weight:600;letter-spacing:.2px}
.share-header p{margin:5px 0 0;color:#7b8797;font-size:12px;line-height:1.7}
.share-body{padding:0 24px 20px;overflow:auto;min-height:0}
.share-members-heading{display:flex;align-items:center;justify-content:space-between;gap:12px;margin-bottom:10px}
.share-members-heading h3{display:flex;align-items:center;gap:7px;font-size:13px;font-weight:500;margin:0}
.share-members-heading h3>svg{color:#8793a3}
.share-members-heading h3>span{font-size:11px;color:#8793a3;font-weight:400}
.work-share-dialog button{display:inline-flex;align-items:center;justify-content:center;gap:5px;border:1px solid transparent;padding:7px 10px;background:transparent;border-radius:6px;color:#526278;cursor:pointer;font:inherit;line-height:20px;white-space:nowrap;transition:background .15s,color .15s}
.work-share-dialog button:hover{background:#f3f5f8;color:#253449}
.work-share-dialog .share-icon{width:30px;height:30px;flex-shrink:0;padding:0;color:#8b96a6}
.work-share-dialog .share-close{margin:0 -6px 0 0}
.work-share-dialog .share-add{color:#236dcc;font-size:12px;padding:4px 0 4px 8px}
.share-members{display:grid;gap:8px}
.grant-row{display:grid;grid-template-columns:minmax(0,1fr) 104px 30px;align-items:center;gap:8px}
.work-share-dialog input,.work-share-dialog select{box-sizing:border-box;width:100%;min-width:0;height:38px;padding:0 11px;border:1px solid #dfe5ed;border-radius:6px;font:inherit;color:#34445a;background:#fff;outline:none;transition:border-color .15s,box-shadow .15s}
.work-share-dialog input::placeholder{color:#a0a9b5}
.work-share-dialog input:hover,.work-share-dialog select:hover{border-color:#b6c3d4}
.work-share-dialog input:focus,.work-share-dialog select:focus-visible{border-color:#5289d3;box-shadow:0 0 0 3px #236dcc14}
.share-select{position:relative;min-width:0}
.share-select select{appearance:none;padding-right:30px;text-overflow:ellipsis;cursor:pointer}
.share-select>svg{position:absolute;right:10px;top:50%;transform:translateY(-50%);pointer-events:none;color:#8390a2}
.work-share-dialog .share-remove:hover{background:#fff1f0;color:#c64d4d}
.share-empty{padding:22px 12px;background:#f8fafc;border:1px dashed #e0e6ee;border-radius:7px;color:#8793a3;text-align:center;font-size:12px}
.share-permission-hint{margin:11px 0 18px;color:#8793a3;font-size:11px;line-height:1.7}
.share-footer{display:flex;align-items:center;justify-content:space-between;gap:12px;padding:16px 24px;border-top:1px solid #edf0f4;background:#fafbfd;flex-shrink:0}
.share-footer-actions{display:flex;align-items:center;gap:8px;margin-left:auto}
.work-share-dialog .share-copy{padding-left:0;font-size:12px;color:#64748b}
.work-share-dialog .share-cancel{border-color:#dfe5ed;background:white;padding:7px 15px}
.work-share-dialog .share-save{background:#236dcc;color:white;padding:7px 16px;border-color:#236dcc;font-weight:500}
.work-share-dialog .share-save:hover{background:#1d5fb5}
.work-share-dialog button:disabled{background:#e9eef5;border-color:#e9eef5;color:#9aa9bc;cursor:default}
.work-share-dialog button:focus-visible{outline:2px solid #5289d3;outline-offset:2px}
.share-message{padding:9px 11px;border-radius:6px;font-size:12px;line-height:1.6;overflow-wrap:anywhere;margin:0 0 14px}
.share-error{color:#b42318;background:#fff3f1}
.share-notice{color:#34745a;background:#f0f8f3;margin:14px 0 0}
@media(max-width:480px){.work-share-backdrop{padding:16px}.share-header{padding:20px 18px 18px}.share-body{padding:0 18px 18px}.share-footer{padding:14px 18px;flex-wrap:wrap;gap:8px}.grant-row{grid-template-columns:minmax(0,1fr) 92px 28px;gap:6px}.work-share-dialog input{padding:0 9px}.share-permission-hint{font-size:11px}.share-header p{max-width:240px}}
</style>
