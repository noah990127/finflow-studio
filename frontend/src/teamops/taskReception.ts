import type { Activity, Task } from './types'

type Source = { version:number; label:string }
type Fact = { version:number; actor:string; label:string; reason:string }
export type Reception = { title:string; facts:Fact[]; sources:Source[]; next:string }

const assignment = (entry:Activity) => ['ASSIGN','APPROVE_TRANSFER'].includes(entry.action)
const handover = (entry:Activity) => assignment(entry) || entry.action === 'HANDOVER'

// A receipt is a projection of one authorized task response. Never join private sessions,
// unsubmitted drafts, evidence URLs or user-written "v…" references into the facts.
function eventsFor(task:Task,history:Activity[]) {
  return history.filter(e => Number.isSafeInteger(e.version) && e.version>0 && e.version<=task.version)
    .sort((a,b)=>b.version-a.version)
}

function nextStep(task:Task,actor:string,revision:boolean) {
  const allowed = (action:string) => task.actions.includes(action)
  if (task.risks.includes('OWNER_INACTIVE')) return '负责人已停用，需先改派。'
  if (task.transferPending) return allowed('APPROVE_TRANSFER')
    ? '核对转派申请，批准前负责人不变。' : '转派待审批，批准前负责人不变。'
  switch (task.status) {
    case 'PENDING_CLAIM': return allowed('CLAIM')
      ? '核对交接内容与验收标准，再认领任务。' : '待负责人认领。'
    case 'REJECTED_CLAIM': return '负责人已拒绝认领，待管理者重新安排。'
    case 'EXTENSION_REQUESTED': return '延期待审批，仍按当前截止时间安排。'
    case 'BLOCKED': return '需先解决阻塞，由负责人确认恢复。'
    case 'SUBMITTED': return allowed('ACCEPT')
      ? (revision ? '对照上次退回意见，核验本次交付。' : '对照验收标准核验本次交付。')
      : '已经提交，等待验收。'
    default:
      if (task.owner===actor) return revision
        ? '按退回意见修改后重新提交，更新进展不会触发复验。'
        : '核对已有进展，补充接手后的下一步。'
      if (task.collaborators.includes(actor)) return '你是协作人，更新的是整项任务的进度。'
      return revision ? '待负责人修改并重新提交。' : '待负责人反馈进展。'
  }
}

export function reception(task:Task,history:Activity[],actor:string):Reception|undefined {
  if (!['PENDING_CLAIM','IN_PROGRESS','RETURNED_FOR_REVISION','BLOCKED','EXTENSION_REQUESTED',
    'SUBMITTED','REJECTED_CLAIM'].includes(task.status)) return
  const events=eventsFor(task,history)
  const lastChange=events.find(handover)
  const revision=events.find(e => e.action==='RETURN')
  const submit=events.find(e => e.action==='SUBMIT')
  // A resume or an extension resets the task's status, but neither addresses reviewer feedback.
  // A resubmission is a fresh review, not an accepted correction.
  const resubmitted=!!revision && !!submit && submit.version>revision.version
  const review=revision && (!resubmitted || task.status==='SUBMITTED') ? revision : undefined
  const rejection=task.status==='REJECTED_CLAIM' ? events.find(e=>e.action==='REJECT') : undefined
  // Initial assignment has no predecessor. Retire the transfer banner on a fresh work update.
  const change=lastChange && lastChange.owner===task.owner && !rejection
    && (lastChange.action!=='ASSIGN' || (lastChange.fromStatus!=='UNASSIGNED' && !!lastChange.reason?.trim()))
    && !events.some(e=>e.version>lastChange.version && ['PROGRESS','SUBMIT','RETURN'].includes(e.action))
    ? lastChange : undefined
  if (!change && !review && !rejection) return

  const facts:Fact[]=[]
  const sources:Source[]=[]
  const fact=(event:Activity,label:string)=>facts.push({version:event.version,actor:event.actor,label,reason:event.reason})
  const source=(event:Activity|undefined,label:string)=>{
    if (event) sources.push({version:event.version,label})
  }
  if (change) {
    if (change.action==='APPROVE_TRANSFER') {
      // Do not ascribe the requester's reason to the approving manager or resurface
      // omitted text from a withdrawn, denied or previously approved request.
      const request=events.find(e=>e.version<change.version
        && (assignment(e) || ['REQUEST_TRANSFER','DENY_TRANSFER','WITHDRAW_TRANSFER'].includes(e.action)))
      if (request?.action==='REQUEST_TRANSFER') fact(request,'转派申请')
      source(change,'批准转派')
    } else fact(change,change.action==='HANDOVER' ? '分工调整' : '改派原因')
    const prior=events.find(e=>e.version<change.version && (assignment(e) || e.action==='PROGRESS'))
    if (prior?.action==='PROGRESS') source(prior,'交接前进展'+(prior.progress!=null?' '+prior.progress+'%':''))
  }
  if (rejection) fact(rejection,'拒绝认领')
  if (review) {
    fact(review,resubmitted ? '上次退回意见' : '退回意见')
    source(events.find(e=>e.version<review.version && e.action==='SUBMIT'),'被退回的交付')
    if (resubmitted) source(submit,'本次提交')
    else if (!change) source(events.find(e=>e.version>review.version && e.action==='PROGRESS'),'退回后进展')
  }
  return {title:resubmitted && review ? '复验要点' : review ? '返修要点' : rejection ? '待重新安排' : '接手要点',
    facts,sources,next:nextStep(task,actor,!!review)}
}

// APPROVE_TRANSFER and CLAIM can retain a former owner's lastNote (even a resolved
// blocker). Only show it as current if a subsequent event actually wrote it.
export function currentNote(task:Task,history:Activity[],summary:Reception|undefined) {
  const note=task.lastNote?.trim()
  if (!note || summary?.facts.some(f=>f.reason?.trim()===note)) return ''
  const events=eventsFor(task,history)
  const start=events.find(assignment)
  // An approved/denied extension also leaves the original application in lastNote
  // when the approver didn't add a comment. It is no longer a pending request.
  const decision=events.find(e=>['APPROVE_EXTENSION','DENY_EXTENSION','EXTEND'].includes(e.action))
  if (decision && decision.action!=='EXTEND' && !decision.note?.trim() && !decision.reason?.trim()) {
    const request=events.find(e=>e.version<decision.version && e.action==='EXTEND')
    if (request?.reason?.trim()===note && !events.some(e=>e.version>decision.version
      && e.action==='PROGRESS' && e.note?.trim()===note)) return ''
  }
  if (!start || start.action!=='APPROVE_TRANSFER') return note
  return events.some(e=>e.version>start.version && !e.action.endsWith('_TRANSFER')
      && !['REMIND','GUIDANCE'].includes(e.action)
      && (e.note?.trim()===note || e.reason?.trim()===note || e.action==='RESUME')) ? note : ''
}
