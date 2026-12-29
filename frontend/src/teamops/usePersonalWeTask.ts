import { onBeforeUnmount, onMounted, watch } from 'vue'
import { post } from './api'
import { useWeTaskInbox, type WeTaskInboxPage } from './weTaskInbox'

// The workbench spans organizations. A private answer must first select exactly one
// organization, and a change in selection invalidates its previous page and requests.
export function usePersonalWeTask(selection?: () => string | undefined, visible?: () => boolean) {
  const feed = useWeTaskInbox(async params => {
    const tenantId = selection?.()
    if (selection && !tenantId) throw new Error('请选择查询组织')
    const result = await post<WeTaskInboxPage>('', '/my-wetask-inbox', { ...params, tenantId })
    if (tenantId && (result.sources.some(s => s.tenantId !== tenantId) || result.items.some(t => t.tenantId !== tenantId)))
      throw new Error('待办组织不匹配')
    return result
  }, visible)
  function visibility() {
    if (document.hidden || selection && !selection()) feed.pause()
    else if (feed.data.value?.enabled === false) void feed.open(feed.keyword.value)
    else void feed.load()
  }
  if (selection) watch(selection, () => { feed.reset(); visibility() })
  onMounted(() => {
    document.addEventListener('visibilitychange', visibility)
    visibility()
  })
  onBeforeUnmount(() => {
    document.removeEventListener('visibilitychange', visibility)
    feed.pause()
  })
  return feed
}
