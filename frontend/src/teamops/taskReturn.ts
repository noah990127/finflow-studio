import { computed, onScopeDispose, shallowRef, watch } from 'vue'
import { sessionTaskKey, type TaskRef } from './personal.ts'

type Context = { actor: string; projectId: string; sessionId: string }
type Session = Pick<Context, 'projectId' | 'sessionId'>
type Operations = {
  read: (scope: Session) => Promise<TaskRef | undefined>
  save: (scope: Session & TaskRef & { version: number }) => Promise<TaskRef>
  open: (target: TaskRef) => void
  warn: (text: string) => void
}

// A delayed result must never attach a shortcut to a different account, shared view or conversation.
export function useTaskReturn(current: () => Context | undefined, operations: Operations) {
  const key = computed(() => {
    const scope = current()
    return scope && sessionTaskKey(scope.actor, scope.projectId, scope.sessionId)
  })
  const related = shallowRef<TaskRef>()
  let generation = 0
  let disposed = false
  const pending = new Map<string, Promise<TaskRef>>()
  onScopeDispose(() => { disposed = true; generation++ })

  async function reload(open = false) {
    const context = current(), selected = key.value
    if (!context || !selected || disposed) return
    const { projectId, sessionId } = context
    const round = ++generation
    try {
      // Switching away and back during a save must wait for that exact session's bookmark.
      const target = await (pending.get(selected) ?? operations.read({ projectId, sessionId }))
      if (round !== generation || selected !== key.value) return
      related.value = target
      if (open && target) operations.open(target)
      else if (open) operations.warn('原任务已不可访问，你仍可继续个人工作。')
    } catch {
      if (open && round === generation) operations.warn('暂时无法核对原任务，请稍后重试。')
    }
  }

  watch(key, () => {
    ++generation
    related.value = undefined
    void reload()
  }, { immediate: true, flush: 'sync' })

  // Never await this from the editor. A failed bookmark must not discard or transmit a draft.
  function save(scope: Context, target: TaskRef, version: number) {
    const { actor, projectId, sessionId } = scope
    const selected = sessionTaskKey(actor, projectId, sessionId)
    const promise = operations.save({ projectId, sessionId, tenantId: target.tenantId, id: target.id, version })
    pending.set(selected, promise)
    if (key.value === selected) void reload()
    void promise.catch(() => {
      if (!disposed && key.value === selected) operations.warn('草稿可继续使用。未能保存任务关联，请从待办打开原任务。')
    }).finally(() => pending.delete(selected))
  }

  return { related, save, returnToTask: () => reload(true) }
}
