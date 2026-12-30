import type { MethodContent } from './playbooks'

export type Guide = {
  id:string; version:number; projectId:string; expiresAt:string; original:boolean; content:MethodContent
}
export type GuideList = {items: Guide[]; more: boolean}
type Scope = {actor:string; tenant:string; task:{id:string; projectId:string; version:number}}

export function activeGuides(entries:Guide[], project:string, now=Date.now()) {
  return entries.filter(g => !!project && g.projectId===project && !!g.id && Number.isSafeInteger(g.version)
    && g.version>0 && Date.parse(g.expiresAt)>now).slice(0,3)
}

// Retain the exact approved instructions, including exceptions and repetitions.
// Avoid hundreds of boxes when a method contains a pasted table.
export function guideRows(content:MethodContent) {
  const lines=(text:string)=>{
    const list=text.split(/[\n\r；;]+/).map(value=>value.trim()).filter(Boolean)
    return list.length>30 || list.length===0 ? [text] : list
  }
  return [
    ...lines(content.steps).map(text=>({kind:'步骤',text})),
    ...lines(content.checks).map(text=>({kind:'核对',text})),
  ]
}

export function markKey(scope:Scope, method:Guide) {
  const {actor,tenant,task}=scope
  if (!actor || !tenant || !task.id || !task.projectId || method.projectId!==task.projectId)
    throw new Error('请在原账号和项目中核对方法')
  return 'finflow:method-checks:'+JSON.stringify([actor,tenant,task.projectId,task.id,task.version,method.id,method.version])
}

// Per-tab convenience only. No account or task can import these marks as progress or proof of delivery.
export function readMarks(raw:string|null, count:number):number[] {
  if (!raw || raw.length>512) return []
  try {
    const values:unknown=JSON.parse(raw)
    if (!Array.isArray(values) || values.length>count || !values.every(i=>Number.isInteger(i)&&i>=0&&i<count)) return []
    return [...new Set(values)]
  } catch { return [] }
}
