import { reportDocument } from './workReport.ts'
import type { Brief, Directory, TaskScope } from './types'
import { dateTime } from './labels.ts'

export type BriefMode = 'auto' | 'query' | 'draft'

// Route an explicit personal question to the existing, permission-checked queue.
// Do not silently discard project, department or date constraints.
export function asksForMyDecisions(input: string) {
  const text = input.trim().replace(/[\s？?。！!]/g, '')
  return /^(?:请|请问)?(?:帮我|给我)?(?:查看|看看|查一下|列出|打开|显示)?(?:有哪些|有什么|哪些|什么|还有哪些|还有什么|有多少)?(?:事情|事项|问题|事|决策)?(?:等我|待我|需要我|要我|由我|我需要|我要|我来|该我|我该)(?:来)?(?:处理的决策|决策|拍板|做决定|作决定|作出决策)(?:的)?(?:事情|事项|问题|事|决策|哪些事|什么事|有哪些|有多少|吗|呢)?$/.test(text)
    || /^(?:查看|打开|有哪些|我的)?(?:待决策|待处理决策|待处理的决策|决策待办)$/.test(text)
}

// Route only explicit instructions to the draft editor. Neither detection nor
// choosing a scope creates a task or assigns responsibility.
export function isDraftRequest(input: string, mode: BriefMode, canCreate: boolean) {
  if (!canCreate || mode === 'query') return false
  if (mode === 'draft') return true
  const text = input.trim()
  const question = /[?？]|请问|是否|谁|什么|哪[个些位天]|几时|何时|如何|怎么|多少|为何|能否|可否|有没|吗|呢/
  const lookup = /查询|查看|查一下|看看|给我看|告诉我|列出|显示|汇总|总结|统计|完成情况|的任务|的进度|的进展/
  const nonAction = /不要|不必|不用|取消|已经|已安排|已分派|已提交|已完成|安排了|完成了/
  if (!text || question.test(text) || lookup.test(text) || nonAction.test(text)) return false
  // A heading like “报表项目：” may precede the instruction.
  const order = text.replace(/^[^，,。；;：:]{2,32}(?:项目|部门|部|团队|组)[，,：:]\s*/, '')
  if (/^(?:请)?(?:帮我)?(?:创建|新建|布置|下发|发布|分派|指派|安排)(?:一个|一项|以下|这些)?任务[：:\s，,]?.+/.test(order)) return true
  if (/^(?:请)?(?:帮我)?(?:安排|指派|分派|布置|派给|交给|让|请|麻烦|给).{1,48}(?:负责|提交|完成|交付|跟进|整理|汇报|核对|复核|推进|落实|输出|准备|交给|安排|分派|处理|上线|提供|编写|修复|对接|更新)/.test(order)) return true
  return /^(?:由|@)?[\p{L}\d_.-]{2,20}\s*负责(?:提交|完成|交付|跟进|整理|推进|落实|核对|在|本周|今天|明天)/u.test(order)
}

// Require a unique full name, including visible but unmanaged resources in the
// ambiguity check. A task scoped by the user always retains that selection.
export function draftScope(directory: Directory, text: string, selected: TaskScope): TaskScope {
  if (selected.unitId || selected.projectId || selected.owner) return {}
  const named = ({ name }: { name: string }) => {
    if (name.length < 2) return false
    const index = text.indexOf(name)
    if (index < 0) return false
    // Avoid matching a short project code such as Q1 inside Q10.
    return !/[a-zA-Z0-9]{2}/.test((text[index - 1] || '') + name[0])
      && !/[a-zA-Z0-9]{2}/.test(name.slice(-1) + (text[index + name.length] || ''))
  }
  const projects = directory.projects.filter(named)
  const units = directory.units.filter(named)
  if (projects.length > 1 || units.length > 1) return {}
  const project = projects[0], unit = units[0]
  if (project) {
    if (!directory.managedProjects.includes(project.id)) return {}
    if (unit && (project.unitId !== unit.id || unit.name === project.name)) return {}
    return { projectId: project.id, unitId: project.unitId }
  }
  return unit && directory.managedUnits.includes(unit.id) ? { unitId: unit.id } : {}
}

export function briefText(brief: Brief, tenant: string, href: string) {
  if (brief.report) return reportDocument(brief,tenant,href)
  const base = new URL(href)
  const lines = [brief.answer, '', brief.method, '统计时间 ' + dateTime(brief.asOf)]
  if (brief.sources.length) lines.push('', '引用任务')
  for (const task of brief.sources) {
    const query = new URLSearchParams({tenant, task: task.id})
    lines.push(task.title + ' · ' + base.origin + base.pathname + '#/team?' + query)
  }
  return lines.join('\n')
}

// A separate, permission-filtered workspace search. Never reinterpret a task assignment as a report.
export function reportRequest(input: string) {
  const text = input.trim().replace(/[。！!？?]+$/, '')
  const digest = text.match(/^(?:请)?(?:生成|打开|查看)?(?:综合|团队综合|项目综合)(简报|日报|周报)$/)
  if (digest) return { days: digest[1] === '日报' ? 1 : 7, q: '' }
  const search = text.match(/^(?:请)?(?:跨来源搜索|搜索团队资料|检索团队资料|搜索纪要|搜索会议纪要|搜索全部来源)[：:\s]+(.{1,100})$/)
  return search ? { days: 0, q: search[1].trim() } : undefined
}
