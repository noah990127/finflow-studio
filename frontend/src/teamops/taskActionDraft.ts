import { evidenceLink, newAction } from './formSupport.ts'
import type { Activity } from './types'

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
      const last = history.find(h => ['PROGRESS', 'SUBMIT', 'RETURN', 'ASSIGN'].includes(h.action))
      if (last?.action === 'PROGRESS' && last.actor === actor && !last.attachment) {
        fields.note = last.note
        if (evidenceLink(last.evidenceUrl)) fields.evidenceUrl = last.evidenceUrl
      }
    }
  }
  return { fields, personalEvidence: false }
}
