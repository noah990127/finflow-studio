<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, shallowRef } from 'vue'
import { RefreshCw, UsersRound, X } from 'lucide-vue-next'
import { request, type OfficeSession } from '../api/client'
import { existingRoom, roomWarning, saveFeedback, type OfficeRoom, type SaveRequest } from '../domain/officeCollaboration'
import { officeBase, roomPath, useOfficeRooms, type OfficeTarget } from '../stores/officeRooms'
import { dateTime } from '../teamops/labels'
import OfficeEditor from './OfficeEditor.vue'
import OfficeInvitations from './OfficeInvitations.vue'

type Joined = OfficeSession & { generation: number }
const props = defineProps<{ target: OfficeTarget }>()
const emit = defineEmits<{ close: [refresh: boolean] }>()
const office = useOfficeRooms()
const panel = ref<HTMLDialogElement>()
const room = shallowRef<OfficeRoom>()
const session = shallowRef<Joined>()
const ready = ref(false), saving = ref(false), receipt = shallowRef<SaveRequest>()
const source = 'source' in props.target ? props.target.source : undefined
const id = ref('roomId' in props.target ? props.target.roomId : '')
const issue = ref(''), note = ref(''), unavailable = ref(false), dirty = ref(false), busy = ref(false)
const showInvite = ref(false), confirmEnd = ref(false)
const title = computed(() => room.value?.title || source?.title)
const warning = computed(() => room.value ? roomWarning(room.value) : '')
const abort = new AbortController()
const signal = abort.signal
let timer: number, sequence = 0, shouldRefresh = false

