import type { Decision } from './decisions'
import type { Task } from './types'
import { type Objective, missingMeasurement, quantity, remaining, variance } from './objectives.ts'
import { statusLabels } from './labels.ts'

export type Topic = {
  key: string; label: string; title: string; prompt: string; dueAt?: string
  taskId?: string; person?: string; context?: string
}

function taskTopic(task: Task, guided: boolean): [boolean, string, string] {
  if (task.status === 'BLOCKED') return guided
    ? [false, '已协调', '请负责人反馈处理结果和恢复时间。']
    : [true, '任务阻塞', '需要谁协调哪些资源？能在何时恢复？']
  if (['UNASSIGNED', 'REJECTED_CLAIM'].includes(task.status))
    return [true, '待定负责人', '由谁接手？当面明确交付时间和验收人。']
  if (task.status === 'EXTENSION_REQUESTED')
    return [true, '申请延期', '延期会影响哪些交付？是否需要调整资源或排期？']
  if (task.risks.includes('DEPENDENCY'))
    return [true, '依赖未完成', '前置工作何时完成？能否先并行推进其他部分？']
  if (task.status === 'SUBMITTED')
    return [false, '待验收', '请验收人核对交付结果。']
  if (task.risks.includes('OVERDUE'))
    return [true, '任务逾期', '哪些环节需要支持？确认新的交付承诺。']
  const prompt = task.status === 'PENDING_CLAIM' ? '请负责人确认认领。'
    : task.status === 'RETURNED_FOR_REVISION' ? '按退回意见修改后重新提交。'
    : '请负责人更新进度和下一步安排。'
  return [false, statusLabels[task.status], prompt]
}

// Keep a narrow preview. Notes, transcripts, decision options and reporting evidence stay out of the agenda.
export function agendaFor(project: string, decisions: Decision[], tasks: Task[], guided: Task[], goals: Objective[]) {
  const discuss: Topic[] = []
  const followUp: Topic[] = []
  const decidedTasks = new Set<string>()
  const waiting = new Set(guided.filter(t => t.projectId === project && t.status === 'BLOCKED').map(t => t.id))
  for (const d of decisions) {
    if (!project || d.projectId !== project || ['CLOSED', 'CANCELLED'].includes(d.status)
      || ['DRAFT', 'PENDING_CONFIRMATION', 'CANCELLED'].includes(d.taskStatus)) continue
    const topic = { key: 'decision-' + d.id, title: d.question, taskId: d.taskId, dueAt: d.dueAt, context: d.taskTitle }
    if (d.needsHandover || d.status === 'PENDING') {
      decidedTasks.add(d.taskId)
      discuss.push(d.needsHandover
        ? { ...topic, label: '决策待交接', prompt: '先确认由谁决策、由谁执行，再继续推进。' }
        : { ...topic, label: '待决策', person: d.decider, prompt: '核对备选方案及影响，明确选择和执行安排。' })
    } else if (d.status === 'IN_REVIEW') {
      followUp.push({ ...topic, label: '决策待复核', person: d.decider, prompt: '请决策者复核执行结果。' })
    } else if (d.status === 'NEEDS_INFO' || d.status === 'DECIDED') {
      const info = d.status === 'NEEDS_INFO'
      followUp.push({ ...topic, label: info ? '决策待补充' : '决策待执行', person: d.requester,
        prompt: info ? '补齐决策所需的材料。' : '按已选方案执行并反馈结果。' })
    }
  }
  for (const g of goals) {
    if (!project || g.projectId !== project || !['BEHIND', 'OVERDUE', 'UNREPORTED'].includes(g.state)) continue
    if (missingMeasurement(g)) {
      followUp.push({
        key: 'objective-' + g.id, title: g.name, label: '目标待填报', dueAt: g.dueAt, person: g.reporter,
        context: '仅有基线 ' + quantity(g.baseline, g.unit) + ' · 目标 ' + quantity(g.target, g.unit),
        prompt: '请核实最新数据并补充实测值和依据。',
      })
      continue
    }
    discuss.push({
      key: 'objective-' + g.id, title: g.name, label: g.state === 'OVERDUE' ? '目标到期未达标' : '目标滞后',
      context: '当前 ' + quantity(g.actual, g.unit) + ' · 目标 ' + quantity(g.target, g.unit)
        + ' · ' + remaining(g) + ' · ' + variance(g.deviation),
      dueAt: g.dueAt, person: g.reporter,
      prompt: '选择哪项改进措施？由谁负责、何时复查？',
    })
  }
  const decisionFollowUps = new Set(followUp.map(row => row.taskId))
  for (const task of tasks) {
    if (!project || task.projectId !== project || decidedTasks.has(task.id)
      || ['DRAFT', 'PENDING_CONFIRMATION', 'ACCEPTED', 'CANCELLED'].includes(task.status)) continue
    const [live, label, prompt] = taskTopic(task, waiting.has(task.id))
    if (!live && decisionFollowUps.has(task.id)) continue
    const queue = live ? discuss : followUp
    queue.push({ key: 'task-' + task.id, taskId: task.id, title: task.title, label, prompt,
      person: task.status === 'SUBMITTED' ? task.reviewer : task.status === 'REJECTED_CLAIM' ? '' : task.owner,
      dueAt: task.dueAt })
  }
  return { discuss, followUp }
}
