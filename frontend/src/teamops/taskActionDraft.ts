import { evidenceLink, newAction, nextActions, progressHint } from './formSupport.ts'
import type { Activity, Task, TaskDetail } from './types'

export const memberActions = (allowed: string[]) =>
  ['PROGRESS', 'SUBMIT', 'BLOCK'].filter(id => allowed.includes(id))

type Fields = ReturnType<typeof newAction>
export type ActionDraft = { fields: Fields; personalEvidence: boolean }

// Keep only local edits. The picker, generated attachment note and consent belong to one action.
export function saveDraft(fields: Fields, personalEvidence: boolean, attachmentNote: string): ActionDraft {
  const note = fields.note === attachmentNote ? '' : fields.note
  return { fields: { ...fields, note }, personalEvidence }
}

export function openDraft(id: string, progress: number, drafts: Map<string, ActionDraft>,
  history: Activity[], actor: string): ActionDraft {
  const saved = drafts.get(id)
  if (saved) return saved
  const fields = newAction(progress)
  const update = drafts.get('PROGRESS')
  if (id === 'BLOCK' && update) fields.reason = update.fields.note
  if (id === 'SUBMIT') {
    if (update) {
      fields.note = update.fields.note
      if (!update.personalEvidence && evidenceLink(update.fields.evidenceUrl)) fields.evidenceUrl = update.fields.evidenceUrl
    } else {
      const last = history.find(h => ['PROGRESS', 'SUBMIT', 'RETURN', 'ASSIGN', 'APPROVE_TRANSFER'].includes(h.action))
      if (last?.action === 'PROGRESS' && last.actor === actor && !last.attachment && !last.attachments?.length) {
        fields.note = last.note
        if (evidenceLink(last.evidenceUrl)) fields.evidenceUrl = last.evidenceUrl
      }
    }
  }
  return { fields, personalEvidence: false }
}

// Pull out only an explicitly labelled final step. The original line stays editable
// until confirmation. A manually filled structured field takes precedence.
export function progressLine(note: string, nextStep: string) {
  const split = note.match(/(?:[，,。；;]|\r?\n)\s*下一步\s*[：:]\s*([^\r\n]+)$/u)
  const done = split ? note.slice(0, split.index).trim() : ''
  const step = split?.[1]?.trim() ?? ''
  const separate = !!(step && done && !done.includes('下一步') && !nextStep.trim())
  const report = separate ? done : note
  // A metric like "错误率 10%" or an aspirational percentage isn't task progress.
  const number = report.match(/(?:100|[0-9]{1,2})\s*[%％](?!\s*(?:[-~–到至]|以下|以上|左右))/u)
  const prefix = number ? report.slice(0, number.index).trim() : ''
  const explicit = !prefix || /(?:^|[，,。；;\s])(?:当前|目前)?(?:进展|进度|完成度|完成率|任务进度|完成了?)(?:为|达到)?\s*[：:]?$/.test(prefix)
    || /已经?(?:完成|核对|复核|处理|交付|推进)了?$/.test(prefix)
  const percent = number && explicit && report.match(/[%％]/g)?.length === 1 ? progressHint(report) : undefined
  return { note: report, nextStep: separate ? step : nextStep, separate, percent }
}

export function deliveryBlock(detail: TaskDetail) {
  const dependencies = detail.task.risks.includes('DEPENDENCY')
  const children = detail.children?.some(t => !['ACCEPTED', 'CANCELLED'].includes(t.status))
  if (dependencies && children) return '请先验收前置任务，并处理未结束的子任务。'
  if (dependencies) return '前置任务验收通过后才能交付。'
  if (children) return '请先验收或取消未结束的子任务。'
  return ''
}

// Never invent an action. Reorder only what the server granted for this version.
export function taskActions(task: Task, blocked: boolean) {
  const order = nextActions(task)
  const first = task.risks.includes('TEAM_INACTIVE') ? 'HANDOVER'
    : task.risks.includes('OWNER_INACTIVE') ? 'ASSIGN'
    : !blocked && task.status === 'IN_PROGRESS' && task.progress === 100 && !task.transferPending ? 'SUBMIT' : ''
  return first && order.includes(first) ? [first, ...order.filter(a => a !== first)] : order
}

export function actionCue(task: Task, actor: string, first: string | undefined) {
  switch (first) {
    case 'CLAIM': return '核对截止时间和验收标准，认领后就可以更新进展。'
    case 'CONFIRM': return '核对分工、截止时间和验收标准，再确认派发。'
    case 'SUBMIT': return '进度已到 100%，请提交成果，等待验收。'
    case 'PROGRESS':
      if (task.owner !== actor) return '你是协作人，更新的是整项任务的进度。'
      return task.status === 'RETURNED_FOR_REVISION' ? '请按退回意见修改后重新提交。' : ''
    case 'ACCEPT': return '请对照验收标准核对本次交付。需要补充时，可退回并写明原因。'
    case 'GUIDANCE': return '写下协调意见，负责人会收到提醒。'
    case 'RESUME': return '问题解决后，可解除阻塞并继续更新进展。'
    case 'APPROVE_EXTENSION': return '请核对延期原因和新期限，再决定是否同意。'
    case 'APPROVE_TRANSFER': return '请核对转派原因，并确认由谁接手。'
    case 'ASSIGN': return task.status === 'REJECTED_CLAIM' ? '请核对拒绝原因，协调后重新指派。' : ''
    default: return ''
  }
}

// Keep only this editor's text on an explicit rebase. Never carry forward an
// approval, prior progress, delivery URL, attachment, deadline or consent.
export function reviewedText(action: string, current: Task, latest: Task, fields: Fields, attachmentNote: string) {
  if (!['PROGRESS', 'SUBMIT', 'BLOCK', 'GUIDANCE'].includes(action)
    || current.id !== latest.id || current.unitId !== latest.unitId || current.projectId !== latest.projectId
    || current.owner !== latest.owner || current.reviewer !== latest.reviewer
    || current.collaborators.length !== latest.collaborators.length
    || !current.collaborators.every(id => latest.collaborators.includes(id))
    || latest.version <= current.version || !current.actions.includes(action) || !latest.actions.includes(action)) return
  const text = action === 'BLOCK' ? fields.reason : fields.note === attachmentNote ? '' : fields.note
  if (!text.trim()) return
  const draft = newAction(latest.progress)
  if (action === 'BLOCK') draft.reason = text
  else draft.note = text
  if (action === 'PROGRESS') draft.nextStep = fields.nextStep
  return draft
}