function stopEditing() {
  session.value = undefined
  ready.value = false
  dirty.value = false
  receipt.value = undefined
}
function leave() {
  if ((dirty.value || receipt.value || saving.value) && !window.confirm('仍有修改可能未同步。请先在文档中保存。仍要退出编辑吗？')) return false
  stopEditing()
  note.value = '已退出编辑。最后一位编辑者退出后，保存可能还需一点时间。请核对原件版本。'
  return true
}
function dismiss() {
  if (busy.value && !window.confirm('操作可能仍在执行。关闭后请重新查看协同状态。确认关闭？')) return
  if (session.value && !leave()) return
  panel.value?.close()
  emit('close', shouldRefresh)
}
function fail(e: unknown) {
  stopEditing()
  note.value = ''
  if (id.value && [401, 403, 404, 410].includes((e as { status?: number })?.status ?? 0)) {
    room.value = undefined
    unavailable.value = true
    issue.value = '协同已结束或访问权限已变化，请从个人待办重新核对。'
    void office.refresh()
  } else {
    issue.value = e instanceof Error ? e.message : '未能确认协同状态，请重新读取。'
  }
}
function schedule() {
  window.clearTimeout(timer)
  if (!signal.aborted && id.value && !unavailable.value) timer = window.setTimeout(() => check(false), receipt.value ? 2000 : 10000)
}
function update(value: OfficeRoom) {
  const lost = roomWarning(value, session.value?.generation)
  if (lost) {
    stopEditing()
    note.value = value.state === 'ACTIVE' ? lost : ''
  } else if (receipt.value) {
    const feedback = saveFeedback(value, receipt.value, Date.now())
    if (feedback) {
      receipt.value = undefined
      note.value = feedback
    }
  } else if (room.value && value.version > room.value.version) {
    note.value = '原件已保存为第 ' + value.version + ' 版。'
  }
  id.value = value.id
  room.value = value
  if (value.mine) shouldRefresh = true
}
async function join(value: OfficeRoom, token: number) {
  if (roomWarning(value)) return
  const response = await request<Joined>(roomPath(value.id) + '/session', { signal, method: 'POST', body: '{}' })
  if (token !== sequence) return
  if (!response.enabled) throw new Error(response.message || '在线编辑服务尚未启用。')
  if (response.generation !== value.generation) throw new Error('协同版本已更新，请刷新后进入。')
  note.value = ''
  dirty.value = false
  session.value = response
}
async function save() {
  if (!room.value || !session.value || !ready.value || saving.value || receipt.value) return
  const active = session.value
  const { version, updatedAt } = room.value
  window.clearTimeout(timer)
  const token = ++sequence
  saving.value = true
  note.value = ''
  try {
    const result = await request<{ status: 'QUEUED' | 'NO_CHANGE' }>(roomPath(id.value) + '/save', {
      signal, method: 'POST', body: JSON.stringify({ generation: active.generation }),
    }, 15000)
    if (token !== sequence || active !== session.value) return
    if (result.status === 'QUEUED') {
      receipt.value = { version, updatedAt, started: Date.now() }
      note.value = '已请求保存，正在等待工作台接收…'
    } else {
      note.value = '编辑器暂无新改动或正在保存，请核对工作台版本。'
    }
  } catch (e) {
    if (token !== sequence || active !== session.value) return
    if ([401, 403, 404, 410].includes((e as { status?: number })?.status ?? 0)) fail(e)
    else note.value = '尚未确认保存，请刷新状态或重试。'
  } finally {
    saving.value = false
    if (token === sequence) schedule()
  }
}
async function check(enter: boolean) {
  if (busy.value || saving.value || unavailable.value) return
  window.clearTimeout(timer)
  const token = ++sequence
  const first = !room.value
  busy.value = enter || first
  if (busy.value) issue.value = ''
  try {
    if (!id.value && source) {
      const data = await request<{ enabled: boolean; rooms: OfficeRoom[] }>(officeBase, { signal, cache: 'no-store' })
      if (token !== sequence) return
      if (!data.enabled) throw new Error('本站未启用 Office 协同编辑，请联系管理员配置 ONLYOFFICE。')
      const current = existingRoom(data.rooms, source)
      if (!current) {
        showInvite.value = true
        return
      }
      id.value = current.id
    }
    const value = await request<OfficeRoom>(roomPath(id.value), { signal, cache: 'no-store' }, 8000)
    if (token !== sequence) return
    update(value)
    if (enter) await join(value, token)
  } catch (e) {
    if (token === sequence) fail(e)
  } finally {
    if (token === sequence) { busy.value = false; schedule() }
  }
}
async function invite(body: object) {
  if (busy.value || room.value || !source) return
  busy.value = true
  const token = ++sequence
  try {
    const value = await request<OfficeRoom>(officeBase, { signal, method: 'POST', body: JSON.stringify(body) })
    if (token !== sequence) return
    update(value)
    void office.refresh()
    await join(value, token)
  } catch (e) {
    if (token === sequence) {
      // A timeout can follow a committed invitation. Re-read before offering another write.
      showInvite.value = false
      fail(e)
    }
  } finally {
    if (token === sequence) { busy.value = false; schedule() }
  }
}
async function end() {
  if (!room.value?.mine || !confirmEnd.value || busy.value || session.value) return
  window.clearTimeout(timer)
  const token = ++sequence
  busy.value = true
  try {
    await request(roomPath(id.value) + '/close', { signal, method: 'POST', body: '{"confirmed":true}' })
    if (token !== sequence) return
    room.value = undefined
    unavailable.value = true
    issue.value = ''
    note.value = '已结束协同，所有编辑授权已撤销。'
    void office.refresh()
  } catch (e) {
    if (token === sequence) { confirmEnd.value = false; fail(e) }
  } finally {
    if (token === sequence) { busy.value = false; schedule() }
  }
}
function beforeUnload(event: BeforeUnloadEvent) {
  if (!session.value || !(dirty.value || receipt.value || saving.value)) return
  event.preventDefault()
  event.returnValue = true
}
function visible() {
  if (!document.hidden && id.value) void check(false)
}
function editorFailed(_mode: string, message: string) {
  fail(new Error(message))
}
onMounted(() => {
  panel.value?.showModal()
  window.addEventListener('beforeunload', beforeUnload)
  document.addEventListener('visibilitychange', visible)
  void check(true)
})
onBeforeUnmount(() => {
  ++sequence
  abort.abort()
  window.clearTimeout(timer)
  panel.value?.close()
  window.removeEventListener('beforeunload', beforeUnload)
  document.removeEventListener('visibilitychange', visible)
})
</script>

