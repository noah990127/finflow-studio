import type { InjectionKey } from 'vue'
import type { BriefMode } from './brief'

type Mode = BriefMode | 'agent'
type Message = { text:string; mode:Mode }
export const briefDraftKey:InjectionKey<ReturnType<typeof briefDrafts>>=Symbol('brief-drafts')

// One live signed-in tab. A scope key never goes into storage, router state,
// analytics or a team API. Explicit query/agent modes must not silently change.
export function briefDrafts() {
  let account=''
  const items=new Map<string, Message>()
  return {
    reset(actor:string) {
      account=actor
      items.clear()
    },
    key(actor:string, tenant:string, scope:Record<string,string>) {
      if (!actor || actor!==account || !tenant) return ''
      return JSON.stringify([actor,tenant,scope.mine,scope.unitId,scope.projectId,scope.owner])
    },
    save(key:string, text:string, mode:Mode) {
      if (!account || !key || !key.startsWith('['+JSON.stringify(account)+',')) return
      items.delete(key)
      if (!text.trim()) return
      items.set(key,{text,mode})
      if(items.size>24) items.delete(items.keys().next().value!)
    },
    read(key:string) { return items.get(key) }
  }
}
