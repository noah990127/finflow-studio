import { toInstant, toLocal } from './formSupport.ts'
import type { Suggestion } from './meetingApi'
import type { Task, TaskInput } from './types'

// Resolve a project before looking up its staff. A manager's default department
// or the first of several projects is not a substitute for this selection.
export function needsDutyProject(text: string) {
  return /项目(?:[中里内上])?的?(?:负责|从事|擅长|熟悉|主管|承担)[^，,。；;\n]{2,32}的(?:同事|成员|同学|伙伴|人员|工程师)/.test(text)
}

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
    start: toLocal(draft?.plannedStartAt), referenceType: '', referenceId: '',
    due: toLocal(item?.dueAt), collaborators: [...(draft?.collaborators || [])],
    dependencyIds: [...(draft?.dependencyIds || [])],
    reason: item && 'reason' in item ? item.reason : '',
    duty: item && 'duty' in item ? item.duty || '' : '',
  }
}

export function dispatchMissing(form: ReturnType<typeof taskForm>) {
  const fields = []
  if (!form.title.trim()) fields.push('任务名称')
  if (form.duty && !form.owner) fields.push('负责人')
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

const provenance: Record<string, string> = {
  project: '项目安排', playbook: '项目方法', manager: '负责人交办', manual: '手动创建', email: '邮件编号（手工登记）',
  integration: '外部工单（手工登记）', meeting: '会议纪要', agent: 'Agent 草稿', welink_auto: '已授权会议指令',
}

export function showSource(task: Pick<Task, 'sourceType' | 'sourceId'>) {
  const number = ['email', 'integration', 'manager'].includes(task.sourceType) ? task.sourceId : ''
  return [provenance[task.sourceType] || task.sourceType, number].filter(Boolean).join(' · ')
}

// A text-only edit should not round the original seconds or change the offset during a repeated DST hour.
function instant(value: string, original?: string) {
  return original && toLocal(original) === value ? original : toInstant(value)
}

export function planningFields(form: ReturnType<typeof taskForm>, projectId: string, draft?: Pick<Task, 'dueAt' | 'plannedStartAt'>) {
  const plannedStartAt = instant(form.start, draft?.plannedStartAt)
  const dueAt = instant(form.due, draft?.dueAt)
  if (plannedStartAt && dueAt && Date.parse(plannedStartAt) > Date.parse(dueAt))
    throw new Error('计划开始时间不能晚于截止时间')
  const referenceType = form.referenceType || undefined
  if (referenceType === 'project' && !projectId) throw new Error('请先关联来源项目')
  let referenceId: string | undefined
  if (referenceType === 'email' || referenceType === 'integration') {
    referenceId = form.referenceId.trim()
    if (!/^[\p{L}\p{N}._:@+/-]{1,128}$/u.test(referenceId) || referenceId.includes('://'))
      throw new Error('请填写有效来源编号，勿填写链接或原文')
  }
  return { plannedStartAt, dueAt, referenceType, referenceId }
}

export function draftCommand(draft: Pick<Task, 'version' | 'actions'>, body: TaskInput) {
  const confirmed = body.confirmed === true
  const action = confirmed ? 'CONFIRM' : 'SAVE_DRAFT'
  if (!draft.actions.includes(action)) throw new Error('当前版本无法执行该操作，请关闭后重新打开任务')
  return { action, version: draft.version, confirmed, draft: body }
}
