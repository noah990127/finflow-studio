import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { get, post, write } from './api'
import { message } from './formSupport'
import { assignmentStates, automaticWeTask, type ExternalProgress, type WeTaskSources } from './connectors'

type Work = { id: string; target: string; state: string; version: number; operation: string
  lastSubmission?: { version: number; count: number; state: string } }
type Board = WeTaskSources & { pending: Work[]; detachable?: string[] }
type Read = { id: string; state: string; items: { key: string; name: string }[] }
const path = '/wetask-workspace'
const active = (w: Pick<Work, 'state'>) => ['QUEUED', 'LEASED', 'UNCERTAIN', 'VERIFYING', 'CREATING', 'WAIT_LINK'].includes(w.state)
const statuses: Record<string, string> = {
  REVIEW: '授权已变更，请管理员按原请求核对', ...assignmentStates,
  QUEUED: '待同步', LEASED: '同步中', FAILED: '同步失败，请核实 WeTask 权限',
  CONFLICT: '版本冲突，请核对 WeTask', REVOKED: '授权已变化，请重新核对',
  UNCERTAIN: '等待核对，勿重复提交', VERIFYING: '正在核对结果', SENT: '已同步',
}
const operations: Record<string,string> = {
  CREATE: '新建', CONNECT: '接入', REFRESH: '刷新', UPDATE: '修改', DELETE: '删除',
}

// Only the server decides whether to enqueue a delivery. Scope this disclosure to
// the selected project and ignore late replies when the form changes scope.
export function useAutomaticWeTask(tenant: string, project: () => string | undefined) {
  const automatic = ref<boolean>()
  watch(project, async (id, _, invalidate) => {
    automatic.value = id ? undefined : false
    if (!id) return
    let active = true
    invalidate(() => { active = false })
    try {
      const board = await get<WeTaskSources>(tenant, path)
      if (active) automatic.value = automaticWeTask(board, id)
    } catch (error) {
      if (active && (error as {status?: number}).status === 404) automatic.value = false
    }
  }, { immediate: true })
  return automatic
}

export function useWeTaskWorkspace(tenant: () => string, changed: (id: string) => void) {
  const board = ref<Board>()
  const notice = ref('')
  const issue = ref('')
  const busy = ref(false)
  const read = ref<Read>()
  const selected = ref('')
  const importing = ref(false)
  const lookupMessage = ref('')
  const options = computed(() => read.value?.items.map(p => ({ value: p.key, label: p.name + ' · ' + p.key })) || [])
  const waiting = computed(() => board.value?.pending.some(active))
  let epoch = 0, request = 0, fetched = 0
  let timer: ReturnType<typeof setTimeout>

  function resetRead() {
    request++
    fetched = 0
    importing.value = false
    lookupMessage.value = selected.value = ''
    read.value = undefined
  }

  async function lookup() {
    const token = ++request, deadline = Date.now() + 32000
    importing.value = true
    lookupMessage.value = '正在读取本人 WeTask 项目…'
    const route = '/my-wetask-projects'
    try {
      let reply = await post<Read>(tenant(), route, {})
      while (reply.state === 'CHECKING' && reply.id && Date.now() < deadline && token === request) {
        await new Promise(resolve => setTimeout(resolve, 1500))
        if (token !== request) return
        reply = await get<Read>(tenant(), route + '/' + encodeURIComponent(reply.id))
      }
      if (token !== request) return
      if (['READY', 'PARTIAL'].includes(reply.state)) {
        fetched = Date.now()
        read.value = reply
        lookupMessage.value = !reply.items.length ? '当前账号没有可接入的项目。'
          : reply.state === 'PARTIAL' ? '仅显示前 500 个项目。' : ''
        return reply
      } else lookupMessage.value = ['LOGIN_REQUIRED','MISMATCH','UNMAPPED'].includes(reply.state)
        ? '请先核对本人 WeTask 账号和授权。' : '暂时无法读取，请重试。'
    } catch {
      if (token === request) lookupMessage.value = '读取项目失败，请重试。'
    }
  }

  async function reload(token = ++epoch, tracked?: Work, delay = 1600) {
    clearTimeout(timer)
    try {
      const next = await get<Board>(tenant(), path)
      if (token !== epoch) return
      issue.value = ''
      board.value = next
      const item = tracked ? next.pending.find(w => w.id === tracked.id)
        ?? await get<Work>(tenant(), path + '/jobs/' + tracked.id) : next.pending.find(active) || next.pending[0]
      if (token !== epoch) return
      notice.value = item ? 'WeTask · ' + operations[item.operation] + '项目 · ' + statuses[item.state] : ''
      if (item?.state === 'REVIEW') notice.value += ' · 请求编号 ' + item.id
      if (item?.state === 'SENT') changed(item.target)
      if (next.pending.some(active)) {
        timer = setTimeout(() => reload(token, item && active(item) ? item : undefined, Math.min(15000, delay * 1.5)), delay)
      }
    } catch {
      if (token === epoch) issue.value = '无法核对 WeTask 状态，请刷新后再操作。'
    }
  }

  // The directory can change in another tab or on a manager's device. Do not cancel a local receipt poll.
  async function refreshSources() {
    if (!board.value?.enabled || busy.value || waiting.value) return
    const previous = board.value
    try {
      const next = await get<Board>(tenant(), path)
      if (previous === board.value) board.value = next
    } catch {
      if (previous === board.value) issue.value = '无法核对 WeTask 状态，请刷新后再操作。'
    }
  }

  async function detach(project: {id:string; version:number; name:string}) {
    if (busy.value || !board.value?.detachable?.includes(project.id)) return
    const token=++epoch
    clearTimeout(timer)
    busy.value=true
    try {
      const result=await write<{id:string;state:string}>(tenant(),path+'/detach',{
        projectId:project.id,version:project.version,name:project.name,confirmed:true,
      })
      if (token!==epoch) return
      changed(result.id)
      await reload(token)
      if (token===epoch && result.state==='DETACHED') notice.value='已解除本地关联。WeTask 项目和工单保持不变。'
    } catch(e) {
      if (token===epoch) {
        issue.value=message(e)
        timer=setTimeout(()=>reload(token),15000)
      }
    } finally {
      if (token===epoch) busy.value=false
    }
  }

  async function stage<T extends { name: string }>(operation: string, project: T, deleteName = '') {
    const token = ++epoch
    clearTimeout(timer)
    busy.value = true
    try {
      if (operation === 'CONNECT' && Date.now() - fetched > 30000) {
        const key = selected.value
        const fresh = await lookup()
        if (token !== epoch || key !== selected.value || !fresh?.items.some(p => p.key === key && p.name === project.name)) {
          if (token === epoch) selected.value = ''
          throw new Error('项目清单已变化或无法核对，请重新选择。')
        }
      }
      const result = await write<Work>(tenant(), path + '/projects', {
        operation, project, confirmed: true, deleteName,
        ...(operation === 'CONNECT' ? { projectKey: selected.value, readId: read.value?.id } : {}),
      })
      if (token === epoch) await reload(token, result)
    } catch (e) {
      if (token === epoch) {
        issue.value = message(e)
        timer = setTimeout(() => reload(token), 5000)
      }
      throw e
    } finally {
      if (token === epoch) busy.value = false
    }
  }
  watch(tenant, () => {
    resetRead()
    busy.value = false
    board.value = undefined
    issue.value = notice.value = ''
    void reload()
  }, { immediate: true })
  onBeforeUnmount(() => { epoch++; clearTimeout(timer); resetRead() })
  return { board, busy, issue, notice, reload, stage, detach, refreshSources, waiting, selected, lookup, resetRead, read, importing, options, lookupMessage }
}

