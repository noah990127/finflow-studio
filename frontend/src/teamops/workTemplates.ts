import type { Tenant } from './types'

export type PrivateFlow = {
  id:string; title:string; instructions:string; version:number
  projectId?:string; fromVersion?:number
}
export type Edition = {
  id:string; title:string; instructions:string; version:number; projectId:string
  state:'PENDING'|'PUBLISHED'|'SUPERSEDED'|'RETURNED'|'WITHDRAWN'
  author:string; reviewer?:string; feedback?:string; uses:number; forks:number; createdAt:string
}
export type FlowPage = {
  actor:string; tenant:string; organizations:Tenant[]
  projects:{ id:string; name:string; manager:boolean }[]
  drafts:PrivateFlow[]; items:Edition[]; more:boolean; pending:number
}
export const flowStates = {
  PENDING:'待审核', PUBLISHED:'已发布', SUPERSEDED:'已有新版', RETURNED:'已退回', WITHDRAWN:'已撤回',
}
export const flowViews = { MINE:'我的流程', LIBRARY:'项目标准', REVIEW:'待我审核', HISTORY:'版本记录' }
export const flowCommands = { SUBMIT:'提交审核', DELETE:'删除私稿', APPROVE:'审核发布', RETURN:'退回修改', WITHDRAW:'撤回', USE:'用作草稿' }

// These are plain, single-use text substitutions, never expressions or templates interpreted by the server.
const slot = /【填写[：:]([^【】\r\n]{1,24})】/gu
export function flowFields(text:string) {
  return [...new Set(Array.from(text.matchAll(slot), match => match[1]))]
}
export function fillFlow(text:string, fields:Map<string,string>) {
  return text.replace(slot,(match,key:string)=>fields.get(key)?.trim() || match)
}
