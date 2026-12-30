import type { HandoffPassage } from './taskActionDraft'
import type { Task } from './types'
import { newAction } from './formSupport.ts'

// Keep the server-derived order. A shortcut consumes its action so it cannot
// appear a second time under “more”. Leave at most two everyday buttons + help.
export function detailActions(allowed: string[]) {
  const unique = [...new Set(allowed)]
  const direct = unique.slice(0, 2)
  if (unique.includes('BLOCK') && !direct.includes('BLOCK')) direct.push('BLOCK')
  const people = unique.filter(key => !direct.includes(key) && ['HANDOVER','REQUEST_TRANSFER'].includes(key))
  return { direct, people, more: unique.filter(key => !direct.includes(key) && !people.includes(key)) }
}

type AidTask = Pick<Task, 'id' | 'version' | 'owner' | 'actions'>
export type AidAction = 'PROGRESS' | 'SUBMIT'
export type AidDraft = { id: string; version: number; action: AidAction; text: string }

type Basis = { stageVersion: number; facts: string }

export function sameBasis(previous: Basis, current: Basis) {
  return previous.stageVersion === current.stageVersion && previous.facts === current.facts
}

export function recentCorrection(status: string, passages: HandoffPassage[], text: string) {
  if (status !== 'RETURNED_FOR_REVISION') return
  // Only ever offer one excerpt from the newest return, never reach back to a
  // previous round just because the newest one was already included.
  const item = passages.find(p => p.label.startsWith('退回意见 · '))
  if (item && !text.includes('〔v' + item.version + '〕' + item.label + '　' + item.quote)) return item
}

export function aidTargets(task: AidTask, actor: string, blocked: boolean) {
  const options: AidAction[] = ['PROGRESS', 'SUBMIT']
  if (!actor || task.owner !== actor) return []
  return options.filter(key => task.actions.includes(key) && !(blocked && key === 'SUBMIT'))
}

// A draft never authorizes a tool, accepts work or borrows an old evidence URL.
export function aidFields(draft: AidDraft, task: AidTask & Pick<Task, 'progress'>, actor: string, blocked: boolean) {
  if (draft.id !== task.id || draft.version !== task.version || !aidTargets(task, actor, blocked).includes(draft.action)
    || !draft.text.trim() || draft.text.includes('\0') || draft.text.length > 2000) return
  return { ...newAction(task.progress), note: draft.text }
}

// Compose on preview and submit from the same values. Changing or clearing the
// selection never rewrites someone’s hand-edited summary or adds a stale name.
export function proposedTransfer(note: string, proposed: string, people: { value: string; label: string; disabled?: boolean }[]) {
  if (!proposed) return { note, error: '' }
  const person = people.find(entry => entry.value === proposed)
  if (!person || person.disabled) return { note, error: '建议接手人已不在可选范围，请重新选择或清空。' }
  const merged = [note.trim(), '建议接手人　' + person.label].filter(Boolean).join('\n')
  return { note: merged, error: merged.length > 2000 ? '含接手建议的摘要超过 2000 字，请精简或清空建议接手人。' : '' }
}
