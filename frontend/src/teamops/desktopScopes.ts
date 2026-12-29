import type { InjectionKey } from 'vue'
import { get } from './api'
import type { Tenant } from './types'

export type DesktopScope = Pick<Tenant, 'id' | 'name'>
export const personalDesktop = 'personal'
export const desktopManagerKey: InjectionKey<(scope?: string) => void> = Symbol('desktop-manager')

// This is a device scope only. Never add a virtual tenant to membership, shared
// directories, project permissions or the agent's enterprise tool catalog.
export async function desktopScopes(): Promise<DesktopScope[]> {
  const teams = await get<Tenant[]>('', '/tenants')
  const personal = { id: personalDesktop, name: '个人工作台' }
  if (!teams.length) return [personal]
  const status = await get<{available: boolean; paired: boolean}>(personalDesktop, '/devices/available')
  return status.available && status.paired ? [...teams, personal] : teams
}

export function recentDesktopScope(actor: string) {
  try {
    return sessionStorage.getItem('studio:last-desktop:' + actor) ||
      sessionStorage.getItem('teamops:last-team:' + actor) || ''
  } catch { return '' }
}

export function rememberDesktopScope(actor: string, scope: string) {
  try { sessionStorage.setItem('studio:last-desktop:' + actor, scope) } catch { /* Optional display hint only. */ }
}
