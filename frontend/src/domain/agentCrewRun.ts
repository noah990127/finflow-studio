import { maxSelected, type Crew } from './agentCrew.ts'
import { deliverableFile } from './deliverableFile.ts'
export { formatLabel as crewFormat } from './deliverableFile.ts'

export type RunSummary = {
  id: string
  name: string
  status: 'RUNNING' | 'SUCCEEDED' | 'FAILED' | 'CANCELED'
  completed: number
  total: number
  title: string
  createdAt: string
}

export type WorkTarget = { tenantId: string; taskId: string; version: number; title: string }
export type WorkSource = { id: string; version: number; name: string }
export const maxCrewSources = 4
type SourceRef = Pick<WorkSource, 'id' | 'version'>
export type WorkBatch = {
  sources: SourceRef[]
  inputs: { name: string; version: number; checksum: string; text: string }[]
  comparison: string
}
export type TeamReportProject = {
  tenantId: string; tenantName: string; projectId: string; projectName: string; version: number; access: 'MEMBER' | 'MANAGE'
}
export const teamReportTools = ['team.get_overview', 'team.get_weekly_report', 'project.get_objective_risks'] as const
export type TeamReportTool = typeof teamReportTools[number]
export type TeamReport = Omit<TeamReportProject, 'tenantName' | 'projectName'> & { tool: TeamReportTool }
export type WorkOptions = { wetaskVersion?: number; source?: WorkSource; sources?: WorkSource[]; target?: WorkTarget; autoSubmit?: boolean; report?: TeamReport }
type WorkRequest = {
  wetaskVersion?: number
  source?: SourceRef
  sources?: SourceRef[]
  report?: TeamReport
  target?: Omit<WorkTarget, 'title'> & { mode: 'REVIEW' | 'SUBMIT' }
}
export type WorkReport = WorkRequest & {
  context?: string
  sourceText?: string
  batch?: WorkBatch
  receipt?: { projectName: string; label: string; summary: string; traceId: string }
  phase: string
  log: string[]
  output?: { format?: string; name: string; resourceId: string; projectId: string; version: number; checksum: string }
  submitted: boolean
}
export type CrewRun = RunSummary & { crew: Crew; input: string; outputs: string[]; error: string; work?: WorkReport }

function validVersion(version: number) {
  return Number.isSafeInteger(version) && version > 0
}

// An authorized claim or submission changes the task version. Private AI steps do not.
export function sameTaskVersion(current?: WorkTarget, bound?: Omit<WorkTarget, 'title'>) {
  if (!current || !bound) return !current && !bound
  return !!current.tenantId && current.tenantId === bound.tenantId && !!current.taskId && current.taskId === bound.taskId
    && validVersion(current.version) && current.version === bound.version
}

// Jobs created before native multi-format output had no format field and always generated Word.
export function crewFile(output?: Pick<NonNullable<WorkReport['output']>, 'name' | 'format'>) {
  if (!output?.name?.trim()) return
  return deliverableFile(output.name, output.format ?? 'docx')
}

