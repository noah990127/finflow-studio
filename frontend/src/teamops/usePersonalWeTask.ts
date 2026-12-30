import { onBeforeUnmount, onMounted, watch, type InjectionKey } from 'vue'
import { post } from './api'
import { useWeTaskInbox, type WeTaskInboxPage } from './weTaskInbox'

export const showInboxKey: InjectionKey<() => void> = Symbol('personal-inbox')

// A personal lookup has no tenant filter. An explicit team lookup must never
// silently widen to the whole account. Undefined pauses, null selects all.
export function usePersonalWeTask(selection?: () => string | null | undefined, visible?: () => boolean) {
  const feed = useWeTaskInbox(async params => {
    const scope = selection ? selection() : null
    if (scope !== null && !scope) throw new Error('请选择查询组织')
    const tenantId = scope ?? undefined
    const result = await post<WeTaskInboxPage>('', '/my-wetask-inbox', { ...params, tenantId })
    if (tenantId && (result.sources.some(s => s.tenantId !== tenantId) || result.items.some(t => t.tenantId !== tenantId)))
      throw new Error('待办组织不匹配')
    return result
  }, visible)
  function visibility() {
    const scope = selection ? selection() : null
    if (document.hidden || (scope !== null && !scope)) feed.pause()
    else if (feed.data.value?.enabled === false) void feed.open(feed.keyword.value)
    else void feed.load()
  }
  function connected() {
    if (document.hidden || selection && selection() !== null) return
    if (feed.data.value?.sources.some(s => ['LOGIN_REQUIRED','MISMATCH','UNAVAILABLE'].includes(s.state)))
      void feed.load(1, true)
  }
  if (selection) watch(selection, () => { feed.reset(); visibility() })
  onMounted(() => {
    window.addEventListener('studio:wetask-connected', connected)
    document.addEventListener('visibilitychange', visibility)
    visibility()
  })
  onBeforeUnmount(() => {
    window.removeEventListener('studio:wetask-connected', connected)
    document.removeEventListener('visibilitychange', visibility)
    feed.pause()
  })
  return feed
}