<template>
  <Teleport to="body">
    <dialog ref="panel" class="coedit ux-surface" :class="{ editing: !!session }" aria-label="协同编辑原件" @cancel.prevent="dismiss">
      <header>
        <div>
          <h2 class="ux-section-title">{{ session ? '协同编辑' : room ? '协同详情' : unavailable ? '协同状态' : '协同编辑原件' }}</h2>
          <p v-if="title" class="title" :title="title">{{title}}</p>
        </div>
        <div class="actions">
          <button v-if="session" type="button" class="secondary-button" @click="leave">退出编辑</button>
          <button type="button" class="icon-button" aria-label="关闭协同窗口" @click="dismiss"><X :size="18"/></button>
        </div>
      </header>
      <section v-if="room" aria-label="协同状态" class="status">
        <span class="ux-caption">{{ room.state === 'CONFLICT' ? '协同上次保存' : '工作台上次保存' }} · 第 {{ room.version }} 版</span>
        <button v-if="session" type="button" class="secondary-button" :disabled="!ready || saving || !!receipt" @click="save">保存到工作台</button>
        <span v-if="session && dirty" role="status">正在同步修改…</span>
        <button type="button" class="icon-button" :disabled="busy || saving" aria-label="刷新保存状态" @click="check(false)"><RefreshCw :size="15"/></button>
        <details>
          <summary><UsersRound :size="15"/>成员与权限</summary>
          <p>发起人 {{ room.ownerName }} · {{ room.projectName }}</p>
          <p>成员 {{ room.members.map(m => m.displayName + '（' + m.username + '）').join('、') }}</p>
          <p>授权至 {{ dateTime(room.expiresAt) }}。退出编辑或关闭窗口不会结束协同。</p>
        </details>
      </section>
      <p v-if="warning" role="alert">{{ warning }}</p>
      <p v-if="issue" role="alert">{{issue}}</p>
      <p v-if="note" role="status">{{ note }}</p>
      <OfficeEditor v-if="room && session" :resource-id="room.resourceId" :kind="room.kind" :joined="session"
        mode="edit" @unavailable="editorFailed" @ready="ready = true" @dirty="dirty = $event" @leave="leave"/>
      <template v-else-if="!unavailable">
        <p v-if="busy" role="status">正在核对协同权限…</p>
        <template v-else-if="room">
          <div v-if="confirmEnd" class="confirm">
            <p>请先确认所有成员都已保存并退出编辑。结束后只保留工作台已收到的版本，未保存的修改可能丢失。所有成员的编辑授权将一并撤销。</p>
            <div class="actions">
              <button type="button" class="secondary-button" @click="confirmEnd = false">取消</button>
              <button type="button" class="secondary-button danger" @click="end">确认结束并撤销授权</button>
            </div>
          </div>
          <div v-else class="actions">
            <button v-if="!warning" type="button" class="primary-button" @click="check(true)">进入协同</button>
            <button v-if="room.mine" type="button" class="secondary-button" @click="confirmEnd = true">结束协同</button>
          </div>
        </template>
        <OfficeInvitations v-else-if="source && showInvite" :source="source" :busy="busy" @invite="invite"/>
        <button v-else type="button" class="secondary-button" @click="check(true)">重新读取</button>
      </template>
      <button v-else type="button" class="primary-button" @click="dismiss">返回工作台</button>
    </dialog>
  </Teleport>
</template>

<style scoped>
.coedit {
  width:min(530px,96vw); max-width:none; max-height:94dvh; padding:20px; border:1px solid var(--line);
  border-radius:14px; box-shadow:0 18px 70px #15243829; overflow:auto; overflow-wrap:anywhere;
}
.coedit::backdrop { background:rgba(15,30,54,.44); }
.coedit[open] { display:flex; flex-direction:column; gap:14px; }
.coedit.editing { width:100vw; height:100dvh; max-height:none; border:0; border-radius:0; gap:6px; padding:8px; }
.coedit > :not(.office-editor-wrap) { flex-shrink:0; }
.coedit > .office-editor-wrap { flex:1; min-height:250px; }
header,.actions,.status { display:flex; align-items:center; gap:8px; flex-wrap:wrap; }
header { justify-content:space-between; }
header > div:first-child { flex:1; min-width:0; }
header .title { display:-webkit-box; -webkit-line-clamp:2; -webkit-box-orient:vertical; overflow:hidden; }
.editing header .title { -webkit-line-clamp:1; }
.coedit :deep(button),summary { min-height:36px; font-size:var(--font-control); white-space:normal; height:auto; }
.coedit :deep(.icon-button) { min-width:36px; }
.coedit :deep(button:focus-visible),summary:focus-visible { outline:2px solid #1856a5; outline-offset:-2px; }
.status { background:var(--surface-subtle); padding:4px 8px; }
.status details { margin-left:auto; }
.status details[open] { flex-basis:100%; max-height:26dvh; overflow:auto; }
summary { cursor:pointer; padding:6px 0; }
p { margin:0; }
p[role=alert],.danger { color:#a33733; }
.confirm { display:grid; gap:12px; }
@media (max-width:500px) {
  .coedit { padding:14px; }
  .coedit.editing { padding:6px; }
  .status { gap:4px; }
}
</style>
