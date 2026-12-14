import { ref, shallowRef, watch } from 'vue'
import { get } from './api'
import type { Directory } from './types'
import type { Connectors } from './connectors'

// Share only deployment switches within this signed-in tenant's directory.
// Individual permissions, recipients and previews must always come from fresh reads.
const switches = new WeakMap<Directory, Promise<Connectors>>()

export function useConnectors(directory: () => Directory) {
  const connectors = shallowRef<Connectors>()
  const failed = ref(false)
  const retry = ref(0)
  watch([directory, retry], async ([current], _, invalidate) => {
    let active = true
    invalidate(() => { active = false })
    failed.value = false
    const result = switches.get(current) ?? get<Connectors>(current.tenant.id, '/connectors')
    switches.set(current, result)
    try {
      const value = await result
      if (active) connectors.value = value
    } catch (error) {
      if (switches.get(current) === result) switches.delete(current)
      if (active) {
        connectors.value = undefined
        failed.value = (error as {status?: number}).status !== 404
      }
    }
  }, { immediate: true })
  return { connectors, connectorError: failed, retryConnectors: () => retry.value++ }
}
