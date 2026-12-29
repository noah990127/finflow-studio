import type { ConnectionOption } from './teamAgent'

export const permissionPath = '/assistant/connections/permissions'
export type PermissionView = {
  actor: string
  remembered: boolean
  revision: string
  options: ConnectionOption[]
  catalog: string
  active: string[]
  inactive: string[]
  changed: string[]
}

// Close only the temporary selection. If the tab is killed, the server TTL
// and every change to the saved authorization still invalidate this handle.
export function releaseOnce(tenant: string, revision: string) {
  if (!revision.startsWith('once-')) return
  void fetch('/api/teamops/' + encodeURIComponent(tenant) + permissionPath + '/release', {
    method: 'POST', credentials: 'same-origin', keepalive: true,
    headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ revision }),
  }).catch(() => {})
}

// Invalidation only. Do not share credentials, choices, employee IDs or conversations.
type Notice = { tenant: string; revision: string }
const listeners = new Set<(event: Notice) => void>()
let channel: BroadcastChannel | undefined
function invalidate(event: Notice) {
  for (const listener of listeners) listener(event)
}
export function onPermissionChange(listener: (event: Notice) => void) {
  listeners.add(listener)
  if (!channel && typeof BroadcastChannel !== 'undefined') {
    channel = new BroadcastChannel('studio.agent.permissions')
    channel.onmessage = e => invalidate(e.data)
  }
  return () => {
    listeners.delete(listener)
    if (!listeners.size) {
      channel?.close()
      channel = undefined
    }
  }
}
export function announcePermissions(event: Notice) {
  invalidate(event)
  if (channel) channel.postMessage(event)
  else if (typeof BroadcastChannel !== 'undefined') {
    const once = new BroadcastChannel('studio.agent.permissions')
    once.postMessage(event)
    once.close()
  }
}