export function useWeTaskProgress(tenant: string, id: string, version: () => number,
  progress: () => ExternalProgress | undefined, refreshLink: () => void) {
  const state = ref('')
  const files = ref('')
  let refreshedVersion: number | undefined
  watch([version, progress], ([current, snapshot], _, cleanup) => {
    state.value = files.value = ''
    if (!snapshot) return
    const linked = snapshot.linked
    let stopped = false
    let timer: ReturnType<typeof setTimeout>
    cleanup(() => { stopped = true; clearTimeout(timer) })
    async function poll(delay = 1800) {
      try {
        if (document.hidden) {
          timer = setTimeout(() => poll(delay), delay)
          return
        }
        const reply = await get<Work>(tenant, path + '/tasks/' + encodeURIComponent(id))
        if (stopped) return
        // A receipt can arrive between the two reads. Recheck once per revision without
        // looping on a superseded assignment or a stale replica.
        if (!linked && refreshedVersion !== current && reply.operation === 'PROGRESS'
          && !['UNLINKED','WAIT_LINK','DISCARDED'].includes(reply.state)) {
          refreshedVersion = current
          refreshLink()
          return
        }
        state.value = !linked ? assignmentStates[reply.state] || ''
          : reply.state === 'REVIEW' ? statuses.REVIEW + ' · ' + reply.id
          : reply.version === current || active(reply) ? statuses[reply.state] || '' : ''
        const bundle = reply.lastSubmission
        files.value = bundle ? `第 ${bundle.version} 版 · ${bundle.count} 份 WeTask 附件 · ${bundle.state === 'SENT'
          ? '回执已核对' : statuses[bundle.state] || '未核实，请查看工单'}` : ''
        if (active(reply) || (bundle && active(bundle))) timer = setTimeout(() => poll(Math.min(15000, delay * 1.5)), delay)
      } catch {
        if (!stopped && linked) {
          files.value = ''
          state.value = '暂时无法核对同步状态'
          timer = setTimeout(() => poll(Math.min(30000,delay*2)),delay)
        }
      }
    }
    void poll()
  }, { immediate: true })
  return { state, files }
}
