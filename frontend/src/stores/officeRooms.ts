import { computed, inject, onBeforeUnmount, onMounted, provide, shallowRef, watch, type InjectionKey } from 'vue'
import { request } from '../api/client'
import { existingRoom, type OfficeRoom, type OfficeSource } from '../domain/officeCollaboration'

export const officeBase = '/api/office/collaboration'
export const roomPath = (id: string) => officeBase + '/' + encodeURIComponent(id)
type Feed = { enabled: boolean; rooms: OfficeRoom[] }
export type OfficeTarget = { roomId: string } | { source: OfficeSource }
const key: InjectionKey<ReturnType<typeof provideOfficeRooms>> = Symbol('officeRooms')

// A single inbox feed per personal workbench. The dialog stays mounted even if
// a force-save refreshes the versioned resource tab underneath it.
export function provideOfficeRooms(actor: () => string, project: () => string | undefined) {
  const rooms = shallowRef<OfficeRoom[]>([])
  const issue = shallowRef('')
  const target = shallowRef<OfficeTarget>()
  const enabled = shallowRef<boolean>()
  const invitations = computed(() => rooms.value.filter(room => !room.mine || room.state !== 'ACTIVE'))
  let timer: number | undefined
  let requestNumber = 0, disposed = false
  function reset() {
    ++requestNumber
    window.clearTimeout(timer)
    target.value = undefined
    rooms.value = []
    enabled.value = undefined
    issue.value = ''
  }
  async function refresh() {
    if (disposed || !actor()) return
    window.clearTimeout(timer)
    const token = ++requestNumber
    try {
      const result = await request<Feed>(officeBase, { cache: 'no-store' }, 10000)
      if (token !== requestNumber) return
      enabled.value = result.enabled
      rooms.value = result.enabled ? result.rooms : []
      issue.value = ''
      return result
    } catch {
      if (token !== requestNumber) return
      rooms.value = []
      issue.value = '协同文档列表暂未同步。'
    } finally {
      if (!disposed && token === requestNumber && !document.hidden && enabled.value !== false)
        timer = window.setTimeout(refresh, 35000 + Math.random() * 10000)
    }
  }
  function visibility() {
    if (document.hidden) window.clearTimeout(timer)
    else void refresh()
  }
  function launch(source: OfficeSource) {
    if (!actor()) return
    const current = existingRoom(rooms.value, source)
    target.value = current ? { roomId: current.id } : { source }
  }
  function open(id: string) {
    if (actor() && rooms.value.some(room => room.id === id)) target.value = { roomId: id }
  }
  function dismiss() {
    target.value = undefined
    void refresh()
  }
  watch([actor, project], () => {
    reset()
    void refresh()
  }, { flush: 'sync' })
  onMounted(() => {
    document.addEventListener('visibilitychange', visibility)
    void refresh()
  })
  onBeforeUnmount(() => {
    disposed = true
    reset()
    document.removeEventListener('visibilitychange', visibility)
  })
  const service = { rooms, enabled, issue, target, invitations, launch, open, dismiss, refresh }
  provide(key, service)
  return service
}

export function useOfficeRooms() {
  return inject(key)!
}
