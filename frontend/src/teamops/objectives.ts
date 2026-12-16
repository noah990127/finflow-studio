import { toInstant, toLocal } from './formSupport.ts'

type Source = 'MANUAL' | 'ACCEPTED_TASKS'
type State = 'UNREPORTED' | 'ON_TRACK' | 'BEHIND' | 'OVERDUE' | 'MET' | 'ARCHIVED'
export interface Objective {
  id: string
  projectId: string
  name: string
  unit: string
  source: Source
  baseline: number
  target: number
  actual: number
  progress: number
  expected: number
  deviation: number
  gap: number
  dueAt: string
  state: State
  reporter: string
  evidence: string
  observedAt: string
  createdAt: string
  version: number
  canReport: boolean
  hasReport: boolean
}
export type Objectives = { items: Objective[]; canManage: boolean; asOf: string; acceptedCount: number | null }
export type Entry = Pick<Objective, 'name' | 'unit' | 'baseline' | 'target' | 'actual' | 'dueAt' |
  'evidence' | 'reporter' | 'version' | 'createdAt' | 'observedAt'> & {
    action: 'CREATE' | 'EDIT' | 'REPORT' | 'ARCHIVE' | 'RESTORE' | 'ACCEPT'; actor: string; taskId?: string; hasReport: boolean
  }
export type ObjectiveEdit = { mode: 'create'; count: number | null } |
  { mode: 'edit' | 'report' | 'archive'; item: Objective }

export const states: Record<State,string> = {
  UNREPORTED: '待填报',
  ON_TRACK: '进行中', BEHIND: '进度滞后', OVERDUE: '到期未达标', MET: '已达标', ARCHIVED: '已归档',
}
export function missingMeasurement(item: Pick<Objective, 'source' | 'hasReport'>) {
  return item.source === 'MANUAL' && !item.hasReport
}

export function objectiveSummary(active: number, met: number, missing = 0) {
  if (!missing) return '目标达成 ' + met + ' / ' + active
  const measured = active - missing
  return (measured ? '有数据的目标 ' + measured + ' · 达标 ' + met + ' · ' : '目标') + '待填报 ' + missing
}
export const actions: Record<Entry['action'],string> = {
  CREATE: '新增目标', EDIT: '调整目标', REPORT: '更新实际值', ARCHIVE: '归档目标', RESTORE: '恢复目标', ACCEPT: '任务通过验收',
}
const number = new Intl.NumberFormat('zh-CN', { maximumFractionDigits: 4 })
export function quantity(value: number, unit: string) {
  return number.format(value) + (['%', '％'].includes(unit) ? '' : ' ') + unit
}

export function remaining(item: Pick<Objective, 'baseline' | 'target' | 'gap' | 'unit'>) {
  if (item.gap === 0) return '达到目标值'
  const prefix = item.gap < 0 ? '超出目标' : item.target > item.baseline ? '还需提高' : '还需降低'
  const unit = ['%', '％'].includes(item.unit) ? '个百分点' : item.unit
  return prefix + ' ' + quantity(Math.abs(item.gap), unit)
}

export function variance(value: number) {
  if (value === 0) return '与计划持平'
  return (value < 0 ? '落后 ' : '领先 ') + quantity(Math.abs(value), '个百分点')
}

export function newDefinition(item?: Objective) {
  return {
    name: item?.name ?? '', unit: item?.unit ?? '', source: item?.source ?? 'MANUAL' as Source,
    baseline: String(item?.baseline ?? ''), target: String(item?.target ?? ''),
    dueAt: toLocal(item?.dueAt), reporter: item?.reporter ?? '',
  }
}

function decimal(raw: string, label: string) {
  const value = raw.trim()
  if (!/^[+-]?(?:\d+(?:\.\d{1,4})?|\.\d{1,4})$/.test(value) || Math.abs(Number(value)) > 999999999.9999)
    throw new Error(label + '需填写数字，最多 9 位整数和 4 位小数。')
  return Number(value)
}

export function definitionBody(fields: ReturnType<typeof newDefinition>, acceptedCount: number | null, original?: Objective) {
  const name = fields.name.trim()
  if (!name || name.length > 100) throw new Error('请填写目标名称，最多 100 字。')
  const source = original?.source ?? fields.source
  const automatic = source === 'ACCEPTED_TASKS'
  const unit = original?.unit ?? (automatic ? '项' : fields.unit.trim())
  if (!unit || unit.length > 20) throw new Error('请填写计量单位，最多 20 字。')
  const baseline = original?.baseline ?? (automatic ? acceptedCount : decimal(fields.baseline, '基线值'))
  if (baseline == null) throw new Error('无法读取已验收任务数，请刷新后重试。')
  const target = decimal(fields.target, '目标值')
  if (automatic && (!Number.isSafeInteger(target) || target <= baseline))
    throw new Error('请输入大于基线的累计验收任务总数。')
  if (target === baseline) throw new Error('目标值需高于或低于基线值。')
  // Keep seconds when an edit leaves the displayed minute unchanged.
  const dueAt = original && fields.dueAt === toLocal(original.dueAt) ? original.dueAt : toInstant(fields.dueAt)
  if (!dueAt || Date.parse(dueAt) <= (original ? Date.parse(original.createdAt) : Date.now()))
    throw new Error(original ? '目标日期需晚于目标创建时间。' : '请选择将来的目标日期。')
  const common = { name, target, dueAt, reporter: automatic ? '' : fields.reporter, confirmed: true }
  return original ? { ...common, version: original.version } : { ...common, source, unit, baseline }
}

export function reportBody(item: Objective, fields: { actual: string; evidence: string; observedAt: string }) {
  if (item.source !== 'MANUAL' || !item.canReport || item.state === 'ARCHIVED')
    throw new Error('当前目标不允许手动更新，请刷新后核对。')
  const actual = decimal(fields.actual, '实际值')
  const evidence = fields.evidence.trim()
  if (!evidence || evidence.length > 1000) throw new Error('请填写数据依据，最多 1000 字。')
  let observedAt = toInstant(fields.observedAt)
  if (!observedAt || Date.parse(observedAt) > Date.now()) throw new Error('请填写不晚于当前时刻的数据时间。')
  if (item.hasReport && Date.parse(observedAt) < Date.parse(item.observedAt)) {
    if (fields.observedAt !== toLocal(item.observedAt)) throw new Error('数据时间不能早于上一条记录。')
    observedAt = item.observedAt
  }
  return { actual, evidence, observedAt, version: item.version, confirmed: true }
}
