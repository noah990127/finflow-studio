import { maxSelected, type Crew } from './agentCrew.ts'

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
export type TeamReportProject = {
  tenantId: string; tenantName: string; projectId: string; projectName: string; version: number; access: 'MEMBER' | 'MANAGE'
}
export const teamReportTools = ['team.get_overview', 'team.get_weekly_report', 'project.get_objective_risks'] as const
export type TeamReportTool = typeof teamReportTools[number]
export type TeamReport = Omit<TeamReportProject, 'tenantName' | 'projectName'> & { tool: TeamReportTool }
export type WorkOptions = { source?: WorkSource; target?: WorkTarget; autoSubmit?: boolean; report?: TeamReport }
type WorkRequest = {
  source?: Pick<WorkSource, 'id' | 'version'>
  report?: TeamReport
  target?: Omit<WorkTarget, 'title'> & { mode: 'REVIEW' | 'SUBMIT' }
}
export type WorkReport = WorkRequest & {
  context?: string
  sourceText?: string
  receipt?: { projectName: string; label: string; summary: string; traceId: string }
  phase: string
  log: string[]
  output?: { name: string; resourceId: string; projectId: string; version: number; checksum: string }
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

export function canSubmitWord(current?: WorkTarget, run?: CrewRun) {
  return !!(current && run?.work?.output && !run.work.submitted && finalOutput(run)
    && sameTaskVersion(current, run.work.target))
}

export const crewInputLimit = 12000
export function prepareCrewRun(members: Crew[], text: string, options?: WorkOptions) {
  const input = text.trim()
  if (!input || text.length > crewInputLimit || input.includes('\0')
    || !members.length || members.length > maxSelected
    || new Set(members.map(m => m.id)).size !== members.length
    || members.some(m => !m.id || !Number.isSafeInteger(m.version) || m.version < 1)) return
  const command = { members: members.map(({ id, version }) => ({ id, version })), input }
  if (!options) return command
  const { source, target, autoSubmit, report } = options
  const work: WorkRequest = {}
  if (report) {
    const { tenantId, projectId, version, access, tool } = report
    if (autoSubmit || !tenantId || !projectId || projectId === '~' || !validVersion(version)
      || !['MEMBER', 'MANAGE'].includes(access) || !teamReportTools.includes(tool)
      || (target && target.tenantId !== tenantId)) return
    work.report = { tenantId, projectId, version, access, tool }
  }
  if (source) {
    if (!source.id || !validVersion(source.version)) return
    work.source = { id: source.id, version: source.version }
  }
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
