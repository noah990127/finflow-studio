import type { Activity, Task } from './types'
import type { Reception } from './taskReception'
import { evidenceLink } from './formSupport.ts'
import { evidencePath } from './personalEvidence.ts'

export function resultVersions(task: Task, history: Activity[]) {
  return history.filter(item => Number.isSafeInteger(item.version) && item.version > 0 && item.version <= task.version
    && (item.action === 'SUBMIT' || (item.action === 'PROGRESS'
      && (item.attachment || item.attachments?.length || evidenceLink(item.evidenceUrl)))))
    .sort((a,b) => b.version - a.version)
}

export function previewPath(tenant: string, taskId: string, version: number, index: number) {
  const path = evidencePath(tenant, taskId, version)
  return path && Number.isInteger(index) && index >= 0 && index <= 3 ? path + '/rendered-preview?index=' + index : ''
}

export function versionLabel(task: Task, item: Activity, history: Activity[]) {
  if (item.action === 'PROGRESS') return '进展附件'
  const next = history.filter(e => e.version > item.version && e.version <= task.version &&
    ['ACCEPT','RETURN','SUBMIT','ASSIGN','APPROVE_TRANSFER','CANCEL'].includes(e.action))
    .sort((a,b) => a.version - b.version)[0]
  if (next?.action === 'ACCEPT') return '已验收'
  if (next?.action === 'RETURN') return '已退回'
  return !next && task.status === 'SUBMITTED' ? '本次交付' : '历史交付'
}

function short(value?: string) {
  const text = (value || '').trim().replace(/\s+/g, ' ').replace(/[。！？]+$/u, '')
  return text.length <= 88 ? text : text.slice(0, 87).replace(/[\uD800-\uDBFF]$/, '') + '…'
}

// Three factual lines from this task response only. The snapshot is for the
// current reader, not automatically appended to a transfer request or AI input.
export function workBrief(task: Task, history: Activity[], receipt: Reception | undefined, blocked: string, editing: string) {
  const events = history.filter(e=>Number.isSafeInteger(e.version) && e.version>0 && e.version<=task.version)
    .sort((a,b)=>b.version-a.version)
  const prior = events.find(e=>['ASSIGN','APPROVE_TRANSFER'].includes(e.action))?.version ?? 0
  const current = events.filter(e => e.version > prior)
  const update = current.find(e => ['RETURN','PROGRESS','SUBMIT','BLOCK','RESUME'].includes(e.action))
  const transfer = task.transferPending && current.find(e=>e.action==='REQUEST_TRANSFER')
  const issue = task.status==='BLOCKED' ? current.find(e=>e.action==='BLOCK') : undefined
  const reason = receipt?.facts.find(e=>e.reason?.trim())
  const criteria = events.find(e=>e.action==='CONFIRM' && !!task.criteria && e.criteria===task.criteria)
  const references = [...(receipt?.sources || []), ...(receipt?.facts || [])]
  function cite(event: Activity | undefined,label:string) {
    if (event && !references.some(r=>r.version===event.version)) references.push({version:event.version,label})
  }
  const progress = update?.action === 'PROGRESS' && update.progress===task.progress ? update : undefined
  cite(progress,'进展依据')
  cite(issue,'阻塞依据')
  if (transfer) cite(transfer,'转派申请')
  const fact = issue?.reason ? '当前阻塞为“'+short(issue.reason)+'”'
    : transfer && transfer.reason ? '申请转派的原因为“'+short(transfer.reason)+'”'
    : reason ? reason.label+'为“'+short(reason.reason)+'”'
    : task.criteria ? '验收需满足“'+short(task.criteria)+'”' : '尚未记录验收标准'
  if (!issue && !transfer && !reason) cite(criteria,'验收依据')
  const reported = progress && short(progress.note)
  const state = '当前自报进度 '+task.progress+'%'+(reported ? '，最近记录为“'+reported+'”' : '，尚未验收')+'。'
  const decision = editing === 'REQUEST_TRANSFER' ? '请管理者决定是否转派，批准前仍由原负责人跟进。'
    : editing === 'HANDOVER' ? '请核对新验收人和协作范围，负责人不变。'
    : ['ASSIGN','APPROVE_TRANSFER'].includes(editing) ? '请确认接手人，改派后由新负责人认领。'
    : blocked ? blocked
    : transfer && task.actions.includes('APPROVE_TRANSFER') ? '请核对交接安排，决定是否同意转派。'
    : receipt?.next || '等待管理者决定是否转派，批准前仍由原负责人跟进。'
  return { state, fact:fact+'。', decision, references }
}
