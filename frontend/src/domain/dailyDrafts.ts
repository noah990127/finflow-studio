import type { FileResource, Project, WorkspaceResource } from '../api/client'
import type { WorkSource } from './agentCrewRun'

export type PendingDaily = {project:string; session:string; body:string; requestId:string}
type Draft = {
  writing?: import('./dailyWork').DraftWriting
  formats?: import('./dailyWork').DraftFormat[]
  scene:number; notes:string; review:boolean; usePrefs:boolean
  files:File[]; selected:WorkSource[]; pending?:PendingDaily
}

// Private to the current signed-in page. No storage, upload, or inference on navigation.
export function dailyDrafts(owner: string) {
  const saved = new Map<string, Draft>()
  let projects = new Set<string>()
  const allowed = (actor:string, project:string) => !!owner && owner===actor && projects.has(project)
  return {
    uploads: new WeakMap<File, FileResource>(),
    restrict(list: Pick<Project,'id'|'status'|'personalSpace'>[]) {
      projects = new Set(list.filter(p=>p.status==='ACTIVE').map(p=>p.id))
      const home = list.find(p => p.personalSpace && p.status === 'ACTIVE')
      // A newly allocated home may adopt its local clips. A regular project never can.
      if (!home) projects.add('')
      else {
        const pending = saved.get('')
        if (pending && !saved.has(home.id)) saved.set(home.id, { ...pending, selected: [], pending: undefined })
      }
      for (const key of saved.keys()) if (!projects.has(key)) saved.delete(key)
    },
    remember(actor:string, project:string, draft:Draft) {
      if (!allowed(actor,project) || !(draft.notes.trim() || draft.files.length || draft.selected.length)) return
      saved.set(project, {...draft, ...(draft.formats?{formats:draft.formats.slice()}:{}), files:[...draft.files], selected:draft.selected.map(s=>({...s})),
        pending:draft.pending?.project===project ? draft.pending : undefined})
    },
    has(actor:string, project:string) {
      return allowed(actor,project) && saved.has(project)
    },
    take(actor:string, project:string, loadedProject:string|undefined, materials:WorkspaceResource[]) {
      if (!allowed(actor,project) || (project && loadedProject!==project)) return
      const draft = saved.get(project)
      if (!draft) return
      saved.delete(project)
      // Restore only the original versions still visible in the fresh personal workspace.
      const selected = draft.selected.filter(s=>project && materials.some(r=>r.projectId===project &&
        r.resourceType.endsWith('_FILE') && r.status==='READY' && r.id===s.id &&
        r.currentVersion===s.version && r.name===s.name))
      return {...draft, selected, removed:draft.selected.length-selected.length}
    },
  }
}
