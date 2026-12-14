import { toLocal } from './formSupport.ts'
import type { Suggestion } from './meetingApi'
import type { Task } from './types'

export function taskForm(actor: string, item?: Suggestion | Task) {
  const draft = item && 'version' in item ? item : undefined
  // Plain-language extraction often echoes the exact title + acceptance sentence.
  // Keep any extra context, and never rewrite descriptions of saved tasks.
  let description = item?.description || ''
  if (!draft && item?.title && description.startsWith(item.title)) {
    const tail = description.slice(item.title.length).trim()
    const criterion = tail.match(/^[，,；;。]?\s*(?:验收标准|验收要求|交付标准)\s*[：:]?\s*(.+?)。?$/u)
    if (!tail || (criterion && criterion[1] === item.criteria)) description = ''
  }
  return {
    title: item?.title || '', description, criteria: item?.criteria || '',
    owner: item?.owner || '', reviewer: draft?.reviewer || actor, priority: item?.priority || 'P2',
    due: toLocal(item?.dueAt), collaborators: [...(draft?.collaborators || [])],
    dependencyIds: [...(draft?.dependencyIds || [])],
    reason: item && 'reason' in item ? item.reason : '',
  }
}

export function dispatchMissing(form: ReturnType<typeof taskForm>) {
  const fields = []
  if (!form.title.trim()) fields.push('任务名称')
  if (!form.due) fields.push('截止时间')
  if (!form.criteria.trim()) fields.push('验收标准')
  return fields
}

// Show exact local dates. The clock never supplies a deadline without a click.
export function deadlineOptions(now = new Date()) {
  return [0, 1].flatMap(offset => {
    const date = new Date(now)
    date.setDate(date.getDate() + offset)
    date.setHours(18, 0, 0, 0)
    if (date <= now) return []
    const value = toLocal(date.toISOString())
    return [{ value, label: value.slice(5).replace('T', ' ') }]
  })
}
