import type { InjectionKey } from 'vue'
import { get } from './api'
import { desktopPreference, type DesktopDevice } from './welink'
import type { Tenant } from './types'

export type DesktopScope = Pick<Tenant, 'id' | 'name'>
export const personalDesktop = 'personal'
export const desktopManagerKey: InjectionKey<(scope?: string) => void> = Symbol('desktop-manager')

// A physical desktop belongs to the signed-in account. Only business actions
// (project imports, WeTask, agent access and catalogs) have a team context.
export const personalSpace: DesktopScope = { id: personalDesktop, name: '个人工作台' }

export async function desktopTeams(): Promise<DesktopScope[]> {
  const teams = await get<Tenant[]>('', '/tenants')
  return teams.filter(t => t.id && t.id !== personalDesktop)
}

export function desktopSelection(actor: string, devices: DesktopDevice[]) {
  return desktopPreference(actor, devices, async () => {
    const teams = await desktopTeams()
    return [personalDesktop, ...teams.map(t => t.id)]
  })
}

// A stale explicit team must not be replaced silently, even when only one remains.
export function businessTeam(teams: DesktopScope[], actor: string, requested = '') {
  if (requested && requested !== personalDesktop) return teams.find(t => t.id === requested)
  if (teams.length === 1) return teams[0]
  try {
    const previous = sessionStorage.getItem('teamops:last-team:' + actor)
    return teams.find(t => t.id === previous)
  } catch { return undefined }
}