// This hint enables the file option for an explicit request. It does not select the
// file format or authorize any data source. Users can override it before starting.
export function requestsCrewFile(text: string) {
  const goal = text.normalize('NFKC').toLowerCase()
  if (/(?:不要|勿|禁止|无需|不需要|不用|don't|do not|no need to).{0,16}(?:文件|表格|导出|生成|excel|ppt|xlsx|docx|pdf|word|create|generate|export)/.test(goal)) return false
  const files = /(?<![a-z0-9])(?:excel|xlsx|pptx?|powerpoint|word|docx|pdf|spreadsheet|slides?|workbook)(?![a-z0-9])|工作簿|电子表格|演示文稿|演示稿|幻灯片|表格文件|明细表|统计表|对账表|预算表|排期表|汇总表|台账|汇报材料/g
  for (const file of goal.matchAll(files)) {
    const before = goal.slice(Math.max(0, file.index - 36), file.index)
    const after = goal.slice(file.index + file[0].length)
    if (/(?:制作|做成|做一|做个|出一|生成|创建|导出|输出|交付|整理成|转成|写成|保存为|提供|create|generate|export|deliver|make|save as).{0,30}$/.test(before)
        || /^\s*(?:格式|文件)?\s*(?:交付|提交|输出|导出)/.test(after)) return true
  }
  return false
}

export function canSubmitArtifact(current?: WorkTarget, run?: CrewRun) {
  return !!(current && run?.work && crewFile(run.work.output) && !run.work.submitted && finalOutput(run)
    && sameTaskVersion(current, run.work.target))
}

export const crewInputLimit = 12000

const reportBriefs: Record<TeamReportTool, [string, string]> = {
  'team.get_weekly_report': ['整理周报', '按项目统计注明周期，分开列出已验收成果、在办事项、阻塞和下周建议。没有基线时不要推断环比。'],
  'project.get_objective_risks': ['梳理目标风险', '按目标列出实际值、目标值、证据缺口和需要决定的事项。把任务完成度与业务指标分开。'],
  'team.get_overview': ['准备项目简报', '先列出需要负责人决策或协调的事项，再用项目统计说明进展、阻塞和待验收情况。'],
}

// Text only. The user reviews the edited task before starting. Never infer grants from a suggestion.
export function suggestCrewBrief(text: string, count: number, tool: TeamReportTool | undefined, team: boolean) {
  const [label, instruction] = count > 1
    ? ['核对多份资料', '按资料编号列出差异和待确认项。引用已有的同名列统计，注明差额方向。单位、范围或口径不一致时不要直接比较。']
    : tool ? reportBriefs[tool]
    : team ? ['对照验收标准', '按验收标准逐项写明交付内容、依据和缺口。没有证据的部分标为待确认，不要代替验收人判定通过。']
    : count ? ['提炼资料要点', '先给出结论，再列依据、疑点和下一步建议。保留原文的关键数字、单位和适用范围。']
    : ['整理行动项', '从任务文字中提取决定和行动项，列出已有的负责人、期限和交付要求。缺失信息标为待确认。']
  const next = text ? text + '\n\n' + instruction : instruction
  if (text.includes(instruction) || next.length > crewInputLimit) return
  return { label, next }
}
export function prepareCrewRun(members: Crew[], text: string, options?: WorkOptions) {
  const input = text.trim()
  if (!input || text.length > crewInputLimit || input.includes('\0')
    || !members.length || members.length > maxSelected
    || new Set(members.map(m => m.id)).size !== members.length
    || members.some(m => !m.id || !Number.isSafeInteger(m.version) || m.version < 1)) return
  const command = { members: members.map(({ id, version }) => ({ id, version })), input }
  if (!options) return command
  const { source, sources, target, autoSubmit, report } = options
  const work: WorkRequest = {}
  if (options.wetaskVersion !== undefined) {
    if (!validVersion(options.wetaskVersion) || target || report || autoSubmit) return
    work.wetaskVersion = options.wetaskVersion
  }
  if (report) {
    const { tenantId, projectId, version, access, tool } = report
    if (autoSubmit || !tenantId || !projectId || projectId === '~' || !validVersion(version)
      || !['MEMBER', 'MANAGE'].includes(access) || !teamReportTools.includes(tool)
      || (target && target.tenantId !== tenantId)) return
    work.report = { tenantId, projectId, version, access, tool }
  }
  if (source && sources) return
  const files = sources ?? (source ? [source] : [])
  if (files.length > maxCrewSources || files.some(item => !item?.id?.trim() || item.id.length > 64 || !validVersion(item.version))
    || new Set(files.map(item => item.id)).size !== files.length || (files.length > 1 && autoSubmit)) return
  const refs = files.map(({ id, version }) => ({ id, version }))
  if (refs.length === 1) work.source = refs[0]
  if (refs.length > 1) work.sources = refs
  if (target) {
    if (!target.tenantId || !target.taskId || !validVersion(target.version)) return
    work.target = { tenantId: target.tenantId, taskId: target.taskId, version: target.version,
      mode: autoSubmit === true ? 'SUBMIT' : 'REVIEW' }
  } else if (autoSubmit) return
  return { ...command, work }
}

export const runStatus = {
  RUNNING: '协作中',
  SUCCEEDED: '协作完成',
  FAILED: '协作失败',
  CANCELED: '已停止',
}

export function stageStatus(run: RunSummary, index: number) {
  if (index < run.completed) return '已完成'
  if (index === run.completed && run.status === 'FAILED') return '未完成'
  if (run.status !== 'RUNNING') return '未执行'
  return index === run.completed ? '处理中' : '等待中'
}

// Partial results are for review. They do not become the proposed final draft.
export function finalOutput(run?: CrewRun) {
  if (run?.status !== 'SUCCEEDED' || !run.total || run.completed !== run.total
    || run.outputs.length !== run.total || run.crew.roles.length !== run.total) return ''
  const output = run.outputs.at(-1)
  return output?.trim() ? output : ''
}

// A local comparison, not a fact checker. Derived figures may be legitimate and still need review.
function figures(text: string) {
  // An automatically attached due timestamp is metadata, not a list of signed quantities.
  const plain = text.normalize('NFKC')
    .replace(/^截止时间[ \t]+\d{4}-\d\d-\d\dT\d\d:\d\d(?::\d\d(?:\.\d+)?)?(?:Z|[+-]\d\d:\d\d)?[ \t]*$/gm, '')
    .replace(/^[ \t]*(?:#{1,6}\s*)?\d{1,3}(?:[.)]\s+|、)/gm, '')
  const values = new Set<string>()
  for (const match of plain.matchAll(/((?:[+−-])?(?:\d{1,3}(?:,\d{3})+|\d+)(?:\.\d+)?[ \t]*(?:%|‰|亿元|万元|元|万人|人|份|件|个|项|天|年|月|日|小时|分钟|万|亿)?)/g)) {
    values.add(match[1].replace(/[ \t,]/g, '').replace('−', '-'))
  }
  return values
}

export function compareFigures(input: string, output: string, material = '') {
  const source = figures(input)
  // Supporting tables often contain IDs and thousands of individual values.
  // They can explain a result without making every cell mandatory in the report.
  const reference = figures(material)
  const final = figures(output)
  const added = [...final].filter(value => !source.has(value) && !reference.has(value))
  const omitted = [...source].filter(value => !final.has(value))
  return { added, omitted }
}

export function figureSummary(numbers: string[]) {
  const short = numbers.slice(0, 4).map(value => value.length > 24 ? value.slice(0, 22) + '…' : value)
  return short.join('、') + (numbers.length > 4 ? ' 等 ' + numbers.length + ' 项' : '')
}

export function appendIssue(draft: string, output: string) {
  if (!output) return '暂无最终结果'
  if (draft === output || draft.endsWith('\n\n' + output)) return '结果已在草稿中'
  if ((draft ? draft.length + 2 : 0) + output.length > 60000) return '追加后超过 60000 字，请复制需要的部分。'
  return ''
}

// Keep at most one unacknowledged command in this component, never private text in persistent storage.
export function pendingCrewWrite(createId: () => string) {
  let pending: { signature: string; id: string } | undefined
  return {
    id(command: object) {
      const signature = JSON.stringify(command)
      if (signature !== pending?.signature) pending = { signature, id: createId() }
      return pending.id
    },
    acknowledge(id: string) {
      if (pending?.id === id) pending = undefined
    },
  }
}
