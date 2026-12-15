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

export type CrewRun = RunSummary & { crew: Crew; input: string; outputs: string[]; error: string }

export const crewInputLimit = 12000
export function prepareCrewRun(members: Crew[], text: string) {
  const input = text.trim()
  if (!input || text.length > crewInputLimit || input.includes('\0')
    || !members.length || members.length > maxSelected
    || new Set(members.map(m => m.id)).size !== members.length
    || members.some(m => !m.id || !Number.isSafeInteger(m.version) || m.version < 1)) return
  // Only member references and the reviewed task cross the conversation boundary.
  return { members: members.map(({ id, version }) => ({ id, version })), input }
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
  const plain = text.normalize('NFKC').replace(/^[ \t]*(?:#{1,6}\s*)?\d{1,3}(?:[.)]\s+|、)/gm, '')
  const values = new Set<string>()
  for (const match of plain.matchAll(/((?:[+−-])?(?:\d{1,3}(?:,\d{3})+|\d+)(?:\.\d+)?[ \t]*(?:%|‰|亿元|万元|元|万人|人|份|件|个|项|天|年|月|日|小时|分钟|万|亿)?)/g)) {
    values.add(match[1].replace(/[ \t,]/g, '').replace('−', '-'))
  }
  return values
}

export function compareFigures(input: string, output: string) {
  const source = figures(input)
  const final = figures(output)
  const added = [...final].filter(value => !source.has(value))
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
