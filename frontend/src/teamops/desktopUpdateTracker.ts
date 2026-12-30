import { inject, provide, shallowRef, type InjectionKey, type ShallowRef } from 'vue'
import type { DesktopDevice } from './welink'

type Selection = { actor: string; device?: DesktopDevice }
type Tracker = { ready: ShallowRef<boolean>; panel: ShallowRef<Selection | undefined>; observed: ShallowRef<Selection | undefined> }
const tracker: InjectionKey<Tracker> = Symbol('desktop-update-tracker')

// Component-scoped, never a module singleton. Status is presentation only.
// A remembered selection cannot satisfy an account or local discovery challenge.
function newTracker(): Tracker {
  return { ready: shallowRef(false), panel: shallowRef(), observed: shallowRef() }
}

export function provideDesktopUpdates() {
  provide(tracker, newTracker())
}

export function useDesktopUpdates() {
  return inject(tracker, newTracker, true)
}
